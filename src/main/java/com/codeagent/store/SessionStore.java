package com.codeagent.store;

import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionState;
import com.codeagent.config.AppProps;
import com.codeagent.error.ErrorCode;
import com.codeagent.llm.ChatMessage;
import com.codeagent.util.Json;
import com.codeagent.util.Money;
import com.codeagent.util.Threads;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.LinkedHashSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import jakarta.annotation.PreDestroy;

/**
 * 会话轨迹落盘与恢复（详细设计 §2.5）。
 * 恢复以最后一次压缩产物为基线，并重建累计额度（红线 13/17）。
 */
@Component
public class SessionStore {

    private static final Logger log = LoggerFactory.getLogger(SessionStore.class);

    private final AppProps props;
    private final Map<String, AtomicLong> seqs = new ConcurrentHashMap<>();
    private final Map<String, StringBuilder> tokenBuffers = new ConcurrentHashMap<>();
    // 思考增量同样不逐条落盘，但聚合成整段随 assistant message 落盘：
    // 否则回放/重开会话后历史里一条「已思考」都没有
    private final Map<String, StringBuilder> thinkingBuffers = new ConcurrentHashMap<>();
    private final Map<String, Long> thinkingStarts = new ConcurrentHashMap<>();
    private final Map<String, Object> writeLocks = new ConcurrentHashMap<>();
    private final Map<String, Path> locations = new ConcurrentHashMap<>();

    /** 常驻 writer：避免每事件 open/write/close 四次 syscall；200ms 或 256KB 触发 flush。 */
    private static final int FLUSH_BYTES = 256 * 1024;
    private final Map<String, SessionWriter> writers = new ConcurrentHashMap<>();
    private final ScheduledExecutorService flushTicker = Threads.scheduled("session-flush", 1);

    private static final class SessionWriter {
        final Path path;
        final BufferedWriter out;
        long pending;
        long size;

        SessionWriter(Path path, BufferedWriter out) {
            this.path = path;
            this.out = out;
        }
    }

    private record RowCache(long mtime, long size, long titleM, long metaM, Map<String, Object> row) {
    }

    private record ListCache(long at, List<Map<String, Object>> rows) {
    }

    private record StatsCache(long mtime, long size, Map<String, Object> stats) {
    }

    private static final long LIST_TTL_MS = 2_000;
    private static final long STATS_TAIL_FAST = 512L * 1024;
    private static final long STATS_TAIL_MAX = 32L * 1024 * 1024;
    private static final byte[] RESULT_MARKER =
            "\"event\":\"result\"".getBytes(StandardCharsets.UTF_8);
    private final Map<String, RowCache> rowCaches = new ConcurrentHashMap<>();
    private final Map<String, StatsCache> statsCaches = new ConcurrentHashMap<>();
    private volatile ListCache listCache;
    private volatile ListCache archivedCache;

