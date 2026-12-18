package com.codeagent.web;

import com.codeagent.util.Json;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 事件流 → ConversationBlock 的统一投影：Web 与原生端只消费同一套块（快照 + 增量），
 * 原始 SSE 事件保留用于审批/提问/状态等旁路与诊断。块 id 确定性生成，回放与实时一致。
 */
public final class TimelineProjector {

    public static final int VERSION = 2;

    private static final Pattern UUID_RE = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", Pattern.CASE_INSENSITIVE);

    private static final Map<String, String> TOOL_LABELS = Map.ofEntries(
            Map.entry("Bash", "运行命令"),
            Map.entry("PowerShell", "运行命令"),
            Map.entry("ReadFile", "读取文件"),
            Map.entry("WriteFile", "写入文件"),
            Map.entry("EditFile", "编辑文件"),
            Map.entry("MultiEdit", "批量编辑"),
            Map.entry("Glob", "查找文件"),
            Map.entry("Grep", "搜索内容"),
            Map.entry("ListDir", "列出目录"),
            Map.entry("WebFetch", "抓取网页"),
            Map.entry("WebSearch", "搜索网页"),
            Map.entry("AskUserQuestion", "向你提问"),
            Map.entry("TodoWrite", "更新待办"),
            Map.entry("TaskCreate", "创建任务"),
            Map.entry("TaskUpdate", "更新任务"),
            Map.entry("TaskList", "查看任务"),
            Map.entry("TaskGet", "查看任务"),
            Map.entry("Skill", "调用技能"),
            Map.entry("CodeIntel", "代码检索"));

    public record Patch(List<Map<String, Object>> upserts, List<String> removes) {
        public boolean isEmpty() {
            return upserts.isEmpty() && removes.isEmpty();
        }
    }

    private final LinkedHashMap<String, Map<String, Object>> blocks = new LinkedHashMap<>();
    private int turnNo;
    private String turnId = "turn-0";
    private long turnStartTs;
    private final Map<String, String> thinkingByMsg = new LinkedHashMap<>();
    private final Map<String, String> textByMsg = new LinkedHashMap<>();
    private final Map<String, String> toolByUseId = new LinkedHashMap<>();
    private final Map<String, String> toolChangeByUseId = new LinkedHashMap<>();
    private final Map<String, String> subagentByTask = new LinkedHashMap<>();
    private String pendingFinalText = "";
    private String lastThinkingMsg;
    private String lastErrorBlockId;
    private String lastErrorSig;
    private int counter;
    private long lastSeq;

    public long lastSeq() {
        return lastSeq;
    }

    public static String label(String tool) {
        if (tool == null || tool.isBlank()) {
            return "工具";
        }
        return TOOL_LABELS.getOrDefault(tool, tool);
    }

    public List<Map<String, Object>> snapshotBlocks() {
        List<Map<String, Object>> out = new ArrayList<>(blocks.size());
        for (Map<String, Object> b : blocks.values()) {
            out.add(deepCopy(b));
        }
        return out;
    }

    public Patch apply(String event, Map<String, Object> payload, long ts, long seq) {
        Map<String, Object> p = payload == null ? Map.of() : payload;
        List<Map<String, Object>> upserts = new ArrayList<>();
        Set<String> removed = new LinkedHashSet<>();
        if (event == null) {
            return new Patch(List.of(), List.of());
        }
        long when = ts > 0 ? ts : System.currentTimeMillis();
        if (seq > lastSeq) {
            lastSeq = seq;
        }
        switch (event) {
            case "user_message" -> userMessage(p, when, seq, upserts, removed);
            case "token" -> token(p, when, seq, upserts, removed);
            case "thinking" -> thinking(p, when, seq, upserts, removed);
            case "message" -> message(p, when, seq, upserts, removed);
            case "tool_call" -> toolCall(p, when, seq, upserts);
            case "tool_result" -> toolResult(p, when, seq, upserts);
            case "question_ask" -> questionAsk(p, when, seq, upserts);
            case "question_result" -> questionResult(p, when, seq, upserts);
            case "permission_ask" -> permissionAsk(p, when, seq, upserts);
            case "permission_result" -> permissionResult(p, when, seq, upserts);
            case "error" -> error(p, when, seq, upserts);
            case "result" -> result(p, when, seq, upserts, removed);
            case "compacting" -> compacting(p, when, upserts);
            case "compressed" -> compressed(p, when, upserts);
            case "verify_run", "verify_nudge", "spec_card", "failure_hint", "cost_notice", "cost_estimate",
                 "model_switch", "second_opinion", "self_review", "subagent_start", "subagent_progress",
                 "subagent_done", "command_result", "workspace_lock", "plan_approved", "checkpoint_reverted",
                 "worktree", "pollution", "citation_warning", "rollback_suggestion", "lesson_saved",
                 "preference_saved",
                 "prompt_trim", "plan_review", "ambiguity_clarified", "second_opinion_request", "model_usage",
                 "budget", "todos", "tasks", "stage", "escalate" ->
                    notice(event, p, when, seq, upserts);
            default -> {
                // 未识别事件保留进本轮详情，原始载荷仍可通过原始 SSE 获取
                unknown(event, p, when, seq, upserts);
            }
        }
        upserts = dedupeUpserts(upserts, removed);
        return new Patch(upserts, new ArrayList<>(removed));
    }

    /** 轨迹行回放：去掉落盘外壳后喂给同一投影逻辑。 */
    public Patch applyRecord(Map<String, Object> rec) {
        Object seqObj = rec.get("seq");
        long seq = seqObj instanceof Number n ? n.longValue() : 0;
        long ts = parseTs(rec.get("ts"));
        String event = String.valueOf(rec.getOrDefault("event", ""));
        Map<String, Object> payload = new LinkedHashMap<>(rec);
        payload.remove("seq");
        payload.remove("ts");
        payload.remove("event");
        return apply(event, payload, ts, seq);
    }

