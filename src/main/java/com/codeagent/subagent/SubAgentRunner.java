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
import com.codeagent.llm.ModelRouter;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolRegistry;
import com.codeagent.util.Json;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;

/**
 * 子会话派发与摘要回收（详细设计 §10）。
 * 子不继承父历史、不写记忆、不自动 merge；钱归集父，token 不混入父。
 */
@Component
public class SubAgentRunner {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SubAgentRunner.class);

    /** 子任务结果性质。与父轮次的 ResultStatus 是两套枚举，不得复用（§2.8）。partial=跑完但回执未核实。 */
    public enum SubAgentStatus {completed, failed, timeout, cancelled, partial}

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
    /** 可选：auto 父会话下按子代理类型路由模型；测试旧构造不注入时退回父层实际模型。 */
    private volatile ModelRouter router;
    private final Semaphore slots;
    private final java.util.concurrent.atomic.AtomicInteger inflight = new java.util.concurrent.atomic.AtomicInteger();
    private final ExecutorService pool = com.codeagent.util.Threads.virtual("subagent-run");
    private final Map<String, Map<String, Object>> summaries = new ConcurrentHashMap<>();
    /** 子代理进度节流：token/thinking/budget 这类高频事件按任务合并，关键状态事件仍即时。 */
    private static final long PROGRESS_MIN_MS = Math.max(0, envLong("CA_SUBAGENT_PROGRESS_MS", 200));
    /** 回执核对失败的自动修复轮数上限（同一子会话续跑，不新建任务）。 */
    private static final int RECEIPT_RETRY_LIMIT = 1;
    /**
     * 父会话未配金额闸（<=0）时子会话的独立默认上限（元）：子代理不能裸奔烧钱。
     * 先用常量兜底，后续可配置化到 AppProps（配置文件不在本批改动范围）。
     */
    private static final java.math.BigDecimal DEFAULT_CHILD_HARD_COST = new java.math.BigDecimal("2.0");
    private static final java.math.BigDecimal MIN_REMAINING_BUDGET = new java.math.BigDecimal("0.05");
    private static final java.math.BigDecimal RESERVATION_EPSILON = new java.math.BigDecimal("0.0001");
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
                          SessionEventBus bus, CostAccountant cost, ModelCatalog models,
                          ObjectProvider<ToolRegistry> registry, AgentTypeLoader types,
                          WorktreeManager worktrees, HookBus hooks) {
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

    @Autowired(required = false)
    public void setRouter(ModelRouter router) {
        this.router = router;
    }

    /** 直接结构化回执的长度上限：超过则交给便宜模型压缩。 */
    private static final int DIRECT_SUMMARY_LIMIT = 2000;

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
        // 派发前检查父会话剩余金额预算并按子任务预留，避免并发子代理在父闸反应过来前烧穿
        java.math.BigDecimal reservedBudget = java.math.BigDecimal.ZERO;
        if (com.codeagent.util.Money.positive(parent.hardCost)) {
            java.math.BigDecimal spent = cost.gateAmount(parent);
            java.math.BigDecimal reserved = reservedCost(parent);
            java.math.BigDecimal remaining = parent.hardCost.subtract(spent).subtract(reserved);
            if (remaining.compareTo(MIN_REMAINING_BUDGET) <= 0) {
                return new Dispatch(null, String.format(
                        "父会话金额预算不足（闸 %s，已用 %s，子任务已预留 %s），不再派发子任务；请父层收敛或自行完成",
                        com.codeagent.util.Money.plain(parent.hardCost),
                        com.codeagent.util.Money.plain(spent),
                        com.codeagent.util.Money.plain(reserved)), null);
            }
            reservedBudget = DEFAULT_CHILD_HARD_COST.min(remaining);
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
        } else if (ModelCatalog.AUTO.equals(parent.modelName) && router != null) {
            /* auto 父会话下按子代理类型显式路由：只读探索/验证走读档，plan 走能力档，
               general-purpose 走干活档，不再一律跟随父轮次模型（父跑问答轮时会把子代理也拖到便宜档）。 */
            childModel = routedModel(parent, kind);
        } else {
            /* 跟随父层本轮实际模型：父轮次已由 ModelSelector 按任务与画像选过档，
               子代理再无条件换强模型既违背用户选择，也重复付能力档的钱。 */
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
        // 父有闸随父；父无闸（默认 0/-1）时子会话用独立默认上限，不继承「无闸」
        child.hardCost = com.codeagent.util.Money.positive(parent.hardCost)
                ? parent.hardCost : DEFAULT_CHILD_HARD_COST;
        if (com.codeagent.util.Money.positive(reservedBudget)) {
            reserveCost(parent, reservedBudget);
            child.extra.put("reserved_cost", reservedBudget);
        }
        child.extra.put("max_rounds", 30);
        child.extra.put("readonly_memory", true);
        child.extra.put("subagent_start_ms", System.currentTimeMillis());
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
        log.info("subagent start task={} parent={} owner={} type={} model={} isolation={} "
                + "background={} depth={} desc={}",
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
                 "compressed", "phase", "receipt_format_retry", "done" -> true;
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
        Map<String, Object> summary;
        if (failure == null && !child.cancelled.get()) {
            AgentLoop.Turn current = turn;
            int formatRetries = 0;
            /* 末轮没按结构化回执收尾时，先让同一子会话做一次格式纠错续跑（比总靠摘要模型压缩更准且省 token）。 */
            if (needsReceiptFormatRepair(current.finalText())) {
                task.activity = "回执格式不合规，第 1 次格式纠错续跑";
                emitProgress(owner, task, "receipt_format_retry");
                try {
                    AgentLoop.Turn repaired = loop.getObject().run(child,
                            SystemPrompts.receiptFormatRepair(DIRECT_SUMMARY_LIMIT));
                    if (repaired != null && !child.cancelled.get()
                            && parseSummaryJson(repaired.finalText()) != null) {
                        current = repaired;
                        formatRetries = 1;
                    }
                } catch (RuntimeException e) {
                    log.warn("subagent receipt format retry fail task={} msg={}", task.taskId, e.getMessage());
                }
            }
            summary = summarize(child, task.taskId, task.type, current);
            if (formatRetries > 0) {
                summary.put("receipt_format_retry", formatRetries);
            }
            attachReceipt(summary, child);
            int retries = 0;
            while (retries < RECEIPT_RETRY_LIMIT && !child.cancelled.get()
                    && shouldRetryReceipt(task.type, summary)) {
                retries++;
                task.activity = "回执核对未通过，第 " + retries + " 次自动修复";
                emitProgress(owner, task, "receipt_retry");
                try {
                    AgentLoop.Turn repaired = loop.getObject().run(child,
                            SystemPrompts.receiptRepair(receiptIssues(summary)));
                    if (repaired == null) {
                        break;
                    }
                    current = repaired;
                } catch (RuntimeException e) {
                    log.warn("subagent receipt retry fail task={} msg={}", task.taskId, e.getMessage());
                    break;
                }
                summary = summarize(child, task.taskId, task.type, current);
                summary.put("receipt_retry", retries);
                attachReceipt(summary, child);
            }
            finalizeRun(parent, child, task.taskId, summary, worktree);
        } else {
            summary = failureSummary(parent, child, task, turn, failure);
        }
        applyReceiptCheck(task, summary);
        summaries.put(task.taskId, summary);
        String terminal = String.valueOf(summary.get("status"));
        String conclusion = String.valueOf(summary.getOrDefault("conclusion", ""));
        String error = failure != null ? failure : summary.get("error") instanceof String s ? s : null;
        // 任务快照只认四态（AgentSession.finish）：partial 按 failed 展示，回执里保留 partial 与未核注明细
        task.finish("partial".equals(terminal) ? "failed" : terminal, conclusion, error,
                summary.get("changed_files") instanceof List<?> files ? files : List.of());
        emitProgress(owner, task, "done");
        lastProgressAt.remove(task.taskId);
        Map<String, Object> done = new LinkedHashMap<>();
        done.put("task_id", task.taskId);
        done.put("summary", summary);
        done.put("changed_files", summary.getOrDefault("changed_files", List.of()));
        bus.emit(owner.id, "subagent_done", done);
        hooks.fire(HookEvent.SUBAGENT_STOP, child, summary);
        log.info("subagent done task={} type={} status={} rounds={} prompt_tokens={} "
                + "completion_tokens={} cost={} changed_files={} error={}",
                task.taskId, task.type, terminal, child.rounds.get(), child.promptTokens,
                child.completionTokens, child.totalCost(),
                summary.get("changed_files") instanceof List<?> f ? f.size() : 0,
                error == null ? "-" : brief(error));
        sessions.deliverReceipt(parent,
                "[子任务 " + task.taskId + " 回执]\n" + Json.write(summary));
    }

    /** 回执核对失败自动修复一次：可写类型就地修正；explore/verify 只读也要重试（重述结论/补真实引用），仍失败降级。 */
    static boolean shouldRetryReceipt(String type, Map<String, Object> summary) {
        if (!List.of("general-purpose", "explore", "verify").contains(type)) {
            return false;
        }
        if (!(summary.get("receipt_check") instanceof Map<?, ?> check)
                || Boolean.TRUE.equals(check.get("ok"))) {
            return false;
        }
        return check.get("issues") instanceof List<?> issues && !issues.isEmpty();
    }

    private static List<String> receiptIssues(Map<String, Object> summary) {
        List<String> issues = new ArrayList<>();
        if (summary.get("receipt_check") instanceof Map<?, ?> check
                && check.get("issues") instanceof List<?> list) {
            for (Object o : list) {
                issues.add(String.valueOf(o));
            }
        }
        return issues;
    }

    /**
     * 回执核对（轻量版）：逐条验证 changed_files 真的动过、completed 台账项的 acceptance 真有通过证据。
     * 可写子任务（general-purpose）核对失败先在同一会话自动修复 1 次；仍失败才降为 failed，防止「说改了没改」。
     */
    static Map<String, Object> receiptCheck(java.nio.file.Path workspace, String sessionId,
                                            long startMs, List<?> changedFiles) {
        return receiptCheck(workspace, sessionId, startMs, changedFiles, null);
    }

    /**
     * 回执核对（轻量版）：逐条验证 changed_files 真的动过、completed 台账项的 acceptance 真有通过证据，
     * citations 的 file/line 真实存在（citations 传 null 表示该通道未提供，跳过引用核对）。
     * 可写子任务（general-purpose）核对失败先在同一会话自动修复 1 次；仍失败才降为 failed，防止「说改了没改」。
     */
    static Map<String, Object> receiptCheck(java.nio.file.Path workspace, String sessionId,
                                            long startMs, List<?> changedFiles, List<?> citations) {
        List<String> issues = new ArrayList<>();
        int checked = 0;
        java.nio.file.Path root = workspace.toAbsolutePath().normalize();
        for (Object o : changedFiles == null ? List.of() : changedFiles) {
            String path = null;
            String change = "modified";
            if (o instanceof Map<?, ?> m) {
                Object p = m.get("path");
                Object c = m.get("change");
                path = p == null ? "" : String.valueOf(p);
                change = c == null ? "modified" : String.valueOf(c);
            } else if (o instanceof String s) {
                path = s;
            }
            if (path == null || path.isBlank() || path.startsWith("http")) {
                continue;
            }
            java.nio.file.Path f = workspace.resolve(path).normalize();
            if (!f.toAbsolutePath().normalize().startsWith(root)) {
                issues.add("改动路径越界：" + path);
                continue;
            }
            checked++;
            boolean deleted = "deleted".equalsIgnoreCase(change);
            if (deleted) {
                if (java.nio.file.Files.exists(f)) {
                    issues.add("声明删除但文件仍存在：" + path);
                }
            } else if (!java.nio.file.Files.exists(f)) {
                issues.add("声明改动但文件不存在：" + path);
            } else if (startMs > 0) {
                try {
                    if (java.nio.file.Files.getLastModifiedTime(f).toMillis() < startMs - 3000) {
                        issues.add("声明改动但文件时间早于任务开始：" + path);
                    }
                } catch (Exception ignored) {
                    // 读不到时间就不额外判定
                }
            }
        }
        com.codeagent.tool.builtin.TaskLedger.Ledger led =
                com.codeagent.tool.builtin.TaskLedger.load(workspace, sessionId);
        for (Map<String, Object> t : led.tasks()) {
            if (!"completed".equals(String.valueOf(t.get("status")))) {
                continue;
            }
            String acceptance = String.valueOf(t.getOrDefault("acceptance", "")).trim();
            if (acceptance.isEmpty()) {
                continue;
            }
            String id = String.valueOf(t.get("id"));
            if (!com.codeagent.tool.builtin.Evidence.passed(workspace, sessionId, id, acceptance)) {
                issues.add("台账项 " + id + " 标记完成但验收命令无通过证据：" + acceptance);
            }
        }
        if (issues.size() > 6) {
            issues = new ArrayList<>(issues.subList(0, 6));
        }
        if (citations != null) {
            int valid = 0;
            for (Object o : citations) {
                if (!(o instanceof Map<?, ?> m)) {
                    continue;
                }
                String file = m.get("file") == null ? "" : String.valueOf(m.get("file")).trim();
                int line = m.get("line") instanceof Number n ? n.intValue() : 0;
                if (file.isBlank()) {
                    issues.add("引用缺少 file");
                    continue;
                }
                java.nio.file.Path f = workspace.resolve(file).normalize();
                if (!f.toAbsolutePath().normalize().startsWith(root)) {
                    issues.add("引用路径越界：" + file);
                    continue;
                }
                if (!java.nio.file.Files.exists(f)) {
                    issues.add("引用文件不存在：" + file);
                    continue;
                }
                if (line <= 0) {
                    issues.add("引用缺行号：" + file);
                    continue;
                }
                try (var lines = java.nio.file.Files.lines(f)) {
                    if (lines.skip(Math.max(0, line - 1L)).findFirst().isEmpty()) {
                        issues.add("引用行号超出文件长度：" + file + ":" + line);
                        continue;
                    }
                } catch (Exception ignored) {
                    // 读取失败不额外判定
                }
                valid++;
            }
            if (valid == 0) {
                issues.add("回执缺少有效 citations（file+line）：结论必须给出可核对的证据锚点");
            }
        }
        if (issues.size() > 6) {
            issues = new ArrayList<>(issues.subList(0, 6));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", issues.isEmpty());
        out.put("checked_files", checked);
        out.put("issues", issues);
        return out;
    }

    @SuppressWarnings("unchecked")
    static void applyReceiptCheck(AgentSession.SubAgentTask task, Map<String, Object> summary) {
        Object raw = summary.get("receipt_check");
        if (!(raw instanceof Map<?, ?> check) || Boolean.TRUE.equals(check.get("ok"))) {
            return;
        }
        List<String> issues = new ArrayList<>();
        if (check.get("issues") instanceof List<?> l) {
            for (Object o : l) {
                issues.add(String.valueOf(o));
            }
        }
        if (issues.isEmpty()) {
            return;
        }
        boolean readonly = "explore".equals(task.type) || "verify".equals(task.type);
        if ("general-purpose".equals(task.type)) {
            summary.put("status", "failed");
            summary.put("error", "子 Agent 回执核对未通过：" + String.join("；", issues));
        } else if (readonly) {
            // 只读子任务无法就地修正：降 partial 并标未核实，父层不得把其结论当已核实证据使用
            summary.put("status", SubAgentStatus.partial.name());
            summary.put("error", "子 Agent 回执核对未通过（结论未核实）：" + String.join("；", issues));
        }
        List<Object> open = new ArrayList<>();
        if (summary.get("open_questions") instanceof List<?> l) {
            open.addAll(l);
        }
        for (String issue : issues) {
            open.add((readonly ? "回执核对（未核实）：" : "回执核对：") + issue);
        }
        summary.put("open_questions", open);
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
        out.put("cost", child.totalCost());
        out.put("currency", child.costCurrency);
        releaseReservation(parent, child);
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

    private int intValue(Object value, int fallback) {
        return value instanceof Number n ? n.intValue() : fallback;
    }

    private long longValue(Object value, long fallback) {
        return value instanceof Number n ? n.longValue() : fallback;
    }

    /** 模型总结 + 结构化解析；可重试调用（自动修复后再汇总一次），不落收尾副作用。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> summarize(AgentSession child, String taskId, String kind, AgentLoop.Turn turn) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("task_id", taskId);
        out.put("status", statusOf(turn.reason()).name());
        out.put("type", kind);
        String conclusion = turn.finalText();
        List<Object> changed = new ArrayList<>();
        List<Object> evidence = new ArrayList<>();
        List<Object> touchPoints = new ArrayList<>();
        List<Object> citations = new ArrayList<>();
        List<Object> open = new ArrayList<>();
        Map<String, Object> parsed = null;
        /* 末轮本身已按要求给出结构化 JSON 回执且不超长时直接采用，省一次摘要调用；
           只有非 JSON（自由文本）或超长才补调便宜候选模型压缩。 */
        if (conclusion != null && conclusion.trim().length() <= DIRECT_SUMMARY_LIMIT) {
            Map<String, Object> direct = parseSummaryJson(conclusion);
            if (direct != null && (direct.containsKey("conclusion") || direct.containsKey("changed_files")
                    || direct.containsKey("citations"))) {
                parsed = direct;
                out.put("summary_source", "direct");
            }
        }
        if (parsed == null) {
            try {
                ChatModel model = summaryModel(child);
                ChatResponse resp = model.complete(SystemPrompts.summaryInstruction(DIRECT_SUMMARY_LIMIT),
                        conclusion == null ? "" : conclusion, 700);
                cost.record(child, model.name(), resp.usage, "subagent_summary");
                parsed = parseSummaryJson(resp.text);
                out.put("summary_source", "model:" + model.name());
            } catch (Exception e) {
                open.add("摘要结构化失败（" + e.getMessage() + "），以下为子 Agent 原始结论");
            }
        }
        if (parsed != null) {
            if (parsed.get("conclusion") instanceof String s) {
                conclusion = s;
            }
            if (parsed.get("changed_files") instanceof List<?> l) {
                changed.addAll(l);
            }
            if (parsed.get("evidence") instanceof List<?> l) {
                evidence.addAll(l);
            }
            if (parsed.get("touch_points") instanceof List<?> l) {
                touchPoints.addAll(l);
            }
            if (parsed.get("citations") instanceof List<?> l) {
                citations.addAll(l);
            }
            if (parsed.get("open_questions") instanceof List<?> l) {
                open.addAll(l);
            }
        }
        if (conclusion != null && conclusion.length() > DIRECT_SUMMARY_LIMIT) {
            conclusion = conclusion.substring(0, DIRECT_SUMMARY_LIMIT) + "…[超 2000 字符上限：子 Agent 未自行压缩，父层已截断并告警]";
        }
        out.put("conclusion", conclusion == null ? "" : conclusion);
        out.put("changed_files", changed);
        out.put("evidence", evidence);
        out.put("touch_points", touchPoints);
        out.put("citations", citations);
        out.put("open_questions", open);
        out.put("usage", usageOf(child));
        out.put("stop_reason", turn.reason().name());
        out.put("result_status", turn.reason().status().name());
        out.put("cost", child.totalCost());
        out.put("currency", child.costCurrency);
        return out;
    }

    /** 末轮是否未满足结构化回执要求：非 JSON、缺关键字段或超长。 */
    static boolean needsReceiptFormatRepair(String text) {
        if (text == null || text.trim().length() > DIRECT_SUMMARY_LIMIT) {
            return true;
        }
        Map<String, Object> parsed = parseSummaryJson(text);
        return parsed == null || !(parsed.containsKey("conclusion") || parsed.containsKey("changed_files")
                || parsed.containsKey("citations"));
    }

    /** 解析结构化摘要：容忍 ```json 围栏；非 JSON 对象返回 null 而不是抛异常。 */
    static Map<String, Object> parseSummaryJson(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim().replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "").trim();
        if (!t.startsWith("{") || !t.endsWith("}")) {
            return null;
        }
        try {
            return Json.readMap(t);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 摘要模型：优先便宜候选（auto 路由 auxModel / catalog cheap），失败回退子会话实际模型。 */
    private ChatModel summaryModel(AgentSession child) {
        String main = effectiveModel(child);
        int occ = child.extra.get("auto_occupancy") instanceof Number n ? n.intValue() : 0;
        try {
            String cheap = router != null ? router.auxModel(child, occ, main, Set.of()) : null;
            if (cheap == null && router == null) {
                cheap = models.cheapModel();
            }
            if (cheap != null && !cheap.equals(main) && !"local-stub".equals(cheap) && models.known(cheap)) {
                ChatModel m = models.get(cheap);
                if (m != null) {
                    return m;
                }
            }
        } catch (RuntimeException e) {
            log.debug("subagent summary cheap model unavailable: {}", e.getMessage());
        }
        return models.get(main);
    }

    /** auto 父会话下按子代理类型路由：explore/verify 读档、plan 能力档、其余干活档。 */
    private String routedModel(AgentSession parent, String kind) {
        int occ = parent.extra.get("auto_occupancy") instanceof Number n ? n.intValue() : 0;
        try {
            ModelRouter.Decision d = switch (kind) {
                case "explore", "verify" -> router.routeReadOnly(parent, occ, Set.of());
                case "plan" -> router.routeStrong(parent, occ, Set.of());
                default -> router.route(parent, occ, Set.of());
            };
            if (d != null && d.model() != null && !"local-stub".equals(d.model())) {
                return d.model();
            }
        } catch (RuntimeException e) {
            log.debug("subagent route fallback: {}", e.getMessage());
        }
        return effectiveModel(parent);
    }

    private static java.math.BigDecimal reservedCost(AgentSession parent) {
        java.math.BigDecimal v = com.codeagent.util.Money.of(parent.extra.get("subagent_reserved_cost"));
        return v == null ? java.math.BigDecimal.ZERO : v;
    }

    private static void reserveCost(AgentSession parent, java.math.BigDecimal amount) {
        synchronized (parent.extra) {
            parent.extra.put("subagent_reserved_cost", reservedCost(parent).add(amount));
        }
    }

    private static void releaseReservation(AgentSession parent, AgentSession child) {
        java.math.BigDecimal amount = com.codeagent.util.Money.of(child.extra.remove("reserved_cost"));
        if (amount != null && com.codeagent.util.Money.positive(amount)) {
            synchronized (parent.extra) {
                java.math.BigDecimal left = reservedCost(parent).subtract(amount);
                if (left.compareTo(RESERVATION_EPSILON) <= 0) {
                    parent.extra.remove("subagent_reserved_cost");
                } else {
                    parent.extra.put("subagent_reserved_cost", left);
                }
            }
        }
    }

    /**
     * 回执核对 = 落盘实证 + 轨迹核对：模型二次复述的 changed_files/citations 不得超出
     * 子会话真实轨迹（写快照/读取台账/焦点文件），差集一律标「未核实」并计入核对失败，
     * 防止摘要模型凭正文想象出改动与引用。
     */
    @SuppressWarnings("unchecked")
    void attachReceipt(Map<String, Object> summary, AgentSession child) {
        long startMs = child.extra.get("subagent_start_ms") instanceof Number n ? n.longValue() : 0L;
        List<?> changed = summary.get("changed_files") instanceof List<?> l ? l : List.of();
        List<?> citations = summary.get("citations") instanceof List<?> l ? l : List.of();
        Map<String, Object> check = receiptCheck(child.workspace, child.id, startMs, changed, citations);
        Set<String> touched = trajectoryPaths(child);
        List<String> issues = new ArrayList<>((List<String>) check.get("issues"));
        for (Object o : changed) {
            String path = declaredPath(o);
            if (path != null && !path.isBlank() && !path.startsWith("http")
                    && !touched.contains(normPath(child, path))) {
                issues.add("未核实：声明改动不在子会话真实轨迹中：" + path);
            }
        }
        for (Object o : citations) {
            if (o instanceof Map<?, ?> m && m.get("file") != null) {
                String file = String.valueOf(m.get("file")).trim();
                if (!file.isBlank() && !touched.contains(normPath(child, file))) {
                    issues.add("未核实：引用文件不在子会话真实轨迹中：" + file);
                }
            }
        }
        check.put("issues", issues);
        check.put("ok", issues.isEmpty());
        summary.put("receipt_check", check);
    }

    private static String declaredPath(Object o) {
        if (o instanceof Map<?, ?> m) {
            return m.get("path") == null ? null : String.valueOf(m.get("path")).trim();
        }
        return o instanceof String s ? s.trim() : null;
    }

    /** 子会话真实动过/读过的文件：本轮写快照 + 读取台账/焦点（工具调用留下的痕迹）。 */
    private static Set<String> trajectoryPaths(AgentSession child) {
        Set<String> out = new LinkedHashSet<>();
        for (Map<String, Object> f : child.turnFiles) {
            if (f.get("path") instanceof String p) {
                out.add(normPath(child, p));
            }
        }
        for (String p : child.readLedger.keySet()) {
            out.add(normPath(child, p));
        }
        for (String p : child.focusFiles) {
            out.add(normPath(child, p));
        }
        for (String p : child.readState.keySet()) {
            out.add(normPath(child, p));
        }
        return out;
    }

    /** 轨迹与声明的路径统一成工作区相对口径，绝对路径/反斜杠/./ 前缀都不算差异。 */
    private static String normPath(AgentSession child, String p) {
        String t = p.replace('\\', '/');
        String root = child.root().toString().replace('\\', '/');
        if (t.startsWith(root + "/")) {
            t = t.substring(root.length() + 1);
        }
        return t.replaceFirst("^\\./", "");
    }

    /** 收尾副作用只在全部尝试结束后做一次：worktree 结算、成本归集父层、token 单列。 */
    @SuppressWarnings("unchecked")
    private void finalizeRun(AgentSession parent, AgentSession child, String taskId,
                             Map<String, Object> out, WorktreeManager.Worktree wt) {
        if (wt != null) {
            WorktreeManager.Finish f = worktrees.finish(wt);
            out.put("worktree_branch", f.hasChanges() ? f.branch() : null);
            out.put("worktree_note", f.note());
            if (f.hasChanges()) {
                out.put("worktree_diff", f.changedFiles());
                out.put("conflict_prediction", worktrees.predictConflicts(wt));
            }
        }
        Map<String, Object> usage = usageOf(child);
        out.put("usage", usage);
        out.put("cost", child.totalCost());
        out.put("currency", child.costCurrency);
        releaseReservation(parent, child);
        // 钱归集父，token 单列不混入（红线 16）
        cost.rollUpToParent(child, parent);
        Map<String, Object> subTokens = (Map<String, Object>) parent.extra.computeIfAbsent(
                "subagent_tokens", k -> new LinkedHashMap<String, Object>());
        subTokens.put(taskId, usage);
    }

    private static Map<String, Object> usageOf(AgentSession child) {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("rounds", child.rounds.get());
        usage.put("prompt_tokens", child.promptTokens);
        usage.put("completion_tokens", child.completionTokens);
        return usage;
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