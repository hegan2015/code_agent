package com.codeagent.subagent;

import com.codeagent.agent.AgentLoop;
import com.codeagent.agent.AgentEventListener;
import com.codeagent.agent.AgentSession;
import com.codeagent.agent.ResultStatus;
import com.codeagent.agent.SessionEventBus;
import com.codeagent.agent.SessionManager;
import com.codeagent.agent.StopReason;
import com.codeagent.agent.SystemPrompts;
import com.codeagent.config.AppProps;
import com.codeagent.context.CostAccountant;
import com.codeagent.hook.HookBus;
import com.codeagent.hook.HookEvent;
import com.codeagent.llm.ChatModel;
import com.codeagent.llm.ChatResponse;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolRegistry;
import com.codeagent.util.Json;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * 子会话派发与摘要回收（详细设计 §10）。
 * 子不继承父历史、不写记忆、不自动 merge；钱归集父，token 不混入父。
 */
@Component
public class SubAgentRunner {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SubAgentRunner.class);

    /** 子任务结果性质。与父轮次的 ResultStatus 是两套枚举，不得复用（§2.8）。 */
    public enum SubAgentStatus {completed, failed, timeout, cancelled}

    private final AppProps props;
    private final ObjectProvider<AgentLoop> loop;
    private final SessionManager sessions;
    private final SessionEventBus bus;
    private final CostAccountant cost;
    private final ModelCatalog models;
    private final ObjectProvider<ToolRegistry> registry;
    private final AgentTypeLoader types;
    private final WorktreeManager worktrees;
    private final HookBus hooks;
    private final Semaphore slots;
    private final java.util.concurrent.atomic.AtomicInteger inflight = new java.util.concurrent.atomic.AtomicInteger();
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Map<String, Object>> summaries = new ConcurrentHashMap<>();
    /** 子代理进度节流：token/thinking/budget 这类高频事件按任务合并，关键状态事件仍即时。 */
    private static final long PROGRESS_MIN_MS = Math.max(0, envLong("CA_SUBAGENT_PROGRESS_MS", 200));
    private final Map<String, Long> lastProgressAt = new ConcurrentHashMap<>();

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

    private static String brief(String s) {
        if (s == null) {
            return "-";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 160 ? t.substring(0, 160) + "…" : t;
    }

    public SubAgentRunner(AppProps props, ObjectProvider<AgentLoop> loop, SessionManager sessions,
                          SessionEventBus bus, CostAccountant cost, ModelCatalog models, ObjectProvider<ToolRegistry> registry,
                          AgentTypeLoader types, WorktreeManager worktrees, HookBus hooks) {
        this.props = props;
        this.loop = loop;
        this.sessions = sessions;
        this.bus = bus;
        this.cost = cost;
        this.models = models;
        this.registry = registry;
        this.types = types;
        this.worktrees = worktrees;
        this.hooks = hooks;
        this.slots = new Semaphore(props.getMaxSubagents(), true);
    }

    public Map<String, Object> summary(String taskId) {
        return summaries.get(taskId);
    }

    public record Dispatch(String taskId, String error, Map<String, Object> immediate) {
    }

    public Dispatch dispatch(AgentSession parent, String description, String prompt, String type,
                             String isolation, boolean background, String requestedModel) {
        String kind = type == null || type.isBlank() ? "general-purpose" : type;
        Map<String, AgentTypeLoader.AgentType> custom = types.scan(parent);
        if (!ToolRegistry.SUBAGENT_TOOLSETS.containsKey(kind) && !custom.containsKey(kind)) {
            List<String> available = new ArrayList<>(ToolRegistry.SUBAGENT_TOOLSETS.keySet());
            available.addAll(custom.keySet());
            return new Dispatch(null, "未知 subagent_type：" + kind + "。可用：" + available
                    + "（不静默降级为 general-purpose，那等于把只读意图悄悄提权成可写）", null);
        }
        if (parent.depth + 1 > props.getMaxSubagentDepth()) {
            return new Dispatch(null, "嵌套深度超限：父深度 " + parent.depth + "，上限 "
                    + props.getMaxSubagentDepth() + "。请父层自己串行完成。", null);
        }
        ToolContext parentCtx = sessions.context(parent);
        if (custom.containsKey(kind)) {
            List<String> parentTools = registry.getObject().visible(parentCtx).stream().map(Tool::name).toList();
            List<String> extra = new ArrayList<>();
            for (String t : custom.get(kind).tools()) {
                if (!parentTools.contains(t)) {
                    extra.add(t);
                }
            }
            if (!extra.isEmpty()) {
                return new Dispatch(null, "自定义类型 " + kind + " 声明了父会话没有的工具 " + extra
                        + "，已拒绝（tools 只能收窄不能提权）", null);
            }
        }
        WorktreeManager.Worktree wt = null;
        if ("worktree".equals(isolation)) {
            WorktreeManager.Created c = worktrees.create(parent, description);
            if (c.error() != null) {
                return new Dispatch(null, c.error(), null);
            }
            wt = c.worktree();
        } else if (isolation != null && !isolation.isBlank() && !"default".equals(isolation)) {
            return new Dispatch(null, "isolation 只能 default / worktree，收到 " + isolation, null);
        }

        String childModel;
        if (requestedModel != null && !requestedModel.isBlank()) {
            if (ModelCatalog.AUTO.equals(requestedModel)) {
                return new Dispatch(null, "子 Agent 的 model 不接受 auto（虚拟模型）：显式给模型名，或不传由父层路由决定", null);
            }
            if (!models.known(requestedModel)) {
                return new Dispatch(null, "未知模型：" + requestedModel + "。可用：" + models.names(), null);
            }
            childModel = requestedModel;
        } else if ("explore".equals(kind) || "plan".equals(kind)) {
            String cheapest = models.cheapestConfigured();
            childModel = cheapest != null ? cheapest : effectiveModel(parent);
        } else {
            childModel = effectiveModel(parent);
        }

        String taskId = "task_" + UUID.randomUUID().toString().substring(0, 8);
        AgentSession child = new AgentSession(taskId, wt == null ? parent.root() : wt.path(), childModel);
        child.parentId = parent.id;
        child.ownerSession = parent.ownerSession();
        child.depth = parent.depth + 1;
        child.subagentType = kind;
        child.mode = parent.mode;
        child.persistTrajectory = false;
        child.approvalTimeoutMs = parent.approvalTimeoutMs;
        child.allowRules.addAll(parent.allowRules);
        child.denyRules.addAll(parent.denyRules);
        child.askRules.addAll(parent.askRules);
        child.additionalDirectories.addAll(parent.additionalDirectories);
        child.hardCost = parent.hardCost;
        child.extra.put("max_rounds", 30);
        child.extra.put("readonly_memory", true);
        if (custom.containsKey(kind)) {
            child.extra.put("tool_narrowing", new ArrayList<Object>(List.of(custom.get(kind).tools())));
            child.extra.put("role_prompt", custom.get(kind).rolePrompt());
        }
        AgentSession owner = child.ownerSession();
        AgentSession.SubAgentTask task = new AgentSession.SubAgentTask(taskId, kind, description, child);
        owner.subagentTasks.put(taskId, task);
        AgentEventListener bridge = (event, payload) -> forwardChildEvent(owner, task, event, payload);
        bus.subscribe(child.id, bridge);
        bus.emit(owner.id, "subagent_start", task.snapshot());
        log.info("subagent start task={} parent={} owner={} type={} model={} isolation={} background={} depth={} desc={}",
                taskId, parent.id, owner.id, kind, childModel, wt == null ? "default" : "worktree",
                background, child.depth, brief(description));

        final WorktreeManager.Worktree worktree = wt;
        Runnable job = () -> {
            try {
                slots.acquire();
                try {
                    if (task.execution.cancelled.get()) {
                        finish(parent, child, owner, task, worktree,
                                new AgentLoop.Turn(StopReason.cancelled, "", 0), null);
                        return;
                    }
                    task.markRunning();
                    emitProgress(owner, task, "started");
                    AgentLoop.Turn turn = loop.getObject().run(child, prompt);
                    finish(parent, child, owner, task, worktree, turn, null);
                } finally {
                    slots.release();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                finish(parent, child, owner, task, worktree,
                        new AgentLoop.Turn(StopReason.cancelled, "", 0), "子任务等待执行槽位时被中断");
            } catch (RuntimeException e) {
                finish(parent, child, owner, task, worktree,
                        new AgentLoop.Turn(StopReason.error, "", 0), e.getMessage());
            } finally {
                bus.unsubscribe(child.id, bridge);
                inflight.decrementAndGet();
            }
        };
        // 许可由 job 异步获取，派发瞬间读 availablePermits 会漏报排队；这里按已派发未完成的数量算位次
        int ahead = inflight.getAndIncrement();
        if (background) {
            pool.submit(job);
            Map<String, Object> imm = new LinkedHashMap<>();
            imm.put("task_id", taskId);
            imm.put("status", "dispatched");
            imm.put("queued_behind", Math.max(0, ahead - props.getMaxSubagents() + 1));
            imm.put("note", "后台执行，完成以 subagent_done 事件通知并在下一轮边界注入回执。不要轮询等待。");
            return new Dispatch(taskId, null, imm);
        }
        try {
            pool.submit(job).get();
        } catch (Exception e) {
            return new Dispatch(taskId, "前台子任务执行异常：" + e.getMessage(), null);
        }
        return new Dispatch(taskId, null, summaries.get(taskId));
    }

    private void forwardChildEvent(AgentSession owner, AgentSession.SubAgentTask task,
                                   String event, Map<String, Object> payload) {
        switch (event) {
            case "budget" -> {
                task.round = intValue(payload.get("turn_rounds"), task.round);
                task.maxRounds = intValue(payload.get("max_rounds"), task.maxRounds);
                task.activity = "第 " + Math.max(1, task.round) + "/" + task.maxRounds + " 轮";
            }
            case "tool_call" -> {
                task.round = intValue(payload.get("round"), task.round);
                String tool = String.valueOf(payload.getOrDefault("name", "工具"));
                task.currentTool = tool;
                task.lastTool = tool;
                task.toolCalls++;
                task.activity = "正在执行 " + tool;
            }
            case "tool_result" -> {
                if (Boolean.TRUE.equals(payload.get("ok"))) {
                    task.completedTools++;
                    task.activity = (task.lastTool == null ? "工具" : task.lastTool) + " 执行完成";
                } else {
                    task.failedTools++;
                    task.activity = (task.lastTool == null ? "工具" : task.lastTool) + " 执行失败";
                }
                task.currentTool = null;
            }
            case "phase" -> {
                String state = String.valueOf(payload.getOrDefault("state", ""));
                if ("AWAITING_APPROVAL".equals(state)) {
                    task.activity = "等待权限审批";
                } else if ("RUNNING".equals(state)) {
                    task.activity = task.activity.contains("等待") || "开始执行".equals(task.activity)
                            ? "正在运行" : task.activity;
                }
            }
            case "compressed" -> task.activity = "正在压缩上下文";
            case "thinking" -> {
                if (!"正在生成回复".equals(task.activity)) {
                    task.activity = "正在生成回复";
                }
            }
            case "token" -> {
                if (!"正在生成回复".equals(task.activity)) {
                    task.activity = "正在生成回复";
                }
            }
            case "error" -> {
                task.error = String.valueOf(payload.getOrDefault("message", "子任务运行出错"));
                task.activity = "运行出错，正在收尾";
            }
            case "result" -> {
                task.round = intValue(payload.get("turn_rounds"), task.round);
                task.promptTokens = longValue(payload.get("prompt_tokens"), task.promptTokens);
                task.completionTokens = longValue(payload.get("completion_tokens"), task.completionTokens);
                task.activity = "正在汇总结果";
            }
            case "permission_result" -> {
                Map<String, Object> result = new LinkedHashMap<>(payload);
                result.put("task_id", task.taskId);
                bus.emit(owner.id, "permission_result", result);
                task.activity = "allow".equals(result.get("decision"))
                        ? "审批已通过，继续执行" : "审批未通过，正在收尾";
            }
            default -> {
                return;
            }
        }
        task.promptTokens = task.execution.promptTokens;
        task.completionTokens = task.execution.completionTokens;
        emitProgress(owner, task, event);
    }

    private void emitProgress(AgentSession owner, AgentSession.SubAgentTask task, String event) {
        boolean urgent = switch (event) {
            case "tool_call", "tool_result", "error", "result", "permission_result",
                 "compressed", "phase", "done" -> true;
            default -> false;
        };
        long now = System.currentTimeMillis();
        if (!urgent) {
            Long last = lastProgressAt.get(task.taskId);
            if (last != null && now - last < PROGRESS_MIN_MS) {
                return;
            }
        }
        lastProgressAt.put(task.taskId, now);
        Map<String, Object> progress = task.snapshot();
        progress.put("last_event", event);
        bus.emit(owner.id, "subagent_progress", progress);
    }

    private void finish(AgentSession parent, AgentSession child, AgentSession owner,
                        AgentSession.SubAgentTask task, WorktreeManager.Worktree worktree,
                        AgentLoop.Turn turn, String failure) {
        Map<String, Object> summary = failure == null && !child.cancelled.get()
                ? collect(parent, child, task.taskId, task.type, turn, worktree)
                : failureSummary(parent, child, task, turn, failure);
        summaries.put(task.taskId, summary);
        String terminal = String.valueOf(summary.get("status"));
        String conclusion = String.valueOf(summary.getOrDefault("conclusion", ""));
        String error = failure != null ? failure : summary.get("error") instanceof String s ? s : null;
        task.finish(terminal, conclusion, error, summary.get("changed_files") instanceof List<?> files ? files : List.of());
        emitProgress(owner, task, "done");
        lastProgressAt.remove(task.taskId);
        Map<String, Object> done = new LinkedHashMap<>();
        done.put("task_id", task.taskId);
        done.put("summary", summary);
        done.put("changed_files", summary.getOrDefault("changed_files", List.of()));
        bus.emit(owner.id, "subagent_done", done);
        hooks.fire(HookEvent.SUBAGENT_STOP, child, summary);
        log.info("subagent done task={} type={} status={} rounds={} prompt_tokens={} completion_tokens={} cost={} changed_files={} error={}",
                task.taskId, task.type, terminal, child.rounds.get(), child.promptTokens,
                child.completionTokens, child.totalCost(),
                summary.get("changed_files") instanceof List<?> f ? f.size() : 0,
                error == null ? "-" : brief(error));
        parent.queue.add(AgentSession.UserInput.queued(
                "[子任务 " + task.taskId + " 回执]\n" + Json.write(summary), true, List.of()));
    }

    private Map<String, Object> failureSummary(AgentSession parent, AgentSession child, AgentSession.SubAgentTask task,
                                               AgentLoop.Turn turn, String failure) {
        Map<String, Object> out = new LinkedHashMap<>();
        StopReason reason = child.cancelled.get() ? StopReason.cancelled : turn.reason();
        out.put("task_id", task.taskId);
        out.put("status", statusOf(reason).name());
        out.put("type", task.type);
        out.put("conclusion", turn.finalText() == null ? "" : turn.finalText());
        out.put("changed_files", List.of());
        out.put("evidence", List.of());
        out.put("open_questions", List.of(failure == null ? "子任务未完成" : failure));
        out.put("usage", Map.of("rounds", child.rounds.get(), "prompt_tokens", child.promptTokens,
                "completion_tokens", child.completionTokens));
        out.put("stop_reason", reason.name());
        out.put("result_status", reason.status().name());
        out.put("error", failure == null ? "子任务已中断" : failure);
        cost.rollUpToParent(child, parent);
        @SuppressWarnings("unchecked")
        Map<String, Object> tokens = (Map<String, Object>) parent.extra.computeIfAbsent(
                "subagent_tokens", k -> new LinkedHashMap<String, Object>());
        tokens.put(task.taskId, out.get("usage"));
        return out;
    }

    /** auto 不是真实模型：取父层本轮实际模型，未跑过则回退默认强模型。 */
    private String effectiveModel(AgentSession s) {
        if (ModelCatalog.AUTO.equals(s.modelName)) {
            return s.lastModelUsed != null ? s.lastModelUsed : models.strongDefault();
        }
        return s.modelName;
    }

    private int intValue(Object value, int fallback) {        return value instanceof Number n ? n.intValue() : fallback;
    }

    private long longValue(Object value, long fallback) {
        return value instanceof Number n ? n.longValue() : fallback;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> collect(AgentSession parent, AgentSession child, String taskId, String kind,
                                        AgentLoop.Turn turn, WorktreeManager.Worktree wt) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("task_id", taskId);
        out.put("status", statusOf(turn.reason()).name());
        out.put("type", kind);
        String conclusion = turn.finalText();
        List<Object> changed = new ArrayList<>();
        List<Object> evidence = new ArrayList<>();
        List<Object> open = new ArrayList<>();
        try {
            ChatModel model = models.get(effectiveModel(child));
            ChatResponse resp = model.complete(SystemPrompts.summaryInstruction(2000),
                    conclusion == null ? "" : conclusion, 700);
            cost.record(child, model.name(), resp.usage, "subagent_summary");
            Map<String, Object> parsed = Json.readMap(resp.text.trim()
                    .replaceFirst("^```json", "").replaceFirst("```$", "").trim());
            if (parsed.get("conclusion") instanceof String s) {
                conclusion = s;
            }
            if (parsed.get("changed_files") instanceof List<?> l) {
                changed.addAll(l);
            }
            if (parsed.get("evidence") instanceof List<?> l) {
                evidence.addAll(l);
            }
            if (parsed.get("open_questions") instanceof List<?> l) {
                open.addAll(l);
            }
        } catch (Exception e) {
            open.add("摘要结构化失败（" + e.getMessage() + "），以下为子 Agent 原始结论");
        }
        if (conclusion != null && conclusion.length() > 2000) {
            conclusion = conclusion.substring(0, 2000) + "…[超 2000 字符上限：子 Agent 未自行压缩，父层已截断并告警]";
        }
        out.put("conclusion", conclusion == null ? "" : conclusion);
        out.put("changed_files", changed);
        out.put("evidence", evidence);
        out.put("open_questions", open);
        if (wt != null) {
            WorktreeManager.Finish f = worktrees.finish(wt);
            out.put("worktree_branch", f.hasChanges() ? f.branch() : null);
            out.put("worktree_note", f.note());
            if (f.hasChanges()) {
                out.put("worktree_diff", f.changedFiles());
                out.put("conflict_prediction", worktrees.predictConflicts(wt));
            }
        }
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("rounds", child.rounds.get());
        usage.put("prompt_tokens", child.promptTokens);
        usage.put("completion_tokens", child.completionTokens);
        out.put("usage", usage);
        out.put("stop_reason", turn.reason().name());
        out.put("result_status", turn.reason().status().name());

        // 钱归集父，token 单列不混入（红线 16）
        cost.rollUpToParent(child, parent);
        Map<String, Object> subTokens = (Map<String, Object>) parent.extra.computeIfAbsent(
                "subagent_tokens", k -> new LinkedHashMap<String, Object>());
        subTokens.put(taskId, usage);
        return out;
    }

    private SubAgentStatus statusOf(StopReason reason) {
        ResultStatus rs = reason.status();
        return switch (rs) {
            case success -> SubAgentStatus.completed;
            case cancelled -> SubAgentStatus.cancelled;
            case interrupted -> SubAgentStatus.cancelled;
            case partial -> reason == StopReason.time_exceeded ? SubAgentStatus.timeout : SubAgentStatus.failed;
            case failed -> reason == StopReason.budget_exceeded ? SubAgentStatus.timeout : SubAgentStatus.failed;
        };
    }
}