    // ── 各事件投影 ─────────────────────────────────────────

    private void userMessage(Map<String, Object> p, long ts, long seq,
                             List<Map<String, Object>> upserts, Set<String> removed) {
        if (truthy(p.get("queued")) || truthy(p.get("steered"))) {
            return;
        }
        turnNo++;
        turnId = seq > 0 ? "t" + seq : "t" + turnNo + "-live";
        turnStartTs = ts;
        pendingFinalText = "";
        lastThinkingMsg = null;
        lastErrorBlockId = null;
        lastErrorSig = null;
        closeRunningThinking(ts, upserts);
        String text = str(p.getOrDefault("text", p.get("content")));
        if (truthy(p.get("internal"))) {
            String id = "notice-receipt-" + idPart(seq);
            Map<String, Object> b = block(id, "notice", ts);
            b.put("category", "system");
            b.put("scope", "detail");
            b.put("level", "info");
            b.put("title", "子代理回执");
            b.put("message", clip(text, 600));
            put(b, upserts);
            return;
        }
        String id = "user-" + turnId + "-" + idPart(seq);
        Map<String, Object> b = block(id, "user", ts);
        b.put("text", text);
        if (p.get("images") instanceof List<?> imgs && !imgs.isEmpty()) {
            b.put("images", imgs);
        }
        put(b, upserts);
    }

    private void token(Map<String, Object> p, long ts, long seq,
                       List<Map<String, Object>> upserts, Set<String> removed) {
        if (turnNo == 0) {
            turnNo = 1;
            turnId = seq > 0 ? "t" + seq : "t-live";
        }
        String mid = midOf(p);
        closeThinkingFor(mid, ts, upserts);
        String id = textByMsg.computeIfAbsent(mid, k -> "text-" + sanitize(k));
        String delta = str(p.getOrDefault("delta", p.get("text")));
        Map<String, Object> b = existingOrNew(id, "assistant_text", ts);
        b.putIfAbsent("message_id", mid);
        b.put("text", str(b.get("text")) + delta);
        b.put("state", "running");
        b.put("streaming", true);
        b.put("ts", ts);
        put(b, upserts);
    }

    private void thinking(Map<String, Object> p, long ts, long seq,
                          List<Map<String, Object>> upserts, Set<String> removed) {
        if (turnNo == 0) {
            turnNo = 1;
            turnId = seq > 0 ? "t" + seq : "t-live";
        }
        String mid = midOf(p);
        String id = thinkingByMsg.computeIfAbsent(mid, k -> "think-" + sanitize(k));
        String delta = str(p.get("delta") != null ? p.get("delta")
                : p.get("text") != null ? p.get("text") : p.get("content"));
        Map<String, Object> b = existingOrNew(id, "thinking", ts);
        b.putIfAbsent("message_id", mid);
        b.putIfAbsent("started_at", ts);
        b.put("text", str(b.get("text")) + delta);
        b.put("state", "running");
        b.put("ts", ts);
        b.remove("ended_at");
        b.remove("duration_ms");
        lastThinkingMsg = mid;
        put(b, upserts);
    }

    private void message(Map<String, Object> p, long ts, long seq,
                         List<Map<String, Object>> upserts, Set<String> removed) {
        String role = str(p.get("role"));
        if ("user".equals(role)) {
            backfillUserImages(p, upserts);
            return;
        }
        if (!"assistant".equals(role)) {
            return;
        }
        String mid = midOf(p);
        String content = str(p.get("content"));
        // 落盘消息带整段 thinking：统一以它为准（回放只存在这里）
        String thinkText = str(p.get("thinking"));
        if (!thinkText.isEmpty()) {
            String tid = thinkingByMsg.computeIfAbsent(mid, k -> "think-" + sanitize(k));
            Map<String, Object> tb = existingOrNew(tid, "thinking", ts);
            tb.putIfAbsent("message_id", mid);
            long ms = num(p.get("thinking_ms"));
            if (ms > 0) {
                tb.put("duration_ms", ms);
                tb.put("started_at", Math.max(0, ts - ms));
            }
            tb.put("ended_at", ts);
            tb.put("text", thinkText);
            tb.put("state", "done");
            tb.put("summary", summary(thinkText));
            tb.put("ts", tb.getOrDefault("started_at", ts));
            put(tb, upserts);
        }
        closeThinkingFor(mid, ts, upserts);
        boolean hasTools = p.get("tool_calls") instanceof List<?> tc && !tc.isEmpty();
        String textId = textByMsg.remove(mid);
        if (hasTools) {
            if (!content.isBlank()) {
                String id = textId != null ? textId : "text-" + sanitize(mid);
                Map<String, Object> b = existingOrNew(id, "assistant_text", ts);
                b.putIfAbsent("message_id", mid);
                b.put("text", content);
                b.put("state", "done");
                b.put("streaming", false);
                b.put("ts", ts);
                put(b, upserts);
            } else if (textId != null) {
                blocks.remove(textId);
                removed.add(textId);
            }
            return;
        }
        // 纯文本 assistant 消息是最终答复的候选：最终块由 result 统一产出，避免重复展示
        if (textId != null) {
            blocks.remove(textId);
            removed.add(textId);
        }
        if (!content.isBlank()) {
            pendingFinalText = content;
        }
    }

