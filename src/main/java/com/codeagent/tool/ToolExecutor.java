package com.codeagent.tool;

import com.codeagent.agent.AgentEventListener;
import com.codeagent.agent.AgentSession;
import com.codeagent.checkpoint.CheckpointService;
import com.codeagent.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.codeagent.hook.HookBus;
import com.codeagent.hook.HookEvent;
import com.codeagent.llm.ToolCall;
import com.codeagent.permission.ApprovalHost;
import com.codeagent.permission.PermissionChain;
import com.codeagent.permission.PermissionDecision;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 唯一执行入口（红线 1）。权限与 Hook 都在这里，不存在第二条路径。
 */
@Component
public class ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolExecutor.class);

    private final ToolRegistry registry;
    private final PermissionChain chain;
    private final ApprovalHost approvalHost;
    private final HookBus hooks;
    private final CheckpointService checkpoints;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private volatile com.codeagent.observability.MetricsRegistry metrics;

    /** 可选：进程内指标注册表；单测直接 new 时可为 null。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMetrics(com.codeagent.observability.MetricsRegistry metrics) {
        this.metrics = metrics;
    }

    /** 只有内容型写工具做写前快照；Bash 等副作用路径不在回退范围内。 */
    private static final Set<String> SNAPSHOT_TOOLS = Set.of("WriteFile", "EditFile");
    /** 检索类输出走首尾摘要：命中行自带 file:line，摘要后仍可引用，尾部提示不被截掉。 */
    private static final Set<String> DIGEST_SEARCH_TOOLS = Set.of("Grep", "Glob", "SymbolSearch", "SemanticSearch");
    /** 验收/台账输出可能很长：超阈值压缩为「首尾 + 关键行 + 计数摘要」，保留失败与未完成信息。 */
    private static final Set<String> DIGEST_OUTPUT_TOOLS = Set.of("VerifyItem", "TaskUpdate");

    public ToolExecutor(ToolRegistry registry, PermissionChain chain, ApprovalHost approvalHost, HookBus hooks,
                        CheckpointService checkpoints) {
        this.registry = registry;
        this.chain = chain;
        this.approvalHost = approvalHost;
        this.hooks = hooks;
        this.checkpoints = checkpoints;
    }

    public ToolResult execute(AgentSession session, ToolContext ctx, ToolCall call, int round,
                              AgentEventListener listener) {
        String key = call.id == null || call.id.isBlank() ? null : call.id;
        if (key != null) {
            AgentSession.ReplayedTool prior = session.replayedTools.get(key);
            if (prior != null) {
                return replay(session, listener, call, round, prior);
            }
            if (!session.inFlightToolCalls.add(key)) {
                return fail(session, listener, call, round, System.nanoTime(), ErrorCode.E_TOOL_EXEC,
                        "重复的并发工具调用（tool_call_id=" + key + "）正在执行，已跳过本次重复执行。");
            }
        }
        try {
            ToolResult r = executeOnce(session, ctx, call, round, listener);
            if (key != null && r != null) {
                session.replayedTools.put(key, new AgentSession.ReplayedTool(
                        r.ok, r.text, r.truncated, r.change, r.changes, r.images));
            }
            return r;
        } finally {
            if (key != null) {
                session.inFlightToolCalls.remove(key);
            }
        }
    }

    /** 幂等重放：同 tool_call_id 已执行过则直接返回首次结果并标注，不重复产生副作用。 */
    private ToolResult replay(AgentSession session, AgentEventListener listener, ToolCall call, int round,
                              AgentSession.ReplayedTool prior) {
        String text = "[幂等重放] tool_call_id=" + call.id + " 已执行过，未重复执行；以下为首次结果。\n"
                + (prior.text() == null ? "" : prior.text());
        ToolResult r = new ToolResult(prior.ok(), text);
        r.truncated = prior.truncated();
        r.change = prior.change();
        r.changes = prior.changes();
        r.images = prior.images();
        Map<String, Object> tr = new LinkedHashMap<>();
        tr.put("round", round);
        tr.put("tool_use_id", call.id);
        tr.put("ok", r.ok);
        tr.put("text", r.text);
        tr.put("duration_ms", 0L);
        tr.put("truncated", r.truncated);
        tr.put("warnings", List.of());
        tr.put("replayed", true);
        emit(listener, "tool_result", tr);
        return r;
    }

    private ToolResult executeOnce(AgentSession session, ToolContext ctx, ToolCall call, int round,
                                   AgentEventListener listener) {
        long start = System.nanoTime();
        Tool tool = registry.find(ctx, call.name);
        if (tool == null) {
            String available = registry.visible(ctx).stream().map(Tool::name).reduce((a, b) -> a + ", " + b).orElse("");
            return fail(session, listener, call, round, start, ErrorCode.E_TOOL_UNKNOWN,
                    "未知工具：" + call.name + "。当前可用工具：" + available);
        }
        String argError = validateArgs(tool, call.arguments);
        if (argError != null) {
            return fail(session, listener, call, round, start, ErrorCode.E_TOOL_ARGS, argError);
        }

        Map<String, Object> prePayload = payload(call, round);
        HookBus.Result pre = hooks.fire(HookEvent.PRE_TOOL_USE, session, prePayload);
        List<String> warnings = new ArrayList<>(pre.warnings());
        if (pre.blocked()) {
            return fail(session, listener, call, round, start, ErrorCode.E_HOOK_BLOCKED,
                    "Hook 阻断（" + pre.source() + "）：" + pre.reason());
        }

        PermissionDecision decision = chain.evaluate(tool, call.arguments, ctx);
        if (decision.verdict == PermissionDecision.Verdict.DENY) {
            ErrorCode denyCode = decision.code == null ? ErrorCode.E_PERM_DENIED : decision.code;
            return fail(session, listener, call, round, start, denyCode,
                    "权限链第 " + decision.layer + " 层拒绝：" + decision.reason);
        }
        if (decision.verdict == PermissionDecision.Verdict.ASK) {
            ApprovalHost.Outcome outcome = approvalHost.request(session, tool.name(), call.arguments,
                    decision.reason, "第 " + decision.layer + " 层判定需审批");
            Map<String, Object> pr = new LinkedHashMap<>();
            pr.put("request_id", session.extra.get("last_approval_id"));
            pr.put("tool", tool.name());
            pr.put("decision", outcome.decision());
            pr.put("by", outcome.by());
            pr.put("scope", outcome.scope());
            pr.put("layer", decision.layer);
            pr.put("reason", outcome.reason() == null ? decision.reason : outcome.reason());
            log.info("permission session={} tool={} decision={} by={} layer={} reason={}",
                    session.id, tool.name(), outcome.decision(), outcome.by(), decision.layer,
                    outcome.reason() == null ? decision.reason : outcome.reason());
            emit(listener, "permission_result", pr);
            if (!outcome.allowed()) {
                ErrorCode code = "timeout".equals(outcome.by()) ? ErrorCode.E_PERM_ASK_TIMEOUT
                        : "headless".equals(outcome.by()) ? ErrorCode.E_PERM_NO_HOST : ErrorCode.E_PERM_DENIED;
                String why = outcome.reason() == null ? decision.reason : outcome.reason();
                return fail(session, listener, call, round, start, code, "审批未通过（" + outcome.by() + "）：" + why);
            }
        }

        ToolResult result;
        Integer checkpoint = SNAPSHOT_TOOLS.contains(tool.name())
                ? checkpoints.capture(ctx, call.arguments, session.rounds.get()) : null;
        try {
            long timeout = tool.timeoutMs() > 0 ? tool.timeoutMs() : 120_000L;
            Callable<ToolResult> task = () -> tool.execute(ctx, call.arguments);
            Future<ToolResult> future = pool.submit(task);
            try {
                result = future.get(timeout, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                markUnknown(session, call);
                return fail(session, listener, call, round, start, ErrorCode.E_TOOL_TIMEOUT,
                        "工具执行超时（" + timeout + "ms）：" + tool.name()
                                + "。副作用状态未知（结果未知），重试前先核实现状；长任务请改后台执行。");
            }
        } catch (Exception e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            markUnknown(session, call);
            return fail(session, listener, call, round, start, ErrorCode.E_TOOL_EXEC,
                    "工具执行异常：" + cause.getMessage()
                            + "。副作用状态未知（结果未知），请先核实现状再决定是否重试，或换方案。");
        }
        if (result == null) {
            result = ToolResult.fail("工具未返回结果：" + tool.name());
        }

        if ("Bash".equals(tool.name()) && result.ok && result.text != null) {
            boolean failed = result.text.contains("exit_code=") && !result.text.contains("exit_code=0");
            if (!failed) {
                result.text = ResultDigest.bash(result.text);
            }
        }
        if (DIGEST_SEARCH_TOOLS.contains(tool.name()) && result.ok && result.text != null) {
            result.text = ResultDigest.search(result.text);
        }
        if (DIGEST_OUTPUT_TOOLS.contains(tool.name()) && result.text != null) {
            // 成功/失败都压缩：VerifyItem 失败输出同样可能很长，摘要保留首尾与失败关键行
            result.text = ResultDigest.digestToolOutput(tool.name(), result.text);
        }
        Integer seen = session.signatureCounts.merge(call.signature(), 1, Integer::sum);
        if (seen != null && seen > 1) {
            result.text = result.text + "\n[提醒：同工具同参数已第 " + seen + " 次调用，若结果未变请换方案，不要原地打转]";
        }
        if (result.text != null && result.text.length() > tool.resultLimit()) {
            int limit = tool.resultLimit();
            result.text = result.text.substring(0, limit)
                    + "\n[结果超上限已截断，原长度 " + result.text.length() + " 字符；请用分页参数或收窄查询获取余量]";
            result.truncated = true;
        }

        long duration = (System.nanoTime() - start) / 1_000_000L;
        recordMetrics(tool.name(), result.ok, duration);
        log.info("tool session={} name={} round={} ok={} duration_ms={} text_len={} truncated={}",
                session.id, tool.name(), round, result.ok, duration,
                result.text == null ? 0 : result.text.length(), result.truncated);
        Map<String, Object> postPayload = payload(call, round);
        postPayload.put("ok", result.ok);
        postPayload.put("result", result.text);
        postPayload.put("duration_ms", duration);
        HookBus.Result post = hooks.fire(HookEvent.POST_TOOL_USE, session, postPayload);
        warnings.addAll(post.warnings());
        for (String extra : post.additionalContext()) {
            result.text = result.text + "\n[Hook 附加上下文] " + extra;
        }
        for (String w : warnings) {
            result.text = result.text + "\n[Hook 告警] " + w;
        }

        Map<String, Object> tr = new LinkedHashMap<>();
        tr.put("round", round);
        tr.put("tool_use_id", call.id);
        tr.put("ok", result.ok);
        tr.put("text", result.text);
        tr.put("duration_ms", duration);
        tr.put("truncated", result.truncated);
        tr.put("warnings", warnings);
        if (result.change != null) {
            if (checkpoint != null) {
                result.change.put("checkpoint", checkpoint);
            }
            tr.put("change", result.change);
        }
        if (result.changes != null && !result.changes.isEmpty()) {
            tr.put("changes", result.changes);
        }
        if (result.images != null && !result.images.isEmpty()) {
            tr.put("images", result.images);
        }
        emit(listener, "tool_result", tr);
        if ("TodoList".equals(tool.name()) && result.ok) {
            Map<String, Object> todos = new LinkedHashMap<>();
            todos.put("todos", com.codeagent.tool.builtin.TodoListTool.load(
                    com.codeagent.tool.builtin.TodoListTool.todoFile(ctx)));
            emit(listener, "todos", todos);
        }
        if ("TaskUpdate".equals(tool.name()) && result.ok) {
            com.codeagent.tool.builtin.TaskLedger.Ledger ledger =
                    com.codeagent.tool.builtin.TaskLedger.load(ctx.session.workspace, ctx.sessionId());
            Map<String, Object> tasks = new LinkedHashMap<>();
            tasks.put("tasks", ledger.tasks());
            tasks.put("rev", ledger.rev());
            tasks.put("round", round);
            tasks.put("turn_start_round", ctx.session.turnStartRound);
            emit(listener, "tasks", tasks);
        }
        return result;
    }

    private static void markUnknown(AgentSession session, ToolCall call) {
        if (call.id != null && !call.id.isBlank()) {
            session.unknownToolCalls.add(call.id);
        }
    }

    @SuppressWarnings("unchecked")
    private String validateArgs(Tool tool, Map<String, Object> args) {
        Map<String, Object> spec = tool.spec();
        Object params = spec.get("parameters");
        if (!(params instanceof Map<?, ?> pm)) {
            return null;
        }
        Object required = ((Map<String, Object>) pm).get("required");
        Object properties = ((Map<String, Object>) pm).get("properties");
        List<String> missing = new ArrayList<>();
        if (required instanceof List<?> req) {
            for (Object r : req) {
                Object v = args.get(String.valueOf(r));
                if (v == null || (v instanceof String s && s.isEmpty())) {
                    missing.add(String.valueOf(r));
                }
            }
        }
        if (!missing.isEmpty()) {
            return "缺少必填参数 " + missing + "。schema：" + com.codeagent.util.Json.write(spec.get("parameters"));
        }
        if (properties instanceof Map<?, ?> props) {
            for (Map.Entry<String, Object> e : args.entrySet()) {
                Object def = ((Map<String, Object>) props).get(e.getKey());
                if (!(def instanceof Map<?, ?> d)) {
                    continue;
                }
                String type = String.valueOf(d.get("type"));
                Object v = e.getValue();
                if (v == null) {
                    continue;
                }
                boolean ok = switch (type) {
                    case "string" -> v instanceof String;
                    case "integer" -> v instanceof Number || v instanceof String;
                    case "boolean" -> v instanceof Boolean || v instanceof String;
                    case "array" -> v instanceof List;
                    case "object" -> v instanceof Map;
                    default -> true;
                };
                if (!ok) {
                    return "参数 " + e.getKey() + " 类型应为 " + type + "，实际 " + v.getClass().getSimpleName()
                            + "。schema：" + com.codeagent.util.Json.write(d);
                }
            }
        }
        return null;
    }

    private ToolResult fail(AgentSession session, AgentEventListener listener, ToolCall call, int round,
                            long start, ErrorCode code, String message) {
        long durationMs = (System.nanoTime() - start) / 1_000_000L;
        recordMetrics(call.name, false, durationMs);
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code.name());
        err.put("message", message);
        err.put("recoverable", code.recoverable());
        log.warn("tool fail session={} name={} round={} code={} duration_ms={} msg={}",
                session.id, call.name, round, code.name(), durationMs,
                brief(message));
        emit(listener, "error", err);
        ToolResult r = ToolResult.fail(message);
        Map<String, Object> tr = new LinkedHashMap<>();
        tr.put("round", round);
        tr.put("tool_use_id", call.id);
        tr.put("ok", false);
        tr.put("text", message);
        tr.put("duration_ms", durationMs);
        tr.put("truncated", false);
        emit(listener, "tool_result", tr);
        return r;
    }

    private void recordMetrics(String toolName, boolean ok, long durationMs) {
        com.codeagent.observability.MetricsRegistry m = metrics;
        if (m == null) {
            return;
        }
        m.inc("tool.calls", "tool", toolName, "ok", String.valueOf(ok));
        m.observeMs("tool.duration_ms", durationMs, "tool", toolName);
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() > 200 ? one.substring(0, 200) + "…" : one;
    }

    private Map<String, Object> payload(ToolCall call, int round) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tool_name", call.name);
        m.put("args", call.arguments);
        m.put("tool_use_id", call.id);
        m.put("round", round);
        return m;
    }

    private void emit(AgentEventListener listener, String event, Map<String, Object> payload) {
        if (listener != null) {
            listener.onEvent(event, payload);
        }
    }
}