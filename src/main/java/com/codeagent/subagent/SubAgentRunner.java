package com.codeagent.subagent;

import com.codeagent.agent.AgentLoop;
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
                             String isolation, boolean background) {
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

        String taskId = "task_" + UUID.randomUUID().toString().substring(0, 8);
        AgentSession child = new AgentSession(taskId, wt == null ? parent.workspace : wt.path(), parent.modelName);
        child.parentId = parent.id;
        child.depth = parent.depth + 1;
        child.subagentType = kind;
        child.mode = parent.mode;
        child.allowRules.addAll(parent.allowRules);
        child.denyRules.addAll(parent.denyRules);
        child.askRules.addAll(parent.askRules);
        child.additionalDirectories.addAll(parent.additionalDirectories);
        child.softCost = parent.softCost;
        child.hardCost = parent.hardCost;
        child.extra.put("max_rounds", 30);
        child.extra.put("readonly_memory", true);
        if (custom.containsKey(kind)) {
            child.extra.put("tool_narrowing", new ArrayList<Object>(List.of(custom.get(kind).tools())));
            child.extra.put("role_prompt", custom.get(kind).rolePrompt());
        }
        sessions.register(child);
        final WorktreeManager.Worktree worktree = wt;
        Map<String, Object> start = new LinkedHashMap<>();
        start.put("task_id", taskId);
        start.put("type", kind);
        start.put("workspace", child.workspace.toString());
        start.put("depth", child.depth);
        bus.emit(parent.id, "subagent_start", start);

        Runnable job = () -> {
            try {
                slots.acquire();
                try {
                    AgentLoop.Turn turn = loop.getObject().run(child, prompt);
                    Map<String, Object> summary = collect(parent, child, taskId, kind, turn, worktree);
                    summaries.put(taskId, summary);
                    bus.emit(parent.id, "subagent_done", Map.of("task_id", taskId, "summary", summary,
                            "changed_files", summary.getOrDefault("changed_files", List.of())));
                    hooks.fire(HookEvent.SUBAGENT_STOP, child, summary);
                    parent.queue.add(AgentSession.UserInput.queued(
                            "[子任务 " + taskId + " 回执]\n" + Json.write(summary), true, List.of()));
                } finally {
                    slots.release();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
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
            ChatModel model = models.get(child.modelName);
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