    private void backfillUserImages(Map<String, Object> p, List<Map<String, Object>> upserts) {
        if (!(p.get("images") instanceof List<?> imgs) || imgs.isEmpty()) {
            return;
        }
        String content = str(p.get("content"));
        String hit = null;
        for (Map.Entry<String, Map<String, Object>> e : blocks.entrySet()) {
            Map<String, Object> b = e.getValue();
            if ("user".equals(b.get("type")) && content.equals(str(b.get("text")))
                    && !(b.get("images") instanceof List<?> x && !x.isEmpty())) {
                hit = e.getKey();
            }
        }
        if (hit != null) {
            Map<String, Object> b = existingOrNew(hit, "user", 0);
            b.put("images", imgs);
            put(b, upserts);
        }
    }

    private void toolCall(Map<String, Object> p, long ts, long seq, List<Map<String, Object>> upserts) {
        if (turnNo == 0) {
            turnNo = 1;
            turnId = seq > 0 ? "t" + seq : "t-live";
        }
        String name = str(p.get("name"));
        if ("AskUserQuestion".equals(name)) {
            return;
        }
        closeRunningThinking(ts, upserts);
        String useId = str(p.get("tool_use_id"));
        String id = "tool-" + (useId.isEmpty() ? idPart(seq) : sanitize(useId));
        if (!useId.isEmpty()) {
            toolByUseId.put(useId, id);
        }
        Map<String, Object> args = p.get("args") instanceof Map<?, ?> m
                ? stringKeyMap(m) : new LinkedHashMap<>();
        Map<String, Object> b = existingOrNew(id, "tool", ts);
        b.put("tool_use_id", useId);
        b.put("name", name.isEmpty() ? "tool" : name);
        b.put("label", label(name));
        b.put("round", p.get("round") instanceof Number n ? n.intValue() : 0);
        b.put("args", args);
        b.put("arg_summary", argsSummary(name, args));
        String path = pathOf(args);
        if (!path.isEmpty()) {
            b.put("path", path);
        }
        b.put("state", "running");
        b.put("ts", ts);
        put(b, upserts);
    }

    private void toolResult(Map<String, Object> p, long ts, long seq, List<Map<String, Object>> upserts) {
        String useId = str(p.get("tool_use_id"));
        String id = useId.isEmpty() ? null : toolByUseId.get(useId);
        boolean created = false;
        if (id == null) {
            // 旧轨迹/截断轨迹可能缺 tool_call：仍产出一张可展开的工具行
            id = "tool-" + (useId.isEmpty() ? idPart(seq) : sanitize(useId));
            if (!useId.isEmpty()) {
                toolByUseId.put(useId, id);
            }
            created = true;
        }
        Map<String, Object> b = existingOrNew(id, "tool", ts);
        if (created) {
            b.put("tool_use_id", useId);
            b.put("name", "tool");
            b.put("label", "工具");
            b.put("round", p.get("round") instanceof Number n ? n.intValue() : 0);
            b.put("args", new LinkedHashMap<>());
            b.put("arg_summary", "");
            b.put("ts", ts);
        }
        boolean ok = !p.containsKey("ok") || truthy(p.get("ok"));
        b.put("state", ok ? "ok" : "failed");
        b.put("ok", ok);
        if (p.get("duration_ms") instanceof Number n) {
            b.put("duration_ms", n.longValue());
        }
        b.put("result_text", str(p.get("text")));
        b.put("truncated", truthy(p.get("truncated")));
        if (p.get("warnings") instanceof List<?> w && !w.isEmpty()) {
            b.put("warnings", w);
        }
        if (p.get("images") instanceof List<?> imgs && !imgs.isEmpty()) {
            b.put("images", imgs);
        }
        if (p.get("change") instanceof Map<?, ?> ch && !ch.isEmpty()) {
            Map<String, Object> change = new LinkedHashMap<>();
            String path = str(ch.get("path"));
            String kind = str(ch.get("kind"));
            change.put("path", path);
            change.put("kind", kind.isEmpty() ? "modified" : kind);
            if (ch.get("before") != null) {
                change.put("before", String.valueOf(ch.get("before")));
            }
            if (ch.get("after") != null) {
                change.put("after", String.valueOf(ch.get("after")));
            }
            b.put("change", change);
            if (!path.isEmpty()) {
                b.put("path", path);
                if (!useId.isEmpty()) {
                    toolChangeByUseId.put(useId, path);
                }
            }
            if (change.get("before") != null && change.get("after") != null) {
                int[] st = lineStat(String.valueOf(change.get("before")), String.valueOf(change.get("after")));
                b.put("add", st[0]);
                b.put("del", st[1]);
            }
        }
        put(b, upserts);
    }

    private void questionAsk(Map<String, Object> p, long ts, long seq, List<Map<String, Object>> upserts) {
        String rid = str(p.get("request_id"));
        if (rid.isEmpty()) {
            return;
        }
        String id = "question-" + sanitize(rid);
        Map<String, Object> b = existingOrNew(id, "question", ts);
        b.put("request_id", rid);
        b.put("questions", p.get("questions") instanceof List<?> l ? l : List.of());
        if (p.get("timeout_ms") != null) {
            b.put("timeout_ms", p.get("timeout_ms"));
        }
        if (p.get("expires_at") != null) {
            b.put("expires_at", p.get("expires_at"));
        }
        b.putIfAbsent("state", "pending");
        b.put("ts", ts);
        put(b, upserts);
    }

    private void questionResult(Map<String, Object> p, long ts, long seq, List<Map<String, Object>> upserts) {
        String rid = str(p.get("request_id"));
        if (rid.isEmpty()) {
            return;
        }
        String id = "question-" + sanitize(rid);
        Map<String, Object> b = existingOrNew(id, "question", ts);
        b.put("request_id", rid);
        if (!(b.get("questions") instanceof List<?>)) {
            b.put("questions", List.of());
        }
        Map<String, Object> res = new LinkedHashMap<>(p);
        b.put("result", res);
        b.put("state", "done");
        String status = str(p.get("status"));
        if (!status.isEmpty()) {
            b.put("result_status", status);
        }
        put(b, upserts);
    }

