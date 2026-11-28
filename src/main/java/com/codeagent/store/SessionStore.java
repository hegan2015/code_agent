package com.codeagent.store;

import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionState;
import com.codeagent.config.AppProps;
import com.codeagent.error.ErrorCode;
import com.codeagent.llm.ChatMessage;
import com.codeagent.util.Json;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 会话轨迹落盘与恢复（详细设计 §2.5）。
 * 恢复以最后一次压缩产物为基线，并重建累计额度（红线 13/17）。
 */
@Component
public class SessionStore {

    private final AppProps props;
    private final Map<String, AtomicLong> seqs = new ConcurrentHashMap<>();
    private final Map<String, StringBuilder> tokenBuffers = new ConcurrentHashMap<>();
    private final Map<String, Object> writeLocks = new ConcurrentHashMap<>();

    public SessionStore(AppProps props) {
        this.props = props;
    }

    public Path dir() {
        return Path.of(props.getHome(), "sessions");
    }

    public Path file(String sessionId) {
        return dir().resolve(sessionId + ".jsonl");
    }

    public Path titleFile(String sessionId) {
        // 防目录遍历:标题侧车只接受内部生成的字母数字_- id(saveTitle/readTitle 对非法 id 静默不落盘)
        if (sessionId == null || !sessionId.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("非法会话 id:" + sessionId);
        }
        return dir().resolve(sessionId + ".title");
    }