    public SessionStore(AppProps props) {
        this.props = props;
        migrateLegacy();
        flushTicker.scheduleWithFixedDelay(this::flushWriters, 200, 200, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void shutdown() {
        flushTicker.shutdownNow();
        for (String id : new ArrayList<>(writers.keySet())) {
            closeWriter(id);
        }
    }

    private void flushWriters() {
        for (String id : new ArrayList<>(writers.keySet())) {
            Object lock = writeLocks.computeIfAbsent(id, k -> new Object());
            synchronized (lock) {
                SessionWriter w = writers.get(id);
                if (w != null) {
                    flushLocked(w);
                }
            }
        }
    }

    private void flushLocked(SessionWriter w) {
        if (w.pending <= 0) {
            return;
        }
        try {
            w.out.flush();
        } catch (Exception e) {
            log.debug("session flush fail file={} msg={}", w.path, e.getMessage());
            // 下一次写入会用 store_error 反馈
        }
        w.pending = 0;
    }

    private void closeWriter(String sessionId) {
        Object lock = writeLocks.computeIfAbsent(sessionId, k -> new Object());
        synchronized (lock) {
            SessionWriter w = writers.remove(sessionId);
            if (w == null) {
                return;
            }
            try {
                w.out.close();
            } catch (Exception ignored) {
                // 关闭失败不影响后续重开
            }
        }
    }

    public Path dir() {
        return Path.of(props.getHome(), "sessions");
    }

    /** 按项目隔离：sessions/p/<工作区哈希>/，哈希 = sha256(绝对路径 normalize) 前 12 位。 */
    public static String workspaceHash(String workspace) {
        String norm = Path.of(workspace == null ? "" : workspace).toAbsolutePath().normalize().toString();
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest(norm.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    public Path projectDir(String workspace) {
        return dir().resolve("p").resolve(workspaceHash(workspace));
    }

    private Path baseOf(String sessionId) {
        Path cached = locations.get(sessionId);
        if (cached != null) {
            return cached;
        }
        Path legacy = dir();
        if (Files.exists(legacy.resolve(sessionId + ".jsonl"))
                || Files.exists(legacy.resolve("archive").resolve(sessionId + ".jsonl"))) {
            locations.put(sessionId, legacy);
            return legacy;
        }
        Path pRoot = dir().resolve("p");
        try (var st = Files.list(pRoot)) {
            for (Path p : st.toList()) {
                if (Files.exists(p.resolve(sessionId + ".jsonl"))
                        || Files.exists(p.resolve("archive").resolve(sessionId + ".jsonl"))) {
                    locations.put(sessionId, p);
                    return p;
                }
            }
        } catch (Exception ignored) {
            // p/ 不存在视为未定位
        }
        return legacy;
    }

    /** 旧平铺布局一次性迁移到按项目目录（含旧归档区）。 */
    private synchronized void migrateLegacy() {
        try {
            if (!Files.isDirectory(dir())) {
                return;
            }
            try (var st = Files.list(dir())) {
                for (Path p : st.toList()) {
                    String n = p.getFileName().toString();
                    if (!n.endsWith(".jsonl")) {
                        continue;
                    }
                    String sid = n.substring(0, n.length() - 6);
                    Path base = projectDir(workspaceOfTrajectory(p));
                    Files.createDirectories(base);
                    move(p, base.resolve(n));
                    Path t = dir().resolve(sid + ".title");
                    if (Files.exists(t)) {
                        move(t, base.resolve(sid + ".title"));
                    }
                    locations.put(sid, base);
                }
            }
            Path oldArchive = dir().resolve("archive");
            if (Files.isDirectory(oldArchive)) {
                try (var st = Files.list(oldArchive)) {
                    for (Path p : st.toList()) {
                        String n = p.getFileName().toString();
                        if (!n.endsWith(".jsonl")) {
                            continue;
                        }
                        String sid = n.substring(0, n.length() - 6);
                        Path base = projectDir(workspaceOfTrajectory(p));
                        Files.createDirectories(base.resolve("archive"));
                        move(p, base.resolve("archive").resolve(n));
                        Path t = oldArchive.resolve(sid + ".title");
                        if (Files.exists(t)) {
                            move(t, base.resolve("archive").resolve(sid + ".title"));
                        }
                        locations.put(sid, base);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("session layout migrate fail msg={}", e.getMessage());
            // 迁移失败保留旧布局可读，不阻断启动
        }
    }

    private String workspaceOfTrajectory(Path f) {
        try (var lines = Files.lines(f)) {
            return lines.limit(5)
                    .filter(l -> l.contains("\"session_start\""))
                    .map(l -> {
                        int i = l.indexOf("\"workspace\":\"");
                        if (i < 0) {
                            return "";
                        }
                        int from = i + "\"workspace\":\"".length();
                        int to = l.indexOf('"', from);
                        return to < 0 ? "" : l.substring(from, to);
                    })
                    .filter(s -> !s.isEmpty())
                    .findFirst().orElse("");
        } catch (Exception e) {
            log.debug("workspace of trajectory fail file={} msg={}", f, e.getMessage());
            return "";
        }
    }

    /** 归档独立目录：不参与自动保留清理，恢复/导出仍可用。 */
    public Path archiveDir() {
        return dir().resolve("archive");
    }

    public Path file(String sessionId) {
        checkId(sessionId);
        return baseOf(sessionId).resolve(sessionId + ".jsonl");
    }

    /** 会话轨迹记录的工作区根路径（隔离会话优先 worktree_path）；活跃/暂停/归档均可解析，未知返回 null。 */
    public String rootOf(String sessionId) {
        try {
            checkId(sessionId);
            Path f = baseOf(sessionId).resolve(sessionId + ".jsonl");
            if (!Files.exists(f)) {
                f = baseOf(sessionId).resolve("archive").resolve(sessionId + ".jsonl");
            }
            if (!Files.exists(f)) {
                return null;
            }
            try (var lines = Files.lines(f)) {
                for (String line : lines.limit(5).toList()) {
                    if (!line.contains("\"session_start\"")) {
                        continue;
                    }
                    Map<String, Object> rec = Json.readMap(line);
                    if (rec.get("worktree_path") instanceof String wt && !wt.isBlank()) {
                        return wt;
                    }
                    if (rec.get("workspace") instanceof String ws && !ws.isBlank()) {
                        return ws;
                    }
                }
            }
        } catch (Exception e) {
            log.debug("session root lookup fail session={} msg={}", sessionId, e.getMessage());
        }
        return null;
    }

    public record LastTurn(int turnStartRound, int turnRounds, List<Map<String, Object>> files) {
    }

    /**
     * 轨迹尾部的「最后一轮」：起始轮次、轮数与按轮累计的变更文件（path/kind/add/del）。
     * 后端重启后内存态的轮次/变更清单已丢，重载会话靠它把汇总与「本轮概览」还原到落盘实况：
     * 有未收口的新轮（最后一条 user_message 之后没有 result）返回该轮，否则返回最后完成的轮。
     */
    public LastTurn lastTurn(String sessionId, int totalRounds) {
        checkId(sessionId);
        Path f = baseOf(sessionId).resolve(sessionId + ".jsonl");
        if (!Files.exists(f)) {
            return new LastTurn(totalRounds, 0, List.of());
        }
        boolean running = false;
        int resultRounds = 0;
        int resultTurnRounds = 0;
        int budgetStart = -1;
        int budgetTurnRounds = 0;
        LinkedHashMap<String, Map<String, Object>> cur = new LinkedHashMap<>();
        LinkedHashMap<String, Map<String, Object>> last = new LinkedHashMap<>();
        try (BufferedReader reader = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                if (line.contains("\"event\":\"result\"")) {
                    Map<String, Object> rec = Json.readMap(line);
                    resultRounds = rec.get("rounds") instanceof Number n ? n.intValue() : resultRounds;
                    resultTurnRounds = rec.get("turn_rounds") instanceof Number n ? n.intValue() : resultTurnRounds;
                    running = false;
                    last = new LinkedHashMap<>(cur);
                    cur.clear();
                } else if (line.contains("\"event\":\"user_message\"")) {
                    Map<String, Object> rec = Json.readMap(line);
                    if (!Boolean.TRUE.equals(rec.get("queued")) && !Boolean.TRUE.equals(rec.get("steered"))) {
                        running = true;
                    }
                } else if (line.contains("\"event\":\"budget\"")) {
                    Map<String, Object> rec = Json.readMap(line);
                    if (rec.get("turn_start_round") instanceof Number n) {
                        budgetStart = n.intValue();
                    }
                    if (rec.get("turn_rounds") instanceof Number n) {
                        budgetTurnRounds = n.intValue();
                    }
                } else if (line.contains("\"event\":\"tool_result\"") && line.contains("\"change\":{")) {
                    Map<String, Object> rec = Json.readMap(line);
                    if (!(rec.get("change") instanceof Map<?, ?> ch)
                            || !(ch.get("path") instanceof String path) || path.isBlank()) {
                        continue;
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("path", path);
                    item.put("kind", ch.get("kind") instanceof String k ? k : "modified");
                    cur.put(path, item);
                }
            }
        } catch (Exception e) {
            // 轨迹读一半也不能让重载失败：按已完成轮返回
        }
        if (running) {
            int start = budgetStart >= 0 ? budgetStart : Math.max(0, totalRounds - budgetTurnRounds);
            return new LastTurn(start, budgetTurnRounds, List.copyOf(cur.values()));
        }
        int end = resultRounds > 0 ? resultRounds : totalRounds;
        return new LastTurn(Math.max(0, end - resultTurnRounds), resultTurnRounds, List.copyOf(last.values()));
    }

    public Path titleFile(String sessionId) {
        // 防目录遍历:标题侧车只接受内部生成的字母数字_- id(saveTitle/readTitle 对非法 id 静默不落盘)
        checkId(sessionId);
        return baseOf(sessionId).resolve(sessionId + ".title");
    }

    private static void checkId(String sessionId) {
        if (sessionId == null || !sessionId.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("非法会话 id:" + sessionId);
        }
    }

    private static void move(Path src, Path dst) throws Exception {
        Files.createDirectories(dst.getParent());
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public boolean isArchived(String sessionId) {
        checkId(sessionId);
        return Files.exists(baseOf(sessionId).resolve("archive").resolve(sessionId + ".jsonl"));
    }

    /** 归档：轨迹与标题侧车整体移入本项目 archive/。只接受不在册的会话（调用方校验）。 */
    public synchronized void archive(String sessionId) {
        checkId(sessionId);
        // 与 write() 共用每会话锁：移动与追写串行化，避免收尾写入重建顶层文件
        synchronized (writeLocks.computeIfAbsent(sessionId, k -> new Object())) {
            closeWriter(sessionId);
            if (isArchived(sessionId)) {
                throw new IllegalStateException("会话已归档：" + sessionId);
            }
            Path src = file(sessionId);
            if (!Files.exists(src)) {
                throw new IllegalArgumentException("会话轨迹不存在，无法归档：" + sessionId);
            }
            Path base = baseOf(sessionId);
            try {
                move(src, base.resolve("archive").resolve(sessionId + ".jsonl"));
                Path t = titleFile(sessionId);
                if (Files.exists(t)) {
                    move(t, base.resolve("archive").resolve(sessionId + ".title"));
                }
                Path meta = base.resolve(sessionId + ".meta.json");
                if (Files.exists(meta)) {
                    move(meta, base.resolve("archive").resolve(sessionId + ".meta.json"));
                }
            } catch (Exception e) {
                throw new IllegalStateException("归档失败：" + e.getMessage(), e);
            }
            invalidateLists();
        }
    }

    public synchronized void unarchive(String sessionId) {
        checkId(sessionId);
        synchronized (writeLocks.computeIfAbsent(sessionId, k -> new Object())) {
            closeWriter(sessionId);
            Path base = baseOf(sessionId);
            Path src = base.resolve("archive").resolve(sessionId + ".jsonl");
            if (!Files.exists(src)) {
                throw new IllegalArgumentException("归档轨迹不存在：" + sessionId);
            }
            if (Files.exists(base.resolve(sessionId + ".jsonl"))) {
                throw new IllegalStateException("活跃目录已存在同名会话：" + sessionId);
            }
            try {
                move(src, base.resolve(sessionId + ".jsonl"));
                Path t = base.resolve("archive").resolve(sessionId + ".title");
                if (Files.exists(t)) {
                    move(t, base.resolve(sessionId + ".title"));
                }
                Path meta = base.resolve("archive").resolve(sessionId + ".meta.json");
                if (Files.exists(meta)) {
                    move(meta, base.resolve(sessionId + ".meta.json"));
                }
            } catch (Exception e) {
                throw new IllegalStateException("恢复归档失败：" + e.getMessage(), e);
            }
            invalidateLists();
        }
    }

    /** 永久删除归档（不可恢复，调用方需用户确认）。 */
    public synchronized void deleteArchived(String sessionId) {
        checkId(sessionId);
        closeWriter(sessionId);
        Path base = baseOf(sessionId);
        Path f = base.resolve("archive").resolve(sessionId + ".jsonl");
        if (!Files.exists(f)) {
            throw new IllegalArgumentException("归档轨迹不存在：" + sessionId);
        }
        try {
            Files.delete(f);
            Files.deleteIfExists(base.resolve("archive").resolve(sessionId + ".title"));
            Files.deleteIfExists(base.resolve("archive").resolve(sessionId + ".meta.json"));
            statsCaches.remove(sessionId);
            log.info("archive deleted session={}", sessionId);
        } catch (Exception e) {
            throw new IllegalStateException("删除归档失败：" + e.getMessage(), e);
        }
        invalidateLists();
    }

    public void saveTitle(String sessionId, String title) {
        try {
            Path t = titleFile(sessionId);
            Files.createDirectories(t.getParent());
            Files.writeString(t, title,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            rowCaches.clear();
            invalidateLists();
        } catch (Exception e) {
            log.debug("title write fail session={} msg={}", sessionId, e.getMessage());
        }
    }

    public String readTitle(String sessionId) {
        try {
            Path f = titleFile(sessionId);
            if (!Files.exists(f)) {
                f = baseOf(sessionId).resolve("archive").resolve(sessionId + ".title");
            }
            if (Files.exists(f)) {
                String t = Files.readString(f).trim();
                return t.isBlank() ? null : t;
            }
        } catch (Exception e) {
            log.debug("title read fail session={} msg={}", sessionId, e.getMessage());
        }
        return null;
    }

    public void append(AgentSession session, String event, Map<String, Object> payload) {
        if (!session.persistTrajectory) {
            return;
        }
        if ("token".equals(event) || "thinking".equals(event)) {
            String mid = String.valueOf(payload.getOrDefault("message_id", "m"));
            String key = session.id + ":" + mid;
            if ("token".equals(event)) {
                tokenBuffers.computeIfAbsent(key, k -> new StringBuilder())
                        .append(String.valueOf(payload.getOrDefault("delta", "")));
            } else {
                thinkingBuffers.computeIfAbsent(key, k -> new StringBuilder())
                        .append(String.valueOf(payload.getOrDefault("delta", "")));
                thinkingStarts.putIfAbsent(key, System.currentTimeMillis());
            }
            return;
        }
        Map<String, Object> record = new LinkedHashMap<>();
        long seq = seqs.computeIfAbsent(session.id, k -> new AtomicLong()).incrementAndGet();
        record.put("seq", seq);
        record.put("ts", Instant.now().toString());
        record.put("event", event);
        record.putAll(payload);
        write(session, record);
    }

    /** 已落盘的最大轨迹序号（内存值，供 SSE 给实时帧标注文件序号）；未知返回 0。 */
    public long lastSeq(String sessionId) {
        AtomicLong a = seqs.get(sessionId);
        return a == null ? 0L : a.get();
    }

    /** 一条完整消息落一行，避免增量把文件撑爆。 */
    public void recordMessage(AgentSession session, ChatMessage message, String messageId) {
        StringBuilder buf = tokenBuffers.remove(session.id + ":" + messageId);
        Map<String, Object> payload = new LinkedHashMap<>(message.toMap());
        payload.put("message_id", messageId);
        if (buf != null && "assistant".equals(message.role) && (message.content == null || message.content.isEmpty())) {
            payload.put("content", buf.toString());
        }
        if ("assistant".equals(message.role)) {
            String key = session.id + ":" + messageId;
            StringBuilder think = thinkingBuffers.remove(key);
            Long started = thinkingStarts.remove(key);
            if (think != null && !think.isEmpty()) {
                payload.put("thinking", think.toString());
                if (started != null) {
                    payload.put("thinking_ms", Math.max(0, System.currentTimeMillis() - started));
                }
            }
        }
        append(session, "message", payload);
    }

    /** 读文件前把缓冲刷盘：回放/恢复/导出能看到最新事件。 */
    public void flush(String sessionId) {
        Object lock = writeLocks.get(sessionId);
        if (lock == null) {
            return;
        }
        synchronized (lock) {
            SessionWriter w = writers.get(sessionId);
            if (w != null) {
                flushLocked(w);
            }
        }
    }

    private void write(AgentSession session, Map<String, Object> record) {
        Object lock = writeLocks.computeIfAbsent(session.id, k -> new Object());
        synchronized (lock) {
            try {
                SessionWriter w = writers.get(session.id);
                // 归档/恢复归档会移动轨迹文件：旧句柄指向已移动的 inode，必须重开
                if (w != null && !Files.exists(w.path)) {
                    closeWriter(session.id);
                    w = null;
                }
                if (w == null) {
                    Path base = projectDir(session.workspace.toString());
                    locations.put(session.id, base);
                    Files.createDirectories(base);
                    Path f = base.resolve(session.id + ".jsonl");
                    if (!Files.exists(f)) {
                        Path archived = base.resolve("archive").resolve(session.id + ".jsonl");
                        if (Files.exists(archived)) {
                            // 删除=归档后循环线程的收尾 result 仍要落盘：追写归档轨迹，不重建顶层残留
                            f = archived;
                        } else if (session.cancelled.get()) {
                            return; // 轨迹已被永久删除，不复活
                        }
                    }
                    long size = Files.exists(f) ? Files.size(f) : 0;
                    BufferedWriter out = Files.newBufferedWriter(f, StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    w = new SessionWriter(f, out);
                    w.size = size;
                    writers.put(session.id, w);
                }
                String line = Json.write(record) + "\n";
                w.out.write(line);
                w.pending += line.length();
                w.size += line.length();
                if (w.size > props.getSessionFileMaxBytes()) {
                    session.extra.put("store_oversize", true);
                }
                if (w.pending >= FLUSH_BYTES) {
                    flushLocked(w);
                }
            } catch (Exception e) {
                log.error("store write fail session={} msg={}", session.id, e.getMessage());
                closeWriter(session.id);
                session.extra.put("store_error", "轨迹落盘失败：" + e.getMessage());
            }
        }
    }

    public record Restored(List<ChatMessage> history, long promptTokens, long completionTokens,
                           long cacheHit, long cacheMiss, BigDecimal cost, long activeMs, int rounds,
                           List<String> loadedSkills, String mode, String model, String workspace,
                           String worktreePath, String worktreeBranch, String worktreeRepo, String worktreeBase,
                           List<String> warnings, boolean incomplete, String costCurrency) {
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseRecordLine(String line, List<String> warnings, long lineNo, boolean last) {
        if (line.isBlank()) {
            return null;
        }
        try {
            Object o = Json.read(line);
            if (o instanceof Map<?, ?> m) {
                return (Map<String, Object>) m;
            }
            return null;
        } catch (RuntimeException e) {
            if (last) {
                warnings.add("末尾半截行已丢弃（崩溃时写一半）：行 " + lineNo);
            } else {
                warnings.add("轨迹第 " + lineNo + " 行损坏已跳过");
            }
            return null;
        }
    }

    public Restored restore(String sessionId) {
        Path f = file(sessionId);
        if (!Files.exists(f)) {
            f = baseOf(sessionId).resolve("archive").resolve(sessionId + ".jsonl");
        }
        if (!Files.exists(f)) {
            throw new IllegalArgumentException(ErrorCode.E_SESSION_NOT_FOUND + ": " + sessionId);
        }
        flush(sessionId);
        RestoreState st = new RestoreState();
        try (BufferedReader reader = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            // 单遍流式恢复：逐行解析并直接聚合，不再把整份轨迹的 Map 全部留在内存里
            String pendingLine = null;
            long pendingNo = 0;
            long lineNo = 0;
            String cur;
            while ((cur = reader.readLine()) != null) {
                lineNo++;
                if (pendingLine != null) {
                    st.accept(parseRecordLine(pendingLine, st.warnings, pendingNo, false));
                }
                pendingLine = cur;
                pendingNo = lineNo;
            }
            if (pendingLine != null) {
                st.accept(parseRecordLine(pendingLine, st.warnings, pendingNo, true));
            }
        } catch (Exception e) {
            log.error("restore fail session={} msg={}", sessionId, e.getMessage());
            throw new IllegalStateException(ErrorCode.E_SESSION_CORRUPT + ": " + e.getMessage(), e);
        }
        if (!st.warnings.isEmpty()) {
            log.warn("restore warnings session={} count={} first={}",
                    sessionId, st.warnings.size(), st.warnings.get(0));
        }
        seqs.put(sessionId, new AtomicLong(st.expected - 1));
        return st.finish();
    }

    /** 单遍恢复的可变聚合状态：每条记录读进来就消化掉，不保留记录列表。 */
    private final class RestoreState {
        final List<String> warnings = new ArrayList<>();
        boolean incomplete = false;
        long expected = 1;
        String summary = null;
        List<ChatMessage> afterBaseline = new ArrayList<>();
        long prompt = 0;
        long completion = 0;
        long hit = 0;
        long miss = 0;
        BigDecimal cost = BigDecimal.ZERO;
        long active = 0;
        int rounds = 0;
        String mode = null;
        String model = null;
        String workspace = null;
        String worktreePath = null;
        String worktreeBranch = null;
        String worktreeRepo = null;
        String worktreeBase = null;
        List<String> skills = new ArrayList<>();
        Set<String> costCurrencies = new LinkedHashSet<>();
        boolean openTurn = false;
        Set<String> asked = new LinkedHashSet<>();
        Set<String> answered = new HashSet<>();
        Set<String> askedQuestions = new LinkedHashSet<>();
        Set<String> answeredQuestions = new HashSet<>();

        @SuppressWarnings("unchecked")
        void accept(Map<String, Object> r) {
            if (r == null) {
                return;
            }
            long seq = r.get("seq") instanceof Number n ? n.longValue() : expected;
            if (seq != expected) {
                incomplete = true;
                warnings.add("seq 不连续：期望 " + expected + " 实际 " + seq + "，轨迹不完整但尽力恢复");
            }
            expected = seq + 1;
            String event = String.valueOf(r.get("event"));
            switch (event) {
                case "session_start" -> {
                    mode = r.get("mode") instanceof String x ? x : mode;
                    model = r.get("model") instanceof String x ? x : model;
                    workspace = r.get("workspace") instanceof String x ? x : workspace;
                    worktreePath = r.get("worktree_path") instanceof String x ? x : worktreePath;
                    worktreeBranch = r.get("worktree_branch") instanceof String x ? x : worktreeBranch;
                    worktreeRepo = r.get("worktree_repo") instanceof String x ? x : worktreeRepo;
                    worktreeBase = r.get("worktree_base") instanceof String x ? x : worktreeBase;
                }
                case "result" -> {
                    openTurn = false;
                    prompt += longVal(r.get("prompt_tokens"));
                    completion += longVal(r.get("completion_tokens"));
                    hit += longVal(r.get("cache_hit_tokens"));
                    miss += longVal(r.get("cache_miss_tokens"));
                    BigDecimal parsedCost = Money.of(r.get("cost_total"));
                    if (parsedCost != null) {
                        cost = parsedCost;
                    }
                    if (r.get("currency") instanceof String c && !c.isBlank()) {
                        costCurrencies.add(c);
                    }
                    if (r.get("active_ms") instanceof Number n) {
                        active = n.longValue();
                    }
                    if (r.get("rounds") instanceof Number n) {
                        rounds = Math.max(rounds, n.intValue());
                    }
                }
                case "message" -> {
                    if ("user".equals(String.valueOf(r.get("role")))) {
                        openTurn = true;
                    }
                    afterBaseline.add(ChatMessage.fromMap(r));
                }
                case "tool_call" -> {
                    if ("LoadSkill".equals(r.get("name")) && r.get("args") instanceof Map<?, ?> am) {
                        Object skill = ((Map<String, Object>) am).get("skill");
                        if (skill instanceof String x && !skills.contains(x)) {
                            skills.add(x);
                        }
                    }
                }
                case "compressed" -> {
                    if ("summary".equals(r.get("kind")) && r.get("summary") instanceof String x) {
                        summary = x;
                        afterBaseline = new ArrayList<>();
                    }
                }
                case "permission_ask" -> {
                    if (r.get("request_id") instanceof String rid) {
                        asked.add(rid);
                    }
                }
                case "permission_result" -> {
                    if (r.get("request_id") instanceof String rid) {
                        answered.add(rid);
                    }
                }
                case "question_ask" -> {
                    if (r.get("request_id") instanceof String rid) {
                        askedQuestions.add(rid);
                    }
                }
                case "question_result" -> {
                    if (r.get("request_id") instanceof String rid) {
                        answeredQuestions.add(rid);
                    }
                }
                default -> {
                }
            }
        }

        Restored finish() {
            List<ChatMessage> history = new ArrayList<>();
            if (summary != null) {
                history.add(ChatMessage.user("[早前会话摘要] " + summary));
            }
            history.addAll(afterBaseline);
            // 任务级断点：最后一个用户消息之后没有 result，说明崩溃/强退在轮中，台账与需求仍可接续
            if (openTurn) {
                warnings.add("检测到上一轮未收尾（崩溃或进程退出）：工具配对已修复，台账/需求原文/验收证据均保留，"
                        + "直接发消息即可从断点继续，无需重建会话");
            }
            int fixed = repairPairing(history);
            if (fixed > 0) {
                warnings.add("修复 " + fixed + " 个孤立工具调用，补「结果未知」合成结果（不声称成功也不声称失败）");
            }
            asked.removeAll(answered);
            if (!asked.isEmpty()) {
                warnings.add("恢复时挂起审批一律按拒绝处理（未执行）：" + asked
                        + "。副作用未发生，需要就重新发起并由用户重新裁决。");
            }
            askedQuestions.removeAll(answeredQuestions);
            if (!askedQuestions.isEmpty()) {
                warnings.add("恢复时挂起提问按未作答处理（未记录答案）：" + askedQuestions
                        + "。若需要该决定，请重新提问或按正文中的默认方案继续。");
            }
            if (!skills.isEmpty()) {
                warnings.add("按轨迹重建技能注册：" + skills);
            }
            String costCurrency = null;
            if (costCurrencies.size() == 1) {
                costCurrency = costCurrencies.iterator().next();
            } else if (costCurrencies.size() > 1) {
                costCurrency = "MIXED";
                warnings.add("历史金额混用多种币种 " + costCurrencies + "，cost_total 为不同币种数值直接累加，不可当作金额总量");
            }
            return new Restored(history, prompt, completion, hit, miss, cost, active, rounds, skills, mode, model,
                    workspace, worktreePath, worktreeBranch, worktreeRepo, worktreeBase, warnings, incomplete,
                    costCurrency);
        }
    }

    /** 孤立 tool_use_id 补合成结果。内容刻意不猜成败。 */
    private int repairPairing(List<ChatMessage> history) {
        int fixed = 0;
        // 先建一次索引：原来每条 tool_calls 都全表 anyMatch，长历史恢复退化为 O(n²)
        Set<String> answered = new HashSet<>();
        for (ChatMessage m : history) {
            if ("tool".equals(m.role) && m.toolUseId != null) {
                answered.add(m.toolUseId);
            }
        }
        for (int i = 0; i < history.size(); i++) {
            ChatMessage m = history.get(i);
            if (!m.hasToolCalls()) {
                continue;
            }
            for (var tc : m.toolCalls) {
                boolean paired = !answered.add(tc.id);
                if (!paired) {
                    int insert = i + 1;
                    while (insert < history.size() && "tool".equals(history.get(insert).role)) {
                        insert++;
                    }
                    history.add(insert, ChatMessage.tool(tc.id,
                            "工具执行被中断，结果未知。如需确认副作用（文件是否已写、命令是否已执行），请先读取现状再决定，不要假定已完成或已失败。"));
                    fixed++;
                }
            }
        }
        return fixed;
    }

    private long longVal(Object o) {
        return o instanceof Number n ? n.longValue() : 0;
    }

    public List<Map<String, Object>> list() {
        ListCache c = listCache;
        if (c != null && System.currentTimeMillis() - c.at() < LIST_TTL_MS) {
            return c.rows();
        }
        List<Map<String, Object>> out = new ArrayList<>(scan(dir()));
        Path pRoot = dir().resolve("p");
        try (var st = Files.list(pRoot)) {
            st.filter(Files::isDirectory).forEach(p -> out.addAll(scan(p)));
        } catch (Exception e) {
            log.debug("session list scan p/ skip msg={}", e.getMessage());
        }
        out.sort((a, b) -> String.valueOf(b.get("modified")).compareTo(String.valueOf(a.get("modified"))));
        List<Map<String, Object>> rows = List.copyOf(out);
        listCache = new ListCache(System.currentTimeMillis(), rows);
        return rows;
    }

    public List<Map<String, Object>> listArchived() {
        ListCache c = archivedCache;
        if (c != null && System.currentTimeMillis() - c.at() < LIST_TTL_MS) {
            return c.rows();
        }
        List<Map<String, Object>> out = new ArrayList<>(scan(archiveDir()));
        Path pRoot = dir().resolve("p");
        try (var st = Files.list(pRoot)) {
            st.filter(Files::isDirectory).forEach(p -> out.addAll(scan(p.resolve("archive"))));
        } catch (Exception e) {
            log.debug("session list scan p/ skip msg={}", e.getMessage());
        }
        out.sort((a, b) -> String.valueOf(b.get("modified")).compareTo(String.valueOf(a.get("modified"))));
        List<Map<String, Object>> rows = List.copyOf(out);
        archivedCache = new ListCache(System.currentTimeMillis(), rows);
        return rows;
    }

    private void invalidateLists() {
        listCache = null;
        archivedCache = null;
    }

    /**
     * 暂停/归档会话的统计摘要：金额、币种、轮次、模型。
     * 列表行原本只有标题与大小，卡片金额因此恒为 0；这些值都记在轮末 result 事件里，
     * 这里只从尾部窗口倒找最后一条，按 mtime+size 缓存，列表轮询不重复读盘。
     */
    public Map<String, Object> summary(String sessionId) {
        checkId(sessionId);
        Path base = baseOf(sessionId);
        Path f = base.resolve(sessionId + ".jsonl");
        if (!Files.exists(f)) {
            f = base.resolve("archive").resolve(sessionId + ".jsonl");
        }
        try {
            long mtime = Files.getLastModifiedTime(f).toMillis();
            long size = Files.size(f);
            StatsCache c = statsCaches.get(sessionId);
            if (c != null && c.mtime() == mtime && c.size() == size) {
                return c.stats();
            }
            Map<String, Object> stats = scanSummary(f, size);
            statsCaches.put(sessionId, new StatsCache(mtime, size, stats));
            return stats;
        } catch (Exception e) {
            log.debug("session summary fail session={} msg={}", sessionId, e.getMessage());
            return Map.of();
        }
    }

    private Map<String, Object> scanSummary(Path f, long size) {
        Map<String, Object> out = new LinkedHashMap<>();
        readStartModel(f, out);
        // 正常暂停会话最后一条 result 就在文件尾；中途暂停会被后续流式事件推远，先扫近端再放大窗口
        for (long cap : new long[]{STATS_TAIL_FAST, STATS_TAIL_MAX}) {
            long from = Math.max(0, size - cap);
            try {
                if (scanResultLine(f, from, size, out)) {
                    return out;
                }
            } catch (Exception e) {
                log.debug("session summary window fail file={} from={} msg={}", f, from, e.getMessage());
                // 该窗口读不到就继续放大
            }
            if (from == 0) {
                break;
            }
        }
        return out;
    }

    /** 在 [from,size) 窗口里倒找最后一条完整 result 行，命中即填摘要。 */
    private boolean scanResultLine(Path f, long from, long size, Map<String, Object> out) throws Exception {
        int len = (int) (size - from);
        if (len <= 0) {
            return false;
        }
        byte[] window = new byte[len];
        try (var ch = FileChannel.open(f, StandardOpenOption.READ)) {
            ByteBuffer bb = ByteBuffer.wrap(window);
            while (bb.hasRemaining() && ch.read(bb, from + bb.position()) > 0) {
                // 读满窗口
            }
        }
        byte[] marker = RESULT_MARKER;
        int idx = lastIndexOf(window, marker, window.length);
        while (idx >= 0) {
            int end = indexOf(window, (byte) '\n', idx);
            int start = lastIndexOf(window, (byte) '\n', idx - 1) + 1;
            // 行首落在窗口外（更早还有内容）说明该行被截断；末行无换行同理不解析
            boolean truncated = (start == 0 && from > 0) || end < 0;
            if (!truncated) {
                try {
                    Map<String, Object> rec = Json.readMap(
                            new String(window, start, end - start, StandardCharsets.UTF_8));
                    if ("result".equals(rec.get("event"))) {
                        BigDecimal cost = Money.of(rec.get("cost_total"));
                        if (cost != null) {
                            out.put("cost", cost);
                        }
                        if (rec.get("currency") instanceof String cur && !cur.isBlank()) {
                            out.put("cost_currency", cur);
                        }
                        if (rec.get("rounds") instanceof Number n) {
                            out.put("rounds", n.intValue());
                        }
                        return true;
                    }
                } catch (Exception e) {
                    log.debug("session summary line skip file={} msg={}", f, e.getMessage());
                    // 残行/异常行跳过，继续向前找
                }
            }
            idx = idx > 0 ? lastIndexOf(window, marker, idx - 1) : -1;
        }
        return false;
    }

    private static int lastIndexOf(byte[] buf, byte[] pat, int from) {
        for (int i = Math.min(from, buf.length - pat.length); i >= 0; i--) {
            boolean hit = true;
            for (int j = 0; j < pat.length; j++) {
                if (buf[i + j] != pat[j]) {
                    hit = false;
                    break;
                }
            }
            if (hit) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOf(byte[] buf, byte b, int from) {
        for (int i = Math.max(0, from); i < buf.length; i++) {
            if (buf[i] == b) {
                return i;
            }
        }
        return -1;
    }

    private static int lastIndexOf(byte[] buf, byte b, int from) {
        for (int i = Math.min(from, buf.length - 1); i >= 0; i--) {
            if (buf[i] == b) {
                return i;
            }
        }
        return -1;
    }

    private void readStartModel(Path f, Map<String, Object> out) {
        try (var in = Files.newInputStream(f)) {
            byte[] head = in.readNBytes(16 * 1024);
            String text = new String(head, StandardCharsets.UTF_8);
            int nl = text.indexOf('\n');
            Map<String, Object> rec = Json.readMap(nl >= 0 ? text.substring(0, nl) : text);
            if ("session_start".equals(rec.get("event"))
                    && rec.get("model") instanceof String model && !model.isBlank()) {
                out.put("model", model);
            }
        } catch (Exception e) {
            log.debug("session start model read fail file={} msg={}", f, e.getMessage());
            // 首行缺失/异常不影响金额摘要
        }
    }

    private List<Map<String, Object>> scan(Path d) {
        List<Map<String, Object>> out = new ArrayList<>();
        try (var st = Files.list(d)) {
            st.filter(p -> p.toString().endsWith(".jsonl")).forEach(p -> {
                Map<String, Object> m = rowOf(p);
                if (m != null) {
                    out.add(m);
                }
            });
        } catch (Exception e) {
            log.debug("session scan fail dir={} msg={}", d, e.getMessage());
            // 目录不存在返回空列表
        }
        return out;
    }

    /**
     * 单行元信息带 mtime 校验的缓存：原来每个文件 5 次 open（标题/工作区/元数据/大小/mtime），
     * 大目录列表轮询成为纯 IO 开销；现在只做 3–5 次 stat，未变更直接复用整行。
     */
    private Map<String, Object> rowOf(Path p) {
        String name = p.getFileName().toString();
        String sid = name.substring(0, name.length() - 6);
        try {
            long mtime = Files.getLastModifiedTime(p).toMillis();
            long size = Files.size(p);
            Path title = baseOf(sid).resolve(sid + ".title");
            if (!Files.exists(title)) {
                title = baseOf(sid).resolve("archive").resolve(sid + ".title");
            }
            long titleM = Files.exists(title) ? Files.getLastModifiedTime(title).toMillis() : -1;
            Path metaFile = baseOf(sid).resolve(sid + ".meta.json");
            if (!Files.exists(metaFile)) {
                metaFile = baseOf(sid).resolve("archive").resolve(sid + ".meta.json");
            }
            long metaM = Files.exists(metaFile) ? Files.getLastModifiedTime(metaFile).toMillis() : -1;
            String key = p.toAbsolutePath().normalize().toString();
            RowCache cached = rowCaches.get(key);
            if (cached != null && cached.mtime() == mtime && cached.size() == size
                    && cached.titleM() == titleM && cached.metaM() == metaM) {
                return cached.row();
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("session_id", sid);
            String titleText = readTitle(sid);
            if (titleText != null) {
                m.put("title", titleText);
            }
            String ws = workspaceOfTrajectory(p);
            if (!ws.isEmpty()) {
                m.put("workspace", ws);
            }
            Map<String, Object> meta = readMeta(sid);
            if (!meta.isEmpty()) {
                m.put("meta", meta);
            }
            m.put("bytes", size);
            m.put("modified", Instant.ofEpochMilli(mtime).toString());
            rowCaches.put(key, new RowCache(mtime, size, titleM, metaM, m));
            return m;
        } catch (Exception e) {
            log.debug("session row build fail file={} msg={}", p, e.getMessage());
            return null;
        }
    }

    public String export(AgentSession session, Path exportsDir) throws Exception {
        flush(session.id);
        Files.createDirectories(exportsDir);
        String name = "export-" + session.id + "-" + System.currentTimeMillis() + ".jsonl";
        Path target = exportsDir.resolve(name);
        Path src = file(session.id);
        if (!Files.exists(src)) {
            throw new IllegalStateException("会话轨迹不存在，无法导出：" + src);
        }
        long usable = Files.getFileStore(exportsDir).getUsableSpace();
        long need = Files.size(src);
        if (usable < need) {
            throw new IllegalStateException("磁盘不足，导出中止：需要 " + need + " 字节，可用 " + usable + " 字节");
        }
        Files.copy(src, target);
        return target.toString();
    }

    public void resetSeq(String sessionId) {
        seqs.remove(sessionId);
    }

    /** 会话元数据侧车：置顶/自定义分组/未读标记（Qoder 式侧栏交互）。 */
    @SuppressWarnings("unchecked")
    public Map<String, Object> readMeta(String sessionId) {
        try {
            Path f = baseOf(sessionId).resolve(sessionId + ".meta.json");
            if (!Files.exists(f)) {
                f = baseOf(sessionId).resolve("archive").resolve(sessionId + ".meta.json");
            }
            if (Files.exists(f)) {
                Object o = Json.read(Files.readString(f));
                if (o instanceof Map<?, ?> m) {
                    return new LinkedHashMap<>((Map<String, Object>) m);
                }
            }
        } catch (Exception e) {
            log.debug("session meta read fail session={} msg={}", sessionId, e.getMessage());
            // 元数据读不到按空处理
        }
        return new LinkedHashMap<>();
    }

    public void saveMeta(String sessionId, Map<String, Object> meta) {
        try {
            Path f = baseOf(sessionId).resolve(sessionId + ".meta.json");
            Files.createDirectories(f.getParent());
            Files.writeString(f, Json.write(meta),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            rowCaches.clear();
            invalidateLists();
        } catch (Exception e) {
            log.debug("session meta write fail session={} msg={}", sessionId, e.getMessage());
            // 元数据落盘失败不影响会话运行
        }
    }

    public SessionState stateOf(AgentSession s) {
        return s.state;
    }
}