    private void permissionAsk(Map<String, Object> p, long ts, long seq, List<Map<String, Object>> upserts) {
        String rid = str(p.get("request_id"));
        if (rid.isEmpty()) {
            return;
        }
        String id = "approval-" + sanitize(rid);
        Map<String, Object> b = existingOrNew(id, "approval", ts);
        b.put("request_id", rid);
        b.put("tool", str(p.get("tool")));
        b.put("label", label(str(p.get("tool"))));
        b.put("reason", str(p.get("reason")));
        b.put("detail", str(p.get("detail")));
        if (p.get("args") != null) {
            b.put("args", p.get("args"));
        }
        if (p.get("timeout_ms") != null) {
            b.put("timeout_ms", p.get("timeout_ms"));
        }
        if (p.get("expires_at") != null) {
            b.put("expires_at", p.get("expires_at"));
        }
        b.putIfAbsent("state", "pending");
        b.put("ts", ts);
        put(b, upserts);
    }

    private void permissionResult(Map<String, Object> p, long ts, long seq, List<Map<String, Object>> upserts) {
        String rid = str(p.get("request_id"));
        if (rid.isEmpty()) {
            return;
        }
        String id = "approval-" + sanitize(rid);
        Map<String, Object> b = existingOrNew(id, "approval", ts);
        b.put("request_id", rid);
        b.putIfAbsent("tool", str(p.get("tool")));
        b.putIfAbsent("label", label(str(p.get("tool"))));
        String decision = str(p.get("decision"));
        b.put("decision", decision);
        b.put("state", "allow".equals(decision) ? "ok" : "denied");
        if (!str(p.get("by")).isEmpty()) {
            b.put("by", p.get("by"));
        }
        if (!str(p.get("scope")).isEmpty()) {
            b.put("scope", p.get("scope"));
        }
        if (!str(p.get("reason")).isEmpty()) {
            b.put("reason", p.get("reason"));
        }
        put(b, upserts);
    }

    private void error(Map<String, Object> p, long ts, long seq, List<Map<String, Object>> upserts) {
        String code = str(p.getOrDefault("code", "ERROR"));
        String msg = str(p.getOrDefault("message", p.get("error")));
        String sig = code + "\u0001" + UUID_RE.matcher(msg).replaceAll("<id>");
        if (lastErrorBlockId != null && sig.equals(lastErrorSig) && blocks.containsKey(lastErrorBlockId)) {
            Map<String, Object> b = existingOrNew(lastErrorBlockId, "error", ts);
            int count = b.get("count") instanceof Number n ? n.intValue() + 1 : 2;
            b.put("count", count);
            b.put("message", msg);
            b.put("ts", ts);
            put(b, upserts);
            return;
        }
        String id = "error-" + idPart(seq == 0 ? nextId() : seq);
        Map<String, Object> b = block(id, "error", ts);
        b.put("code", code);
        b.put("message", msg);
        b.put("recoverable", truthy(p.get("recoverable")));
        boolean loop = "E_LOOP_WARN".equals(code) || "E_LOOP_MAX_ROUNDS".equals(code);
        b.put("loop_warning", loop);
        b.put("count", 1);
        b.put("state", loop ? "warn" : "failed");
        lastErrorBlockId = id;
        lastErrorSig = sig;
        put(b, upserts);
    }