    public void saveTitle(String sessionId, String title) {
        try {
            Files.createDirectories(dir());
            Files.writeString(titleFile(sessionId), title,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (Exception ignored) {
            // 标题落盘失败不影响会话运行
        }
    }

    public String readTitle(String sessionId) {
        try {
            Path f = titleFile(sessionId);
            if (Files.exists(f)) {
                String t = Files.readString(f).trim();
                return t.isBlank() ? null : t;
            }
        } catch (Exception ignored) {
            // 读不到标题回退默认
        }
        return null;
    }

    public void append(AgentSession session, String event, Map<String, Object> payload) {
        if ("token".equals(event) || "thinking".equals(event)) {
            if ("token".equals(event)) {
                String mid = String.valueOf(payload.getOrDefault("message_id", "m"));
                tokenBuffers.computeIfAbsent(session.id + ":" + mid, k -> new StringBuilder())
                        .append(String.valueOf(payload.getOrDefault("delta", "")));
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

    /** 一条完整消息落一行，避免增量把文件撑爆。 */
    public void recordMessage(AgentSession session, ChatMessage message, String messageId) {
        StringBuilder buf = tokenBuffers.remove(session.id + ":" + messageId);
        Map<String, Object> payload = new LinkedHashMap<>(message.toMap());
        payload.put("message_id", messageId);
        if (buf != null && "assistant".equals(message.role) && (message.content == null || message.content.isEmpty())) {
            payload.put("content", buf.toString());
        }
        append(session, "message", payload);
    }

    private void write(AgentSession session, Map<String, Object> record) {
        Object lock = writeLocks.computeIfAbsent(session.id, k -> new Object());
        synchronized (lock) {
            try {
                Files.createDirectories(dir());
                Path f = file(session.id);
                if (Files.exists(f) && Files.size(f) > props.getSessionFileMaxBytes()) {
                    session.extra.put("store_oversize", true);
                }
                Files.writeString(f, Json.write(record) + "\n",
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (Exception e) {
                session.extra.put("store_error", "轨迹落盘失败：" + e.getMessage());
            }
        }
    }

    public record Restored(List<ChatMessage> history, long promptTokens, long completionTokens,
                           long cacheHit, long cacheMiss, double cost, long activeMs, int rounds,
                           List<String> loadedSkills, String mode, String workspace,
                           List<String> warnings, boolean incomplete) {
    }

    @SuppressWarnings("unchecked")
    public Restored restore(String sessionId) {
        Path f = file(sessionId);
        if (!Files.exists(f)) {
            throw new IllegalArgumentException(ErrorCode.E_SESSION_NOT_FOUND + ": " + sessionId);
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(f);
        } catch (Exception e) {
            throw new IllegalStateException(ErrorCode.E_SESSION_CORRUPT + ": " + e.getMessage(), e);
        }
        List<Map<String, Object>> records = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            try {
                Object o = Json.read(line);
                if (o instanceof Map<?, ?> m) {
                    records.add((Map<String, Object>) m);
                }
            } catch (RuntimeException e) {
                if (i == lines.size() - 1) {
                    warnings.add("末尾半截行已丢弃（崩溃时写一半）：行 " + (i + 1));
                } else {
                    warnings.add("轨迹第 " + (i + 1) + " 行损坏已跳过");
                }
            }
        }
        boolean incomplete = false;
        long expected = 1;
        for (Map<String, Object> r : records) {
            long seq = r.get("seq") instanceof Number n ? n.longValue() : expected;
            if (seq != expected) {
                incomplete = true;
                warnings.add("seq 不连续：期望 " + expected + " 实际 " + seq + "，轨迹不完整但尽力恢复");
            }
            expected = seq + 1;
        }

        int baseline = -1;
        String summary = null;
        for (int i = 0; i < records.size(); i++) {
            Map<String, Object> r = records.get(i);
            if ("compressed".equals(r.get("event")) && "summary".equals(r.get("kind"))
                    && r.get("summary") instanceof String s) {
                baseline = i;
                summary = s;
            }
        }
        List<ChatMessage> history = new ArrayList<>();
        if (baseline >= 0) {
            history.add(ChatMessage.user("[早前会话摘要] " + summary));
        }
        long prompt = 0;
        long completion = 0;
        long hit = 0;
        long miss = 0;
        double cost = 0;
        long active = 0;
        int rounds = 0;
        String mode = null;
        String workspace = null;
        List<String> skills = new ArrayList<>();
        for (int i = 0; i < records.size(); i++) {
            Map<String, Object> r = records.get(i);
            String event = String.valueOf(r.get("event"));
            switch (event) {
                case "session_start" -> {
                    mode = r.get("mode") instanceof String s ? s : mode;
                    workspace = r.get("workspace") instanceof String s ? s : workspace;
                }
                case "result" -> {
                    prompt += longVal(r.get("prompt_tokens"));
                    completion += longVal(r.get("completion_tokens"));
                    hit += longVal(r.get("cache_hit_tokens"));
                    miss += longVal(r.get("cache_miss_tokens"));
                    if (r.get("cost_total") instanceof Number n) {
                        cost = n.doubleValue();
                    }
                    if (r.get("active_ms") instanceof Number n) {
                        active = n.longValue();
                    }
                    if (r.get("rounds") instanceof Number n) {
                        rounds = Math.max(rounds, n.intValue());
                    }
                }
                case "message" -> {
                    if (i > baseline) {
                        history.add(ChatMessage.fromMap(r));
                    }
                }
                case "tool_call" -> {
                    if ("LoadSkill".equals(r.get("name")) && r.get("args") instanceof Map<?, ?> am) {
                        Object skill = ((Map<String, Object>) am).get("skill");
                        if (skill instanceof String s && !skills.contains(s)) {
                            skills.add(s);
                        }
                    }
                }
                default -> {
                }
            }
        }
        int fixed = repairPairing(history);
        if (fixed > 0) {
            warnings.add("修复 " + fixed + " 个孤立工具调用，补「结果未知」合成结果（不声称成功也不声称失败）");
        }
        java.util.Set<String> asked = new java.util.LinkedHashSet<>();
        java.util.Set<String> answered = new java.util.HashSet<>();
        for (Map<String, Object> r : records) {
            Object rid = r.get("request_id");
            if (!(rid instanceof String rs)) {
                continue;
            }
            if ("permission_ask".equals(r.get("event"))) {
                asked.add(rs);
            } else if ("permission_result".equals(r.get("event"))) {
                answered.add(rs);
            }
        }
        asked.removeAll(answered);
        if (!asked.isEmpty()) {
            warnings.add("恢复时挂起审批一律按拒绝处理（未执行）：" + asked
                    + "。副作用未发生，需要就重新发起并由用户重新裁决。");
        }
        if (!skills.isEmpty()) {
            warnings.add("按轨迹重建技能注册：" + skills);
        }
        seqs.put(sessionId, new AtomicLong(expected - 1));
        return new Restored(history, prompt, completion, hit, miss, cost, active, rounds, skills, mode, workspace,
                warnings, incomplete);
    }

    /** 孤立 tool_use_id 补合成结果。内容刻意不猜成败。 */
    private int repairPairing(List<ChatMessage> history) {
        int fixed = 0;
        for (int i = 0; i < history.size(); i++) {
            ChatMessage m = history.get(i);
            if (!m.hasToolCalls()) {
                continue;
            }
            for (var tc : m.toolCalls) {
                boolean paired = history.stream()
                        .anyMatch(x -> "tool".equals(x.role) && tc.id.equals(x.toolUseId));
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
        List<Map<String, Object>> out = new ArrayList<>();
        try (var st = Files.list(dir())) {
            st.filter(p -> p.toString().endsWith(".jsonl")).forEach(p -> {
                Map<String, Object> m = new LinkedHashMap<>();
                String name = p.getFileName().toString();
                String sid = name.substring(0, name.length() - 6);
                m.put("session_id", sid);
                String title = readTitle(sid);
                if (title != null) {
                    m.put("title", title);
                }
                try {
                    m.put("bytes", Files.size(p));
                    m.put("modified", Files.getLastModifiedTime(p).toInstant().toString());
                } catch (Exception ignored) {
                    // 元信息读不到不影响列出
                }
                out.add(m);
            });
        } catch (Exception ignored) {
            // 目录不存在返回空列表
        }
        out.sort((a, b) -> String.valueOf(b.get("modified")).compareTo(String.valueOf(a.get("modified"))));
        return out;
    }

    public String export(AgentSession session, Path exportsDir) throws Exception {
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

    public SessionState stateOf(AgentSession s) {
        return s.state;
    }
}