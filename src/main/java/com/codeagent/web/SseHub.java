package com.codeagent.web;

import com.codeagent.agent.AgentEventListener;
import com.codeagent.agent.SessionEventBus;
import com.codeagent.store.SessionStore;
import com.codeagent.util.Json;
import com.codeagent.util.Threads;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.TypeReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SSE 传输层。内核只认 AgentEventListener，本类把事件转成 SSE 帧。
 * 断线重连按 Last-Event-ID 续传：环形缓冲命中则精确续传，未命中回落轨迹文件并显式标注来源。
 *
 * 性能要点：
 * - token/thinking 增量按 CA_SSE_BATCH_MS（默认 24ms）合并成帧，序列化/写次数降一个数量级；
 * - 每个连接独立有界队列 + 虚拟线程投递，慢客户端不再阻塞 agent 线程和同会话其他客户端；
 * - 整段回放流式逐行发送，不再把整份轨迹读进内存。
 */
@Component
public class SseHub {

    private static final Logger log = LoggerFactory.getLogger(SseHub.class);

    private static final int BUFFER = 2000;
    private static final int CLIENT_QUEUE = 2048;
    private static final long DEFAULT_DELTA_BATCH_MS = 24L;
    private static final long DEFAULT_PING_SEC = 10L;
    /** 心跳帧：event 为 null，pump 发 SSE 注释行；用于探测死连接并唤醒阻塞在 take() 的投递线程 */
    private static final Frame PING = new Frame(-1, null, "");

    private final SessionEventBus bus;
    private final SessionStore store;
    private final Map<String, Deque<Frame>> buffers = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> seqs = new ConcurrentHashMap<>();
    private final Map<String, List<Client>> clients = new ConcurrentHashMap<>();
    private final Map<String, AgentEventListener> subscribed = new ConcurrentHashMap<>();
    private final Map<String, DeltaBatch> deltas = new ConcurrentHashMap<>();
    private final Map<String, TimelineProjector> projectors = new ConcurrentHashMap<>();
    private final long deltaMs;
    private final ScheduledExecutorService ticker;
    private final ExecutorService senders = Threads.virtual("sse-send");

    public SseHub(SessionEventBus bus, SessionStore store) {
        this.bus = bus;
        this.store = store;
        this.deltaMs = envLong("CA_SSE_BATCH_MS", DEFAULT_DELTA_BATCH_MS);
        this.ticker = Threads.scheduled("sse-delta", 1);
        if (deltaMs > 0) {
            ticker.scheduleWithFixedDelay(() -> {
                for (String sid : deltas.keySet()) {
                    flushDeltas(sid);
                }
            }, deltaMs, deltaMs, TimeUnit.MILLISECONDS);
        }
        long pingSec = envLong("CA_SSE_PING_SEC", DEFAULT_PING_SEC);
        if (pingSec > 0) {
            ticker.scheduleWithFixedDelay(() -> {
                for (List<Client> list : clients.values()) {
                    for (Client c : list) {
                        if (c.closed || !c.queue.offer(PING)) {
                            c.close();
                        }
                    }
                }
            }, pingSec, pingSec, TimeUnit.SECONDS);
        }
    }

    private static long envLong(String key, long fallback) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private record Frame(long id, String event, String json) {
    }

    private static final class Delta {
        final String event;
        final String messageId;
        final StringBuilder text;

        Delta(String event, String messageId, String text) {
            this.event = event;
            this.messageId = messageId;
            this.text = new StringBuilder(text);
        }
    }

    /** 同一 message 的相邻 token/thinking 合并；flush 与 publish 同锁，保证跨线程顺序。 */
    private final class DeltaBatch {
        private final String sessionId;
        private final List<Delta> list = new ArrayList<>();

        DeltaBatch(String sessionId) {
            this.sessionId = sessionId;
        }

        synchronized void add(String event, String messageId, String delta) {
            if (!list.isEmpty()) {
                Delta last = list.get(list.size() - 1);
                if (last.event.equals(event) && last.messageId.equals(messageId)) {
                    last.text.append(delta);
                    return;
                }
            }
            list.add(new Delta(event, messageId, delta));
        }

