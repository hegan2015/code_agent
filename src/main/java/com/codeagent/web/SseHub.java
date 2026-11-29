package com.codeagent.web;

import com.codeagent.agent.SessionEventBus;
import com.codeagent.store.SessionStore;
import com.codeagent.util.Json;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SSE 传输层。内核只认 AgentEventListener，本类把事件转成 SSE 帧。
 * 断线重连按 Last-Event-ID 续传：环形缓冲命中则精确续传，未命中回落轨迹文件并显式标注来源。
 */
@Component
public class SseHub {

    private static final int BUFFER = 2000;

    private final SessionEventBus bus;
    private final SessionStore store;
    private final Map<String, Deque<Frame>> buffers = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> seqs = new ConcurrentHashMap<>();
    private final Map<String, List<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final Map<String, com.codeagent.agent.AgentEventListener> subscribed = new ConcurrentHashMap<>();

    public SseHub(SessionEventBus bus, SessionStore store) {
        this.bus = bus;
        this.store = store;
    }

    private record Frame(long id, String event, String json) {
    }

    /** 幂等挂载：所有事件先入缓冲再广播。 */
    public void attach(String sessionId) {
        if (seqs.putIfAbsent(sessionId, new AtomicLong()) != null) {
            return;
        }
        buffers.computeIfAbsent(sessionId, k -> new ArrayDeque<>());
        com.codeagent.agent.AgentEventListener listener = (event, payload) -> {
            AtomicLong seq = seqs.get(sessionId);
            Deque<Frame> buf = buffers.get(sessionId);
            if (seq == null || buf == null) {
                return;
            }
            long id = seq.incrementAndGet();
            String json = Json.write(payload);
            synchronized (buf) {
                buf.addLast(new Frame(id, event, json));
                while (buf.size() > BUFFER) {
                    buf.removeFirst();
                }
            }
            broadcast(sessionId, id, event, json);
        };
        subscribed.put(sessionId, listener);
        bus.subscribe(sessionId, listener);
    }

    public void detach(String sessionId) {
        com.codeagent.agent.AgentEventListener l = subscribed.remove(sessionId);
        if (l != null) {
            bus.unsubscribe(sessionId, l);
        }
        for (SseEmitter e : emitters.getOrDefault(sessionId, List.of())) {
            e.complete();
        }
        emitters.remove(sessionId);
        buffers.remove(sessionId);
        seqs.remove(sessionId);
    }

    private void broadcast(String sessionId, long id, String event, String json) {
        List<SseEmitter> list = emitters.get(sessionId);
        if (list == null) {
            return;
        }
        for (SseEmitter e : new ArrayList<>(list)) {
            try {
                e.send(SseEmitter.event().id(String.valueOf(id)).name(event).data(json));
            } catch (IOException | IllegalStateException ex) {
                list.remove(e);
            }
        }
    }

    public SseEmitter open(String sessionId, String lastEventId, List<String> pendingApprovals) {
        attach(sessionId);
        SseEmitter emitter = new SseEmitter(0L);
        emitters.computeIfAbsent(sessionId, k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(emitter);
        emitter.onCompletion(() -> emitters.getOrDefault(sessionId, List.of()).remove(emitter));
        emitter.onTimeout(emitter::complete);
        long from = parse(lastEventId);
        try {
            emitter.send(SseEmitter.event().name("hello").data(Json.write(Map.of(
                    "session_id", sessionId, "last_event_id", from,
                    "pending_approvals", pendingApprovals))));
            replay(sessionId, from, emitter);
        } catch (IOException ex) {
            emitter.complete();
        }
        return emitter;
    }

    private long parse(String lastEventId) {
        try {
            return lastEventId == null || lastEventId.isBlank() ? 0 : Long.parseLong(lastEventId.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void replay(String sessionId, long from, SseEmitter emitter) throws IOException {
        // from=0 表示整段打开（加载历史/切换会话）：轨迹文件是全量来源，环形缓冲只有近期窗口
        if (from == 0 && Files.exists(store.file(sessionId))) {
            replayFile(sessionId, emitter);
            return;
        }
        Deque<Frame> buf = buffers.get(sessionId);
        if (buf != null) {
            List<Frame> snapshot;
            synchronized (buf) {
                snapshot = new ArrayList<>(buf);
            }
            boolean covered = from == 0 || snapshot.isEmpty() || snapshot.get(0).id() <= from + 1;
            if (covered) {
                for (Frame f : snapshot) {
                    if (f.id() > from) {
                        emitter.send(SseEmitter.event().id(String.valueOf(f.id())).name(f.event()).data(f.json()));
                    }
                }
                return;
            }
        }
        Path f = store.file(sessionId);
        if (!Files.exists(f)) {
            return;
        }
        replayFile(sessionId, emitter);
    }

    private void replayFile(String sessionId, SseEmitter emitter) throws IOException {
        Path f = store.file(sessionId);
        emitter.send(SseEmitter.event().name("replay_notice").data(Json.write(Map.of(
                "source", "session_file",
                "note", "从轨迹文件补发整段历史；token/thinking 增量不落盘，故按整条 message 补发"))));
        for (String line : Files.readAllLines(f)) {
            if (line.isBlank()) {
                continue;
            }
            Map<String, Object> rec = Json.readMap(line);
            long seq = rec.get("seq") instanceof Number n ? n.longValue() : 0;
            String event = String.valueOf(rec.get("event"));
            rec.remove("seq");
            rec.put("replayed", true);
            emitter.send(SseEmitter.event().id("f" + seq).name(event).data(Json.write(rec)));
        }
    }
}