    private void result(Map<String, Object> p, long ts, long seq,
                        List<Map<String, Object>> upserts, Set<String> removed) {
        if (turnNo == 0) {
            turnNo = 1;
            turnId = seq > 0 ? "t" + seq : "t-live";
        }
        closeRunningThinking(ts, upserts);
        // 去掉所有仍在流式的临时文本块，最终答复只留 final 一块
        List<String> drop = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : blocks.entrySet()) {
            Map<String, Object> b = e.getValue();
            if ("assistant_text".equals(b.get("type")) && truthy(b.get("streaming"))) {
                drop.add(e.getKey());
            }
        }
        for (String id : drop) {
            blocks.remove(id);
            removed.add(id);
        }
        String status = str(p.get("status"));
        String stop = str(p.get("stop_reason"));
        String finalText = str(p.get("final_text"));
        if (finalText.isEmpty()) {
            finalText = pendingFinalText;
        }
        String id = "final-" + turnId;
        Map<String, Object> b = existingOrNew(id, "final", ts);
        b.put("status", status);
        b.put("stop_reason", stop);
        b.put("state", "blocked".equals(stop) ? "blocked" : status.toLowerCase());
        b.put("final_text", finalText);
        b.put("blocked", truthy(p.get("blocked")) || "blocked".equals(stop));
        if (!str(p.get("blocked_reason")).isEmpty()) {
            b.put("blocked_reason", str(p.get("blocked_reason")));
        }
        Map<String, Object> metrics = new LinkedHashMap<>();
        for (String k : List.of("rounds", "turn_rounds", "tool_calls", "tool_budget", "prompt_tokens",
                "completion_tokens", "cache_hit_tokens", "cache_miss_tokens", "turn_tokens",
                "cost_total", "turn_cost", "currency", "active_ms", "empty_retries")) {
            if (p.get(k) != null) {
                metrics.put(k, p.get(k));
            }
        }
        if (p.get("models_used") instanceof List<?> mu && !mu.isEmpty()) {
            metrics.put("models_used", mu);
        }
        if (!str(p.get("model_used")).isEmpty()) {
            metrics.put("model_used", p.get("model_used"));
        }
        if (!str(p.get("model_reason")).isEmpty()) {
            metrics.put("model_reason", p.get("model_reason"));
        }
        b.put("metrics", metrics);
        for (String k : List.of("verify", "citations", "ledger", "confirm", "team_summary",
                "rollback", "turn_kind", "intent", "stage")) {
            if (p.get(k) != null) {
                b.put(k, p.get(k));
            }
        }
        List<Map<String, Object>> changed = new ArrayList<>();
        if (p.get("changed_files") instanceof List<?> cf) {
            for (Object o : cf) {
                if (o instanceof Map<?, ?> m) {
                    changed.add(stringKeyMap(m));
                }
            }
        } else {
            changed = turnChangedFiles();
        }
        b.put("changed_files", changed);
        b.put("ts", ts);
        pendingFinalText = "";
        put(b, upserts);
        // 细节通知在本轮结束后统一归入「本轮详情」的 last notices（客户端按 turn 聚合），这里补一份汇总
        put(turnDetailBlock(ts), upserts);
        lastErrorBlockId = null;
        lastErrorSig = null;
    }

    private void compacting(Map<String, Object> p, long ts, List<Map<String, Object>> upserts) {
        String id = "notice-context-" + turnId;
        Map<String, Object> b = existingOrNew(id, "notice", ts);
        b.put("category", "context");
        b.put("scope", "detail");
        b.put("level", "info");
        b.put("state", "running");
        b.put("title", "上下文压缩中");
        b.put("message", "压缩前 " + str(p.get("before_tokens")) + " tokens");
        b.put("ts", ts);
        put(b, upserts);
    }

    private void compressed(Map<String, Object> p, long ts, List<Map<String, Object>> upserts) {
        String id = "notice-context-" + turnId;
        Map<String, Object> b = existingOrNew(id, "notice", ts);
        b.put("category", "context");
        b.put("scope", "detail");
        b.put("state", "ok");
        long before = num(p.get("before_tokens"));
        long after = num(p.get("after_tokens"));
        long saved = Math.max(0, before - after);
        int count = b.get("count") instanceof Number n ? n.intValue() + 1 : 1;
        long totalSaved = (b.get("saved_tokens") instanceof Number n ? n.longValue() : 0) + saved;
        b.put("count", count);
        b.put("saved_tokens", totalSaved);
        b.put("before_tokens", before);
        b.put("after_tokens", after);
        String kind = str(p.get("kind"));
        if (!kind.isEmpty()) {
            Set<String> kinds = new LinkedHashSet<>(strList(b.get("kinds")));
            kinds.add(kind);
            b.put("kinds", new ArrayList<>(kinds));
        }
        if (!str(p.get("summary")).isEmpty()) {
            b.put("message", str(p.get("summary")));
        }
        List<String> warnings = strList(p.get("warnings"));
        if (!warnings.isEmpty()) {
            b.put("warnings", warnings);
            b.put("level", "warn");
        } else {
            b.put("level", kind.isEmpty() || after > before ? "warn" : "info");
        }
        b.put("title", "上下文压缩" + (count > 1 ? " ×" + count : ""));
        b.put("ts", ts);
        put(b, upserts);
    }

    private void notice(String event, Map<String, Object> p, long ts, long seq,
                        List<Map<String, Object>> upserts) {
        if (event.startsWith("subagent_")) {
            subagentNotice(event, p, ts, seq, upserts);
            return;
        }
        switch (event) {
            case "verify_run" -> {
                boolean ok = !p.containsKey("ok") || truthy(p.get("ok"));
                Map<String, Object> b = noticeBlock("verify", event, p, ts, seq, ok ? "ok" : "warn");
                b.put("title", "宿主自动验收" + (ok ? "通过" : "失败"));
                String cmd = str(p.get("command"));
                long dur = num(p.get("duration_ms"));
                b.put("message", cmd + (dur > 0 ? " · " + Math.round(dur / 1000.0) + "s" : ""));
                put(b, upserts);
            }
            case "verify_nudge" -> {
                Map<String, Object> b = noticeBlock("verify", event, p, ts, seq, "info");
                b.put("title", "改动后待验证");
                b.put("message", "已给出验证建议" + (num(p.get("round")) > 0 ? "（第 " + num(p.get("round")) + " 轮）" : ""));
                put(b, upserts);
            }
            case "spec_card" -> {
                Map<String, Object> b = noticeBlock("spec", event, p, ts, seq, "info");
                b.put("title", "编辑规格已确认");
                b.put("message", "范围：" + str(p.getOrDefault("scope", "默认"))
                        + " · 验收：" + str(p.getOrDefault("verify", "默认")));
                put(b, upserts);
            }
            case "failure_hint" -> {
                Map<String, Object> b = noticeBlock("warning", event, p, ts, seq, "warn");
                b.put("title", "同一错误连续出现");
                String roundSuffix = num(p.get("round")) > 0 ? " · 第 " + num(p.get("round")) + " 轮" : "";
                b.put("message", str(p.get("tool")) + roundSuffix);
                b.put("important", true);
                put(b, upserts);
            }
            case "cost_notice" -> {
                Map<String, Object> b = noticeBlock("cost", event, p, ts, seq, "warn");
                b.put("title", "成本提醒");
                b.put("message", str(p.getOrDefault("message", p.get("note"))));
                b.put("important", true);
                put(b, upserts);
            }
            case "cost_estimate" -> {
                Map<String, Object> b = noticeBlock("cost", event, p, ts, seq,
                        str(p.get("warning")).isEmpty() ? "info" : "warn");
                String sym = "USD".equals(str(p.get("currency"))) ? "$" : "¥";
                b.put("title", "本轮预估 · " + sym + String.format("%.4f", dbl(p.get("amount"))));
                List<String> bits = new ArrayList<>();
                if (p.containsKey("priced") && !truthy(p.get("priced"))) {
                    bits.add("模型未定价，金额仅供参考");
                }
                if (dbl(p.get("hit_rate")) > 0) {
                    bits.add("缓存命中 " + String.format("%.1f", dbl(p.get("hit_rate")) * 100) + "%");
                }
                if (num(p.get("occupancy_tokens")) > 0) {
                    bits.add("占用 " + num(p.get("occupancy_tokens")) + " tokens");
                }
                if (!str(p.get("warning")).isEmpty()) {
                    bits.add(str(p.get("warning")));
                }
                b.put("message", String.join(" · ", bits));
                put(b, upserts);
            }
            case "model_switch" -> {
                String failed = str(p.get("failed"));
                String from = failed.isEmpty() ? str(p.get("from")) : failed;
                String to = str(p.getOrDefault("to", p.get("next"))).isEmpty()
                        ? "" : str(p.getOrDefault("to", p.get("next")));
                String why = str(p.getOrDefault("note", p.get("reason")));
                Map<String, Object> b = noticeBlock("model", event, p, ts, seq, failed.isEmpty() ? "info" : "warn");
                b.put("title", "模型切换");
                b.put("message", (failed.isEmpty() ? (from.isEmpty() || "null".equals(from) ? "本轮起用 "
                        : from + " → ") : failed + " 调用失败 → ") + to + (why.isEmpty() ? "" : "：" + why));
                b.put("from", from);
                b.put("to", to);
                b.put("reason", why);
                put(b, upserts);
            }
            case "second_opinion" -> {
                Map<String, Object> b = noticeBlock("model", event, p, ts, seq, "info");
                b.put("title", "第二意见选模");
                b.put("message", "第二意见（" + str(p.get("trigger")) + "）→ "
                        + str(p.getOrDefault("to", p.get("next"))) + "：" + str(p.get("reason")));
                put(b, upserts);
            }
            case "self_review" -> {
                Map<String, Object> b = noticeBlock("review", event, p, ts, seq, "info");
                b.put("title", "自查");
                b.put("message", clip(str(p.getOrDefault("summary", p.get("message"))), 400));
                put(b, upserts);
            }
            case "command_result" -> {
                boolean ok = !p.containsKey("ok") || truthy(p.get("ok"));
                Map<String, Object> b = noticeBlock("command", event, p, ts, seq, ok ? "ok" : "warn");
                b.put("title", "命令 /" + str(p.get("command")) + (ok ? "" : " 失败"));
                b.put("message", clip(str(p.getOrDefault("text", p.get("output"))), 400));
                put(b, upserts);
            }
            case "workspace_lock" -> {
                if ("acquired".equals(str(p.get("state")))) {
                    return;
                }
                Map<String, Object> b = noticeBlock("system", event, p, ts, seq, "warn");
                b.put("title", "排队等待工作区写锁");
                b.put("message", str(p.getOrDefault("holder_title", p.get("holder_session"))));
                put(b, upserts);
            }
            case "pollution" -> {
                Map<String, Object> b = noticeBlock("warning", event, p, ts, seq, "warn");
                b.put("title", "只读轮检测到工作区变化");
                b.put("message", str(p.getOrDefault("message", p.get("detail"))));
                b.put("important", true);
                put(b, upserts);
            }
            case "citation_warning" -> {
                Map<String, Object> b = noticeBlock("warning", event, p, ts, seq, "warn");
                b.put("title", "引用未核实");
                b.put("message", str(p.get("missing")));
                put(b, upserts);
            }
            case "plan_approved" -> {
                Map<String, Object> b = noticeBlock("system", event, p, ts, seq, "ok");
                b.put("title", "计划已通过");
                b.put("message", clip(str(p.get("plan")), 400));
                put(b, upserts);
            }
            case "checkpoint_reverted" -> {
                Map<String, Object> b = noticeBlock("system", event, p, ts, seq, "warn");
                b.put("title", "已回退检查点");
                b.put("message", "从第 " + str(p.get("from_round")) + " 轮起，恢复 "
                        + (p.get("files") instanceof List<?> l ? l.size() : 0) + " 个文件");
                put(b, upserts);
            }
            case "worktree" -> {
                Map<String, Object> b = noticeBlock("system", event, p, ts, seq, "info");
                b.put("title", "worktree");
                b.put("message", (str(p.get("path")) + " " + str(p.get("branch"))).trim());
                put(b, upserts);
            }
            case "rollback_suggestion" -> {
                Map<String, Object> b = noticeBlock("system", event, p, ts, seq, "warn");
                b.put("title", "回滚建议");
                b.put("message", clip(str(p.getOrDefault("summary", p.get("message"))), 400));
                put(b, upserts);
            }
            case "lesson_saved" -> {
                Map<String, Object> b = noticeBlock("memory", event, p, ts, seq, "ok");
                b.put("title", "已沉淀经验");
                b.put("message", str(p.get("title")));
                put(b, upserts);
            }
            case "preference_saved" -> {
                Map<String, Object> b = noticeBlock("memory", event, p, ts, seq, "ok");
                b.put("title", "已沉淀用户偏好");
                String line = str(p.get("line"));
                b.put("message", line.isEmpty() ? str(p.get("title")) : line);
                put(b, upserts);
            }
            default -> {
                // budget/todos/tasks/phase/stage 等属于旁路状态，不建块
                if (Set.of("budget", "todos", "tasks", "phase", "stage", "escalate",
                        "second_opinion_request", "plan_review", "ambiguity_clarified",
                        "model_usage", "prompt_trim").contains(event)) {
                    return;
                }
                Map<String, Object> b = noticeBlock("other", event, p, ts, seq, "info");
                b.put("title", event);
                put(b, upserts);
            }
        }
    }

    private void subagentNotice(String event, Map<String, Object> p, long ts, long seq,
                                List<Map<String, Object>> upserts) {
        String tid = str(p.get("task_id"));
        if (tid.isEmpty()) {
            return;
        }
        String id = subagentByTask.computeIfAbsent(tid, k -> "subagent-" + sanitize(k));
        Map<String, Object> b = existingOrNew(id, "notice", ts);
        b.put("category", "subagent");
        b.put("scope", "detail");
        b.put("task_id", tid);
        String desc = str(p.getOrDefault("description", p.get("title")));
        if (!desc.isEmpty()) {
            b.put("title", "子代理 · " + desc);
        } else {
            b.putIfAbsent("title", "子代理 · " + tid);
        }
        String status = str(p.get("status"));
        if (!status.isEmpty()) {
            b.put("state", status);
            b.put("level", List.of("failed", "timeout").contains(status) ? "warn"
                    : "completed".equals(status) ? "ok" : "info");
        } else {
            b.putIfAbsent("level", "info");
            b.putIfAbsent("state", "running");
        }
        String msg = str(p.getOrDefault("message", p.get("summary")))
                .isEmpty() ? str(p.get("description")) : str(p.getOrDefault("message", p.get("summary")));
        if (!msg.isEmpty()) {
            b.put("message", clip(msg, 400));
        }
        b.put("ts", ts);
        put(b, upserts);
    }

    private void unknown(String event, Map<String, Object> p, long ts, long seq,
                         List<Map<String, Object>> upserts) {
        if (Set.of("session_start", "hello", "replay_notice", "queue_changed", "phase",
                "workspace_lock", "plan_approved", "worktree").contains(event)) {
            return;
        }
        Map<String, Object> b = noticeBlock("other", event, p, ts, seq, "info");
        b.put("title", event);
        b.put("scope", "detail");
        put(b, upserts);
    }

    // ── 辅助 ───────────────────────────────────────────────

    private Map<String, Object> noticeBlock(String category, String event, Map<String, Object> p,
                                            long ts, long seq, String level) {
        String id = "notice-" + sanitize(event) + "-" + idPart(seq == 0 ? nextId() : seq);
        Map<String, Object> b = block(id, "notice", ts);
        b.put("category", category);
        b.put("scope", "detail");
        b.put("level", level);
        b.put("message", "");
        return b;
    }

    private void closeThinkingFor(String mid, long ts, List<Map<String, Object>> upserts) {
        if (mid == null || mid.isEmpty()) {
            return;
        }
        String id = thinkingByMsg.get(mid);
        if (id == null) {
            return;
        }
        Map<String, Object> b = blocks.get(id);
        if (b == null || !"running".equals(b.get("state"))) {
            return;
        }
        markThinkingDone(b, ts);
        put(b, upserts);
    }

    private void closeRunningThinking(long ts, List<Map<String, Object>> upserts) {
        for (String id : thinkingByMsg.values()) {
            Map<String, Object> b = blocks.get(id);
            if (b != null && "running".equals(b.get("state"))) {
                markThinkingDone(b, ts);
                put(b, upserts);
            }
        }
    }

    private void markThinkingDone(Map<String, Object> b, long ts) {
        if (!"running".equals(b.get("state"))) {
            return;
        }
        long start = b.get("started_at") instanceof Number n ? n.longValue() : ts;
        b.put("state", "done");
        b.put("ended_at", ts);
        b.put("duration_ms", Math.max(0, ts - start));
        String text = str(b.get("text"));
        if (!text.isBlank()) {
            b.put("summary", summary(text));
        }
    }

    private Map<String, Object> turnDetailBlock(long ts) {
        // 收集本轮 detail 通知数量（不重复存块内容，客户端本地按 turn 聚合 block）
        String id = "turn-detail-" + turnId;
        Map<String, Object> b = existingOrNew(id, "meta", ts);
        b.put("scope", "detail-only");
        int n = 0;
        for (Map<String, Object> x : blocks.values()) {
            if ("notice".equals(x.get("type")) && turnId.equals(x.get("turn_id"))
                    && "detail".equals(x.get("scope"))) {
                n++;
            }
        }
        b.put("detail_count", n);
        b.put("ts", ts);
        return b;
    }

    private List<Map<String, Object>> turnChangedFiles() {
        LinkedHashMap<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> b : blocks.values()) {
            if (!turnId.equals(b.get("turn_id")) || !"tool".equals(b.get("type"))) {
                continue;
            }
            if (b.get("change") instanceof Map<?, ?> ch) {
                String path = str(ch.get("path"));
                if (path.isEmpty()) {
                    continue;
                }
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("path", path);
                f.put("kind", str(ch.get("kind")).isEmpty() ? "modified" : str(ch.get("kind")));
                out.put(path, f);
            } else if (!str(b.get("path")).isEmpty() && "ok".equals(b.get("state"))
                    && ("WriteFile".equals(b.get("name")) || "EditFile".equals(b.get("name")))) {
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("path", str(b.get("path")));
                f.put("kind", "modified");
                out.putIfAbsent(str(b.get("path")), f);
            }
        }
        return new ArrayList<>(out.values());
    }

    private Map<String, Object> block(String id, String type, long ts) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", id);
        b.put("type", type);
        b.put("turn", turnNo);
        b.put("turn_id", turnId);
        b.put("ts", ts);
        return b;
    }

    private Map<String, Object> existingOrNew(String id, String type, long ts) {
        Map<String, Object> old = blocks.get(id);
        if (old != null) {
            return old;
        }
        Map<String, Object> b = block(id, type, ts);
        blocks.put(id, b);
        return b;
    }

    private void put(Map<String, Object> b, List<Map<String, Object>> upserts) {
        String id = str(b.get("id"));
        if (id.isEmpty()) {
            return;
        }
        blocks.put(id, b);
        upserts.removeIf(x -> id.equals(x.get("id")));
        upserts.add(deepCopy(b));
    }

    private List<Map<String, Object>> dedupeUpserts(List<Map<String, Object>> upserts, Set<String> removed) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = upserts.size() - 1; i >= 0; i--) {
            Map<String, Object> b = upserts.get(i);
            String id = str(b.get("id"));
            if (seen.add(id)) {
                out.add(0, b);
            }
        }
        removed.removeIf(id -> seen.contains(id) && blocks.containsKey(id));
        return out;
    }

    private static Map<String, Object> deepCopy(Map<String, Object> m) {
        Object o = Json.read(Json.write(m));
        return o instanceof Map<?, ?> raw ? stringKeyMap(raw) : new LinkedHashMap<>(m);
    }

    private static Map<String, Object> stringKeyMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    private static String midOf(Map<String, Object> p) {
        String mid = str(p.get("message_id"));
        return mid.isEmpty() ? "m" : mid;
    }

    private static String str(Object o) {
        if (o == null) {
            return "";
        }
        if (o instanceof String s) {
            return s;
        }
        if (o instanceof List<?> l) {
            List<String> parts = new ArrayList<>();
            for (Object x : l) {
                parts.add(str(x));
            }
            return String.join("、", parts);
        }
        return String.valueOf(o);
    }

    private static List<String> strList(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) {
            for (Object x : l) {
                String s = str(x);
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    private static long num(Object o) {
        if (o instanceof Number n) {
            return n.longValue();
        }
        if (o instanceof String s) {
            try {
                return (long) Double.parseDouble(s);
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private static double dbl(Object o) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        if (o instanceof String s) {
            try {
                return Double.parseDouble(s);
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private static boolean truthy(Object o) {
        if (o instanceof Boolean b) {
            return b;
        }
        if (o instanceof Number n) {
            return n.intValue() != 0;
        }
        return o != null && !"false".equalsIgnoreCase(String.valueOf(o)) && !"0".equals(String.valueOf(o));
    }

    private static String sanitize(String s) {
        if (s == null || s.isEmpty()) {
            return "x";
        }
        String out = s.replaceAll("[^A-Za-z0-9_.-]", "_");
        return out.length() > 96 ? out.substring(0, 96) : out;
    }

    private static String idPart(long n) {
        return n > 0 ? String.valueOf(n) : "n" + System.nanoTime();
    }

    private int nextId() {
        return ++counter;
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String summary(String text) {
        String flat = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        return flat.length() > 120 ? flat.substring(0, 120) + "…" : flat;
    }

    private static long parseTs(Object o) {
        if (o instanceof Number n) {
            long v = n.longValue();
            return v < 10_000_000_000L ? v * 1000 : v;
        }
        if (o instanceof String s && !s.isBlank()) {
            try {
                return Instant.parse(s).toEpochMilli();
            } catch (Exception ignored) {
                try {
                    return Long.parseLong(s.trim());
                } catch (NumberFormatException ignored2) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private static String pathOf(Map<String, Object> args) {
        for (String k : List.of("path", "file_path", "target_file", "filePath", "filename", "notebook_path")) {
            String v = str(args.get(k));
            if (!v.isEmpty()) {
                return v;
            }
        }
        return "";
    }

    static String argsSummary(String name, Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return "";
        }
        for (String k : List.of("command", "path", "file_path", "pattern", "query", "url", "description",
                "question", "prompt", "message", "task")) {
            String v = str(args.get(k));
            if (!v.isEmpty()) {
                return clip(v.split("\n")[0], 140);
            }
        }
        String json = Json.write(args);
        return clip(json, 140);
    }

    /** 与 Web diff.js / 原生 DiffViewer 同口径的公共前后缀行统计，O(n) 避免大文件 LCS 卡顿。 */
    private static int[] lineStat(String a, String b) {
        String[] xs = a.isEmpty() ? new String[0] : a.replace("\r\n", "\n").split("\n", -1);
        String[] ys = b.isEmpty() ? new String[0] : b.replace("\r\n", "\n").split("\n", -1);
        if (xs.length > 0 && xs[xs.length - 1].isEmpty()) {
            xs = Arrays.copyOf(xs, xs.length - 1);
        }
        if (ys.length > 0 && ys[ys.length - 1].isEmpty()) {
            ys = Arrays.copyOf(ys, ys.length - 1);
        }
        int m = Math.min(xs.length, ys.length);
        int p = 0;
        while (p < m && xs[p].equals(ys[p])) {
            p++;
        }
        int s = 0;
        while (s < m - p && xs[xs.length - 1 - s].equals(ys[ys.length - 1 - s])) {
            s++;
        }
        return new int[]{ys.length - p - s, xs.length - p - s};
    }

    /** 合并文件快照与实时投影：文件块保序，实时块覆盖同 id 并追加新块。 */
    public static List<Map<String, Object>> mergeBlocks(List<Map<String, Object>> base,
                                                        List<Map<String, Object>> live) {
        LinkedHashMap<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (base != null) {
            for (Map<String, Object> b : base) {
                out.put(str(b.get("id")), b);
            }
        }
        if (live != null) {
            for (Map<String, Object> b : live) {
                out.put(str(b.get("id")), b);
            }
        }
        return new ArrayList<>(out.values());
    }
}