        synchronized void flush() {
            if (list.isEmpty()) {
                return;
            }
            for (Delta d : list) {
                Map<String, Object> payload = Map.of("delta", d.text.toString(), "message_id", d.messageId);
                publish(sessionId, d.event, payload);
                emitPatch(sessionId, d.event, payload, store.lastSeq(sessionId));
            }
            list.clear();
        }
    }

    private final class Client {
        final SseEmitter emitter;
        final BlockingQueue<Frame> queue = new ArrayBlockingQueue<>(CLIENT_QUEUE);
        volatile boolean closed;
        volatile Thread pumpThread;

        Client(SseEmitter emitter) {
            this.emitter = emitter;
        }

        void close() {
            if (closed) {
                return;
            }
            closed = true;
            // 投递线程可能正阻塞在 take()：必须唤醒，否则每次重连都漏一个线程
            Thread t = pumpThread;
            if (t != null && t != Thread.currentThread()) {
                t.interrupt();
            }
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // 已断开
            }
        }

        void pump() {
            pumpThread = Thread.currentThread();
            try {
                while (!closed) {
                    Frame f = queue.take();
                    if (f.event() == null) {
                        emitter.send(SseEmitter.event().comment("ka"));
                    } else {
                        emitter.send(SseEmitter.event().id(String.valueOf(f.id())).name(f.event()).data(f.json()));
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.debug("sse client disconnect msg={}", e.getMessage());
            } finally {
                pumpThread = null;
                close();
            }
        }
    }

    /** 幂等挂载：所有事件先入缓冲再广播。 */
    public void attach(String sessionId) {
        if (seqs.putIfAbsent(sessionId, new AtomicLong()) != null) {
            return;
        }
        buffers.computeIfAbsent(sessionId, k -> new ArrayDeque<>());
        projectors.computeIfAbsent(sessionId, k -> seedProjector(sessionId));
        AgentEventListener listener = (event, payload) -> {
            if (seqs.get(sessionId) == null) {
                return;
            }
            if (deltaMs > 0 && ("token".equals(event) || "thinking".equals(event))) {
                deltas.computeIfAbsent(sessionId, DeltaBatch::new)
                        .add(event,
                                String.valueOf(payload.getOrDefault("message_id", "m")),
                                String.valueOf(payload.getOrDefault("delta", "")));
                return;
            }
            flushDeltas(sessionId);
            // 实时帧带上轨迹序号 _seq：客户端据此把续传点钉成 "f<seq>"（跨后端重启稳定），
            // 本地缓存下次打开只补尾段，不会因环形缓冲滚动而退化成整段回放。
            // 订阅顺序上落盘监听在前（register 先于 attach），这里读到的是本帧已落盘的 seq。
            long fseq = store.lastSeq(sessionId);
            if (fseq > 0) {
                Map<String, Object> withSeq = new LinkedHashMap<>(payload);
                withSeq.put("_seq", fseq);
                publish(sessionId, event, withSeq);
            } else {
                publish(sessionId, event, payload);
            }
            emitPatch(sessionId, event, payload, fseq);
        };
        subscribed.put(sessionId, listener);
        bus.subscribe(sessionId, listener);
    }

    public void detach(String sessionId) {
        AgentEventListener l = subscribed.remove(sessionId);
        if (l != null) {
            bus.unsubscribe(sessionId, l);
        }
        DeltaBatch pending = deltas.remove(sessionId);
        if (pending != null) {
            pending.flush();
        }
        for (Client c : clients.getOrDefault(sessionId, List.of())) {
            c.close();
        }
        clients.remove(sessionId);
        buffers.remove(sessionId);
        seqs.remove(sessionId);
        projectors.remove(sessionId);
        log.debug("sse detach session={}", sessionId);
    }

    /** 从既有轨迹恢复统一事件投影，保证实时补丁与历史快照的轮次/块 id 连续。 */
    private TimelineProjector seedProjector(String sessionId) {
        TimelineProjector p = new TimelineProjector();
        try {
            store.flush(sessionId);
            Path f = store.file(sessionId);
            if (f == null || !Files.exists(f)) {
                return p;
            }
            try (BufferedReader reader = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) {
                        continue;
                    }
                    try {
                        p.applyRecord(Json.readMap(line));
                    } catch (RuntimeException ignored) {
                        // 单行损坏不影响其余投影
                    }
                }
            }
        } catch (Exception e) {
            log.debug("sse seed projector fail session={} msg={}", sessionId, e.getMessage());
        }
        return p;
    }

    private void emitPatch(String sessionId, String event, Map<String, Object> payload, long fseq) {
        TimelineProjector projector = projectors.get(sessionId);
        if (projector == null) {
            return;
        }
        TimelineProjector.Patch patch;
        synchronized (projector) {
            patch = projector.apply(event, payload, System.currentTimeMillis(), fseq);
        }
        if (patch.isEmpty()) {
            return;
        }
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("op", "patch");
        msg.put("v", TimelineProjector.VERSION);
        msg.put("at_seq", fseq);
        msg.put("upserts", patch.upserts());
        if (!patch.removes().isEmpty()) {
            msg.put("removes", patch.removes());
        }
        publish(sessionId, "timeline", msg);
    }

    private Map<String, Object> buildTimelineSnapshot(String sessionId) {
        TimelineProjector projector = projectors.computeIfAbsent(sessionId, this::seedProjector);
        List<Map<String, Object>> blocks;
        long seq;
        synchronized (projector) {
            blocks = projector.snapshotBlocks();
            seq = Math.max(store.lastSeq(sessionId), projector.lastSeq());
        }
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("op", "snapshot");
        snap.put("v", TimelineProjector.VERSION);
        snap.put("seq", seq);
        snap.put("blocks", blocks);
        return snap;
    }

    private void flushDeltas(String sessionId) {
        DeltaBatch b = deltas.get(sessionId);
        if (b != null) {
            b.flush();
        }
    }

    private void publish(String sessionId, String event, Map<String, Object> payload) {
        AtomicLong seq = seqs.get(sessionId);
        Deque<Frame> buf = buffers.get(sessionId);
        if (seq == null || buf == null) {
            return;
        }
        long id = seq.incrementAndGet();
        Frame frame = new Frame(id, event, Json.write(payload));
        synchronized (buf) {
            buf.addLast(frame);
            while (buf.size() > BUFFER) {
                buf.removeFirst();
            }
        }
        broadcast(sessionId, frame);
    }

    private void broadcast(String sessionId, Frame frame) {
        List<Client> list = clients.get(sessionId);
        if (list == null) {
            return;
        }
        for (Client c : new ArrayList<>(list)) {
            if (c.closed) {
                continue;
            }
            if (!c.queue.offer(frame)) {
                // 慢客户端：断开让客户端带 Last-Event-ID 重连，绝不阻塞发布线程
                log.warn("sse slow client drop session={} queue={} last_frame={}",
                        sessionId, CLIENT_QUEUE, frame.id());
                c.close();
                list.remove(c);
            }
        }
    }

    public SseEmitter open(String sessionId, String lastEventId, List<String> pendingApprovals,
                           List<String> pendingQuestions) {
        attach(sessionId);
        SseEmitter emitter = newEmitter();
        Client client = new Client(emitter);
        List<Client> list = clients.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>());
        list.add(client);
        emitter.onCompletion(() -> list.remove(client));
        emitter.onTimeout(() -> {
            client.close();
            list.remove(client);
        });
        long from = 0;
        long afterFileSeq = -1;
        String lid = lastEventId == null ? "" : lastEventId.trim();
        if (lid.startsWith("f") && lid.length() > 1) {
            // 回放帧 id 是 "f<轨迹序号>"：客户端缓存了它，说明要按文件序号续发尾段
            try {
                afterFileSeq = Long.parseLong(lid.substring(1));
            } catch (NumberFormatException ignored) {
                afterFileSeq = -1;
            }
        } else {
            from = parse(lid);
        }
        try {
            emitter.send(SseEmitter.event().name("hello").data(Json.write(Map.of(
                    "session_id", sessionId, "last_event_id", from,
                    "pending_approvals", pendingApprovals,
                    "pending_questions", pendingQuestions))));
            // 统一对话块快照：先于历史原始帧发出，客户端 v2 只渲染块，原始帧供旁路/诊断
            emitter.send(SseEmitter.event().name("timeline").data(Json.write(buildTimelineSnapshot(sessionId))));
            if (afterFileSeq >= 0) {
                replayFileTail(sessionId, afterFileSeq, emitter);
            } else {
                replay(sessionId, from, emitter);
            }
        } catch (IOException ex) {
            client.close();
        }
        // 先回放、后启动投递线程：历史帧不会被实时帧穿插
        senders.submit(client::pump);
        log.debug("sse open session={} last_event_id={} from_seq={} from_file_seq={} clients={}",
                sessionId, lid, from, afterFileSeq, list.size());
        return emitter;
    }

    /** 测试可覆盖以捕获回放帧。 */
    protected SseEmitter newEmitter() {
        return new SseEmitter(0L);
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
        if (from == 0) {
            store.flush(sessionId);
            if (Files.exists(store.file(sessionId))) {
                replayFile(sessionId, emitter);
                return;
            }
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

    /**
     * 按轨迹序号续发尾段：客户端本地缓存了 "f<seq>"，只补 seq 之后的新帧。
     * 从文件尾部倒读定位起点，只扫尾段；轨迹文件的 seq 跨后端重启稳定，所以空闲会话也能零回放。
     */
    private void replayFileTail(String sessionId, long afterSeq, SseEmitter emitter) throws IOException {
        Path f = store.file(sessionId);
        store.flush(sessionId);
        if (!Files.exists(f)) {
            return;
        }
        long start = tailStartOffset(f, afterSeq);
        replayRange(f, start, afterSeq, emitter, "session_file_tail", true, afterSeq,
                "按本地快照续发轨迹尾段");
    }

    private void replayFile(String sessionId, SseEmitter emitter) throws IOException {
        Path f = store.file(sessionId);
        store.flush(sessionId);
        // subagent_progress 能占到历史总量的九成（一次回放 21 万里 18.6 万条），
        // 但前端每张子代理卡只认最新状态：补发时只保留每个 task_id 的最后一条。
        // 同一遍顺带按轮累计 tool_result.change：旧轨迹的 result 没带变更清单，
        // 补发时按服务端口径补上，客户端重启/换机都能得到同一个「变更文件 · N」。
        replayRange(f, 0, -1, emitter, "session_file", false, -1,
                "从轨迹文件补发整段历史；token/thinking 增量不落盘，子代理进度每条任务只补最后一条");
    }

    /** 一段轨迹范围的统一回放：流式两遍扫描（统计去重/变更 → 发送），不整份读入内存。 */
    private void replayRange(Path f, long startOffset, long afterSeq, SseEmitter emitter,
                             String source, boolean tail, long from, String note) throws IOException {
        Map<String, Long> lastProgress = new HashMap<>();
        Map<Long, List<Map<String, Object>>> resultFiles = new HashMap<>();
        LinkedHashMap<String, Map<String, Object>> turnFiles = new LinkedHashMap<>();
        long totalLines = 0;
        long progressLines = 0;
        try (InputStream in = openAt(f, startOffset);
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            long lineNo = 0;
            String line;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) {
                    continue;
                }
                LineInfo info = inspect(line);
                if (info == null || info.seq() <= afterSeq) {
                    continue;
                }
                totalLines++;
                accumulateTurnFiles(info, turnFiles, resultFiles);
                if ("subagent_progress".equals(info.event()) && info.taskId() != null) {
                    progressLines++;
                    lastProgress.put(info.taskId(), lineNo);
                }
            }
        }
        // total 是实际会发出的帧数：客户端（原生端）据此只保留尾部需要展示的历史，
        // 避免把注定被时间线截断的头部事件也逐条建模。
        long sentTotal = totalLines - (progressLines - lastProgress.size());
        Map<String, Object> notice = new LinkedHashMap<>();
        notice.put("source", source);
        if (tail) {
            notice.put("tail", true);
            notice.put("from", from);
        }
        notice.put("total", sentTotal);
        notice.put("note", note);
        emitter.send(SseEmitter.event().name("replay_notice").data(Json.write(notice)));
        try (InputStream in = openAt(f, startOffset);
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            long lineNo = 0;
            String line;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) {
                    continue;
                }
                LineInfo info = inspect(line);
                if (info == null || info.seq() <= afterSeq) {
                    continue;
                }
                if ("subagent_progress".equals(info.event()) && info.taskId() != null) {
                    Long last = lastProgress.get(info.taskId());
                    if (last != null && last != lineNo) {
                        continue;
                    }
                }
                List<Map<String, Object>> changed = "result".equals(info.event())
                        ? resultFiles.get(info.seq()) : null;
                emitter.send(frameOf(info, line, changed));
            }
        }
    }

    private static InputStream openAt(Path f, long offset) throws IOException {
        InputStream in = Files.newInputStream(f);
        try {
            if (offset > 0) {
                in.skipNBytes(offset);
            }
            return in;
        } catch (IOException e) {
            try {
                in.close();
            } catch (IOException ignored) {
                // 关闭失败不覆盖原始异常
            }
            throw e;
        }
    }

    /**
     * 从文件尾部倒读，找到第一个 seq &gt; afterSeq 的行起始字节偏移。
     * 只读 ASCII 的 {"seq": 前缀与换行符，不会把 UTF-8 多字节字符切坏。
     */
    private static long tailStartOffset(Path f, long afterSeq) throws IOException {
        long size = Files.size(f);
        if (size == 0) {
            return 0;
        }
        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.READ)) {
            long end = size;
            while (end > 0) {
                long lineEnd = end;
                if (lineEnd > 0 && byteAt(ch, lineEnd - 1) == '\n') {
                    lineEnd--;
                }
                if (lineEnd > 0 && byteAt(ch, lineEnd - 1) == '\r') {
                    lineEnd--;
                }
                long prevNl = prevNewline(ch, lineEnd);
                long lineStart = prevNl + 1;
                long seq = prefixSeq(ch, lineStart, lineEnd);
                if (seq >= 0 && seq <= afterSeq) {
                    return end;
                }
                if (lineStart == 0) {
                    break;
                }
                end = lineStart;
            }
        }
        return 0;
    }

    private static int byteAt(FileChannel ch, long pos) throws IOException {
        ByteBuffer one = ByteBuffer.allocate(1);
        readFully(ch, one, pos);
        return one.get(0) & 0xff;
    }

    private static long prevNewline(FileChannel ch, long before) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(8192);
        long pos = before;
        while (pos > 0) {
            long start = Math.max(0, pos - buf.capacity());
            int len = (int) (pos - start);
            buf.clear();
            buf.limit(len);
            readFully(ch, buf, start);
            for (int i = len - 1; i >= 0; i--) {
                if (buf.get(i) == '\n') {
                    return start + i;
                }
            }
            pos = start;
        }
        return -1;
    }

    private static void readFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
        long p = pos;
        while (buf.hasRemaining()) {
            int n = ch.read(buf, p);
            if (n < 0) {
                break;
            }
            p += n;
        }
    }

    private static long prefixSeq(FileChannel ch, long start, long end) throws IOException {
        if (end - start < 8) {
            return -1;
        }
        int len = (int) Math.min(48, end - start);
        ByteBuffer buf = ByteBuffer.allocate(len);
        readFully(ch, buf, start);
        byte[] b = buf.array();
        byte[] prefix = {'{', '"', 's', 'e', 'q', '"', ':'};
        for (int i = 0; i < prefix.length; i++) {
            if (b[i] != prefix[i]) {
                return -1;
            }
        }
        long seq = 0;
        boolean any = false;
        for (int i = prefix.length; i < b.length; i++) {
            byte c = b[i];
            if (c >= '0' && c <= '9') {
                seq = seq * 10 + (c - '0');
                any = true;
            } else if (c == ',' || c == '}') {
                break;
            } else {
                return -1;
            }
        }
        return any ? seq : -1;
    }

    /** 轻量事件记录：每行只解析一次，字段顺序无关，替代裸字符串 contains。 */
    private record LineInfo(long seq, String event, String taskId, boolean hasChangedFiles,
                            Map<String, Object> change, boolean standard, int payloadStart) {
    }

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private static LineInfo inspect(String line) {
        long seq = -1;
        String event = null;
        String taskId = null;
        boolean hasChangedFiles = false;
        Map<String, Object> change = null;
        try (JsonParser p = Json.mapper().getFactory().createParser(line)) {
            if (p.nextToken() != JsonToken.START_OBJECT) {
                return null;
            }
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                String name = p.currentName();
                JsonToken v = p.nextToken();
                if ("seq".equals(name) && v != null && v.isNumeric()) {
                    seq = p.getLongValue();
                } else if ("event".equals(name) && v == JsonToken.VALUE_STRING) {
                    event = p.getText();
                } else if ("task_id".equals(name) && v == JsonToken.VALUE_STRING) {
                    taskId = p.getText();
                } else if ("changed_files".equals(name)) {
                    hasChangedFiles = true;
                    p.skipChildren();
                } else if ("change".equals(name) && v == JsonToken.START_OBJECT) {
                    change = Json.mapper().readValue(p, MAP_TYPE);
                } else {
                    p.skipChildren();
                }
            }
        } catch (Exception e) {
            log.debug("sse inspect line fail msg={}", e.getMessage());
            return null;
        }
        if (seq < 0 || event == null) {
            return null;
        }
        int payloadStart = -1;
        if (line.startsWith("{\"seq\":")) {
            int comma = line.indexOf(',', 7);
            if (comma > 7) {
                payloadStart = comma;
            }
        }
        return new LineInfo(seq, event, taskId, hasChangedFiles, change, payloadStart > 0, payloadStart);
    }

    /** 旧轨迹的 result 不带变更清单：按本轮 tool_result.change 累计，补发时附到 result 帧上。 */
    private static void accumulateTurnFiles(LineInfo info, LinkedHashMap<String, Map<String, Object>> cur,
                                            Map<Long, List<Map<String, Object>>> byResult) {
        if ("result".equals(info.event())) {
            if (!info.hasChangedFiles() && !cur.isEmpty()) {
                byResult.put(info.seq(), new ArrayList<>(cur.values()));
            }
            cur.clear();
            return;
        }
        if (!"tool_result".equals(info.event()) || info.change() == null) {
            return;
        }
        Map<?, ?> ch = info.change();
        Object p = ch.get("path");
        if (!(p instanceof String path) || path.isBlank()) {
            return;
        }
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("path", path);
        f.put("kind", ch.get("kind") instanceof String k ? k : "modified");
        cur.put(path, f);
    }

    /**
     * 轨迹行 → SSE 帧：标准头 {"seq":N,...} 走字符串拼接（去掉 seq、插入 replayed），
     * 避免每行 Json.readMap/Json.write 往返；事件名已由 inspect 解析，顺序无关。
     */
    private static SseEmitter.SseEventBuilder frameOf(LineInfo info, String line,
                                                      List<Map<String, Object>> changedFiles) {
        long seq = info.seq() < 0 ? 0 : info.seq();
        if (changedFiles == null || changedFiles.isEmpty()) {
            if (info.standard()) {
                String json = "{\"replayed\":true" + line.substring(info.payloadStart());
                return SseEmitter.event().id("f" + seq).name(info.event()).data(json);
            }
            return frameOfFallback(line);
        }
        Map<String, Object> rec = Json.readMap(line);
        rec.remove("seq");
        rec.put("replayed", true);
        rec.put("changed_files", changedFiles);
        return SseEmitter.event().id("f" + seq).name(info.event()).data(Json.write(rec));
    }

    private static SseEmitter.SseEventBuilder frameOfFallback(String line) {
        Map<String, Object> rec = Json.readMap(line);
        long seq = rec.get("seq") instanceof Number n ? n.longValue() : 0;
        String event = String.valueOf(rec.get("event"));
        rec.remove("seq");
        rec.put("replayed", true);
        return SseEmitter.event().id("f" + seq).name(event).data(Json.write(rec));
    }
}
