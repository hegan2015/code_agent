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
import java.util.HashMap;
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
            // 缓冲非空、首帧不晚于 from+1、且最新帧不早于 from 才算续传成功。
            // 缓冲为空或最新帧落在 from 之前只可能是后端重启（序号从头开始），
            // 此时拿着旧 lastEventID 不会命中任何帧，必须回落轨迹文件整段补发，
            // 否则客户端收到 0 条回放、页面一直空白。
            boolean covered = !snapshot.isEmpty()
                    && snapshot.get(0).id() <= from + 1
                    && snapshot.get(snapshot.size() - 1).id() >= from;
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
                "note", "从轨迹文件补发整段历史；token/thinking 增量不落盘，子代理进度每条任务只补最后一条"))));
        List<String> lines = Files.readAllLines(f);
        // subagent_progress 能占到历史总量的九成（一次回放 21 万里 18.6 万条），
        // 但前端每张子代理卡只认最新状态：补发时只保留每个 task_id 的最后一条，
        // 首开耗时从十几秒降到几秒（卡片位置由 subagent_start 决定，不受影响）。
        Map<String, Integer> lastProgress = new HashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (!line.contains("\"subagent_progress\"")) {
                continue;
            }
            String tid = taskId(line);
            if (tid != null) {
                lastProgress.put(tid, i);
            }
        }
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            if (line.contains("\"subagent_progress\"")) {
                String tid = taskId(line);
                if (tid != null && !Integer.valueOf(i).equals(lastProgress.get(tid))) {
                    continue;
                }
            }
            Map<String, Object> rec = Json.readMap(line);
            long seq = rec.get("seq") instanceof Number n ? n.longValue() : 0;
            String event = String.valueOf(rec.get("event"));
            rec.remove("seq");
            rec.put("replayed", true);
            emitter.send(SseEmitter.event().id("f" + seq).name(event).data(Json.write(rec)));
        }
    }

    private static String taskId(String line) {
        int i = line.indexOf("\"task_id\"");
        if (i < 0) {
            return null;
        }
        int colon = line.indexOf(':', i + 9);
        int q1 = colon < 0 ? -1 : line.indexOf('"', colon + 1);
        if (q1 < 0) {
            return null;
        }
        int q2 = line.indexOf('"', q1 + 1);
        return q2 > q1 ? line.substring(q1 + 1, q2) : null;
    }
}