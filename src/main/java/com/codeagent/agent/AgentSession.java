package com.codeagent.agent;

import com.codeagent.llm.ChatMessage;
import com.codeagent.permission.PermissionMode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** 会话态。每会话一份，无全局锁（解 G2）。 */
public class AgentSession {

    public final String id;
    public final long createdAt = System.currentTimeMillis();
    /** 配置与历史归属键：用户选择的工作区，隔离会话也保持不变。 */
    public volatile Path workspace;
    /** 隔离会话的 git 工作树；非隔离为 null。 */
    public volatile Path worktreeRepo;
    public volatile Path worktreePath;
    public volatile String worktreeBranch;
    public volatile String worktreeBase;
    public volatile PermissionMode mode = PermissionMode.ASK;
    public volatile String modelName;
    public volatile String title = "新会话";
    public volatile Long approvalTimeoutMs = null;
    public volatile SessionState state = SessionState.IDLE;

    public final List<ChatMessage> history = Collections.synchronizedList(new ArrayList<>());
    public final List<Path> additionalDirectories = Collections.synchronizedList(new ArrayList<>());
    public final List<String> allowRules = Collections.synchronizedList(new ArrayList<>());
    public final List<String> denyRules = Collections.synchronizedList(new ArrayList<>());
    public final List<String> askRules = Collections.synchronizedList(new ArrayList<>());

    public final AtomicBoolean interruptRequested = new AtomicBoolean(false);
    public final AtomicBoolean cancelled = new AtomicBoolean(false);
    public final LinkedBlockingQueue<UserInput> queue = new LinkedBlockingQueue<>();
    /** 轮次循环是否在跑（含轮间消费队列与等待写锁），提交据此决定入队而非并发开新轮。 */
    private final AtomicBoolean loopActive = new AtomicBoolean(false);
    /** 等待同工作区写锁期间为 true：不计活跃时长，前端显示「等待写锁」。 */
    public volatile boolean waitingWorkspaceLock = false;

    public final Map<String, ReadState> readState = new ConcurrentHashMap<>();
    /** 已读文件台账：压缩丢弃正文后仍能提示「读过什么、是否已变」，减少盲目重读。 */
    public final Map<String, ReadLedger> readLedger = new ConcurrentHashMap<>();
    public static final int READ_LEDGER_CAP = 40;
    public final Map<String, String> sessionAllows = new ConcurrentHashMap<>();
    public final Map<String, String> sessionDirAllows = new ConcurrentHashMap<>();
    /** 会话级「按工具名」放行：MCP 工具参数每次不同，按签名记会反复询问。 */
    public final Set<String> sessionToolAllows = ConcurrentHashMap.newKeySet();
    public final Map<String, ApprovalRequest> approvals = new ConcurrentHashMap<>();
    /** 挂起的 AskUserQuestion 提问（与审批各自独立，互不覆盖）。 */
    public final Map<String, QuestionRequest> questions = new ConcurrentHashMap<>();
    public final Map<String, BackgroundTask> tasks = new ConcurrentHashMap<>();
    public final Map<String, SubAgentTask> subagentTasks = new ConcurrentHashMap<>();
    public volatile boolean persistTrajectory = true;
    public final Map<String, Integer> signatureCounts = new ConcurrentHashMap<>();
    /** 已执行（或从轨迹恢复）的 tool_call_id → 首次结果：同 id 重放直接返回首次结果，不重复产生副作用。 */
    public final Map<String, ReplayedTool> replayedTools = new ConcurrentHashMap<>();
    /** 正在执行中的 tool_call_id 占位，防并发重复执行。 */
    public final Set<String> inFlightToolCalls = ConcurrentHashMap.newKeySet();
    /** 结果未知的工具调用（超时/异常/恢复时缺少应答）：重试前需先核实副作用状态。 */
    public final Set<String> unknownToolCalls = ConcurrentHashMap.newKeySet();

    /** 幂等重放缓存条目：保存首次执行的成败与文本/变更清单。 */
    public record ReplayedTool(boolean ok, String text, boolean truncated,
                              Map<String, Object> change, List<Map<String, Object>> changes,
                              List<Map<String, Object>> images) {
    }
    public final Map<String, Object> fileLocks = new ConcurrentHashMap<>();
    public final Set<String> loadedSkills = Collections.synchronizedSet(new LinkedHashSet<>());
    public final Map<String, String> skillToolOwners = new ConcurrentHashMap<>();

    /** 从已恢复的历史回填幂等缓存：历史里已有应答的 tool_call_id 重放时不再执行。 */
    public void rebuildReplayedFromHistory() {
        synchronized (history) {
            for (ChatMessage m : history) {
                if ("tool".equals(m.role) && m.toolUseId != null && !m.toolUseId.isBlank() && m.content != null) {
                    boolean ok = !(m.content.startsWith("失败") || m.content.startsWith("[失败]")
                            || m.content.startsWith("错误"));
                    replayedTools.putIfAbsent(m.toolUseId,
                            new ReplayedTool(ok, m.content, false, null, null, null));
                }
            }
        }
    }

    /** 恢复后标记缺少应答的工具调用（结果未知）：快照与后续请求提示先核实副作用状态。 */
    public void markUnknownToolCalls() {
        unknownToolCalls.clear();
        synchronized (history) {
            Set<String> answered = new LinkedHashSet<>();
            for (ChatMessage m : history) {
                if ("tool".equals(m.role) && m.toolUseId != null && !m.toolUseId.isBlank()) {
                    answered.add(m.toolUseId);
                }
            }
            for (ChatMessage m : history) {
                if (!m.hasToolCalls()) {
                    continue;
                }
                for (var tc : m.toolCalls) {
                    if (tc.id != null && !tc.id.isBlank() && !answered.contains(tc.id)) {
                        unknownToolCalls.add(tc.id);
                    }
                }
            }
        }
    }

    public final AtomicInteger rounds = new AtomicInteger(0);
    /** 本轮开始时的累计轮次：台账按此切分「本轮任务」，跨轮台账本身仍完整保留。 */
    public volatile int turnStartRound = 0;
    public volatile int lastTurnRounds = 0;
    public volatile int lastMaxRounds = 0;
    public volatile String lastStopReason = "completed";
    /** 本轮已改动的文件（path/kind/add/del）：快照与结果事件共用，客户端重启后仍能还原汇总。 */
    public volatile List<Map<String, Object>> turnFiles = List.of();
    public volatile int consecutiveFailures = 0;
    public volatile boolean toolsWithdrawn = false;
    /** 本轮是汇报/状态类指令：只给只读工具且有调用预算。 */
    public volatile boolean reportOnlyTurn = false;
    public volatile int turnToolBudget = -1;
    public volatile String blockedReason = null;
    /** 提问卡限流与打扰度统计：每轮/每会话张数、累计阻塞时长。 */
    public final AtomicInteger turnAskCards = new AtomicInteger(0);
    public final AtomicInteger sessionAskCards = new AtomicInteger(0);
    public final java.util.concurrent.atomic.AtomicLong askWaitMs =
            new java.util.concurrent.atomic.AtomicLong(0);
    /** 用户原话中的硬约束，跨轮重注入系统提示。 */
    public final List<String> pinnedConstraints = Collections.synchronizedList(new ArrayList<>());
    /** 会话焦点：最近读写的文件，供「它/这个文件」指代消解；最多 5 条，最近的在末尾。 */
    public final List<String> focusFiles = Collections.synchronizedList(new ArrayList<>());

    public volatile long promptTokens = 0;
    public volatile long completionTokens = 0;
    public volatile long cacheHitTokens = 0;
    public volatile long cacheMissTokens = 0;
    public volatile long compactionCalls = 0;
    public volatile java.math.BigDecimal cost = java.math.BigDecimal.ZERO;
    public volatile java.math.BigDecimal childCost = java.math.BigDecimal.ZERO;
    /** 累计金额的计价币种；跨币种计费时记 MIXED。历史轨迹未记币种的按单价表 legacy 口径兜底。 */
    public volatile String costCurrency = null;
    /** auto 路由下本轮实际使用的模型，供计价摘要与展示引用；固定模型时与 modelName 相同。 */
    public volatile String lastModelUsed = null;
    /** 分币种自付金额，供 MIXED 会话折算展示；恢复历史会话时按轨迹币种回填。 */
    public volatile java.math.BigDecimal costUsd = java.math.BigDecimal.ZERO;
    public volatile java.math.BigDecimal costCny = java.math.BigDecimal.ZERO;
    public volatile boolean usageMeasured = false;

    public volatile long activeMs = 0;
    private volatile long runningSince = 0;

    public volatile double charToTokenRatio = 0.3;
    public volatile int lastPromptTokens = 0;
    public volatile int lastTotalChars = 0;
    /** 最近一次预算计算时的历史图片数：校准文本系数时从 usage 里扣掉图片折算 token。 */
    public volatile int lastImageCount = 0;

    public volatile String parentId;
    public volatile AgentSession ownerSession;
    public volatile int depth = 0;
    public volatile String subagentType;
    public volatile String teamId;
    public volatile String memberName;
    public final List<String> owns = Collections.synchronizedList(new ArrayList<>());

    public volatile java.math.BigDecimal hardCost = java.math.BigDecimal.ONE.negate();
    public volatile long activeSoftMs = -1;
    public volatile long activeHardMs = -1;
    /** 最近一次整元提醒的整数金额（元），避免同一整数重复提醒。 */
    public volatile int costRemindedYuan = 0;
    public volatile boolean softTimeWarned = false;

    public final Map<String, Object> extra = new ConcurrentHashMap<>();

    public AgentSession(String id, Path workspace, String modelName) {
        this.id = id;
        this.workspace = workspace;
        this.modelName = modelName;
    }

    public AgentSession ownerSession() {
        return ownerSession == null ? this : ownerSession;
    }

    /** 工具、权限、检查点实际作用的根目录：隔离会话落在自己的工作树。 */
    public Path root() {
        return worktreePath == null ? workspace : worktreePath;
    }

    public boolean isolated() {
        return worktreePath != null;
    }

    /** 记录一次文件读写焦点；去重后 cap 5，最近的在末尾。 */
    public void touchFocus(String path) {
        if (path == null || path.isBlank()) {
            return;
        }
        synchronized (focusFiles) {
            focusFiles.remove(path);
            focusFiles.add(path);
            while (focusFiles.size() > 5) {
                focusFiles.remove(0);
            }
        }
    }

    public List<Map<String, Object>> subagentTaskSnapshots() {
        return subagentTasks.values().stream()
                .sorted(java.util.Comparator.comparingLong(SubAgentTask::createdAt))
                .map(SubAgentTask::snapshot).toList();
    }

    /** 同一会话同时只允许一个轮次循环；返回 false 表示当前提交必须入队。 */
    public boolean startLoop() {
        return loopActive.compareAndSet(false, true);
    }

    public void endLoop() {
        loopActive.set(false);
    }

    public boolean loopActive() {
        return loopActive.get();
    }

    public synchronized void enterRunning() {
        state = SessionState.RUNNING;
        if (runningSince == 0) {
            runningSince = System.nanoTime();
        }
    }

    /** 离开 RUNNING：审批等待与 IDLE 不计活跃时长（红线 19）。 */
    public synchronized void leaveRunning(SessionState next) {
        if (runningSince != 0) {
            activeMs += (System.nanoTime() - runningSince) / 1_000_000L;
            runningSince = 0;
        }
        state = next;
    }

    public synchronized long activeMillis() {
        long extraMs = runningSince == 0 ? 0 : (System.nanoTime() - runningSince) / 1_000_000L;
        return activeMs + extraMs;
    }

    public long elapsedMillis() {
        return System.currentTimeMillis() - createdAt;
    }

    public java.math.BigDecimal totalCost() {
        return cost.add(childCost);
    }

    public Object fileLock(String path) {
        return fileLocks.computeIfAbsent(path, k -> new Object());
    }

    /** full 表示上次是否整篇读完；只有整篇读过才能对重复整读回「未变更」。 */
    public record ReadState(long mtime, String hash, boolean full) {
    }

    /** 已读台账条目：内容前缀哈希 + 行数 + 读取轮次，供宿主尾注提示，避免模型凭记忆猜文件现状。 */
    public record ReadLedger(String hash8, int lines, int round, boolean full, long at) {
    }

    public void recordReadLedger(String path, String hash, int lines, boolean full) {
        if (path == null || path.isBlank() || hash == null) {
            return;
        }
        readLedger.put(path, new ReadLedger(hash.length() > 8 ? hash.substring(0, 8) : hash,
                lines, rounds.get(), full, System.currentTimeMillis()));
        if (readLedger.size() > READ_LEDGER_CAP) {
            readLedger.entrySet().stream()
                    .min(java.util.Comparator.comparingLong(e -> e.getValue().at()))
                    .ifPresent(e -> readLedger.remove(e.getKey(), e.getValue()));
        }
    }

    /**
     * 正文被压缩/淘汰后，台账不能再声称「整篇读过」：降级为部分，提示模型重读。
     * path 为 null 表示全部条目（摘要压缩把整段历史都换掉了）。
     */
    public void downgradeReadLedger(String path) {
        if (path == null) {
            readLedger.replaceAll((k, v) -> v.full()
                    ? new ReadLedger(v.hash8(), v.lines(), v.round(), false, v.at()) : v);
            return;
        }
        ReadLedger v = readLedger.get(path);
        if (v != null && v.full()) {
            readLedger.put(path, new ReadLedger(v.hash8(), v.lines(), v.round(), false, v.at()));
        }
    }

    public static final class UserInput {
        public final String id;
        public volatile String text;
        private volatile boolean highPriority;
        /** 图片 dataURL 列表，随本条输入进入模型 wire（多模态）。 */
        private final List<String> images;
        /** 图片落盘后的轻量元数据（url/name），只用于事件回显，不进模型 wire。 */
        private final List<Map<String, Object>> imageMetas;
        /** 系统注入（子代理回执等）而非用户输入：前端不渲染成用户气泡，不计入需求原文档案。 */
        private final boolean internal;

        private UserInput(String id, String text, boolean highPriority, List<String> images,
                          List<Map<String, Object>> imageMetas, boolean internal) {
            this.id = id;
            this.text = text;
            this.highPriority = highPriority;
            this.images = images == null ? List.of() : List.copyOf(images);
            this.imageMetas = imageMetas == null ? List.of() : List.copyOf(imageMetas);
            this.internal = internal;
        }

        public static UserInput queued(String text, boolean highPriority, List<String> images) {
            return queued(text, highPriority, images, List.of());
        }

        public static UserInput queued(String text, boolean highPriority, List<String> images,
                                       List<Map<String, Object>> imageMetas) {
            return new UserInput("q_" + java.util.UUID.randomUUID().toString().substring(0, 8), text,
                    highPriority, images, imageMetas, false);
        }

        public static UserInput receipt(String text) {
            return new UserInput("q_" + java.util.UUID.randomUUID().toString().substring(0, 8), text,
                    true, List.of(), List.of(), true);
        }

        public String id() { return id; }
        public String text() { return text; }
        public boolean highPriority() { return highPriority; }
        public List<String> images() { return images; }
        public List<Map<String, Object>> imageMetas() { return imageMetas; }
        public boolean internal() { return internal; }
    }

    public UserInput updateQueued(String queueId, String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("待发送消息不能为空");
        }
        for (UserInput input : queue) {
            if (input.id().equals(queueId)) {
                input.text = text;
                return input;
            }
        }
        return null;
    }

    public UserInput promoteQueued(String queueId) {
        for (UserInput input : queue) {
            if (input.id().equals(queueId)) {
                input.highPriority = true;
                return input;
            }
        }
        return null;
    }

    public List<Map<String, Object>> queuedMessages() {
        List<Map<String, Object>> items = new ArrayList<>();
        int position = 1;
        for (UserInput input : queue) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", input.id());
            item.put("text", input.text());
            item.put("priority", input.highPriority() ? "HIGH" : "NORMAL");
            item.put("position", position++);
            if (input.internal()) {
                item.put("internal", true);
            }
            items.add(item);
        }
        return items;
    }

    public static class ApprovalRequest {
        public String requestId;
        public volatile AgentSession requestedBy;
        public String tool;
        public Map<String, Object> args = new LinkedHashMap<>();
        public String reason;
        public String detail;
        public long requestedAt = System.currentTimeMillis();
        public long expiresAt;
        public volatile String status = "pending";
        public volatile String scope = "once";
        public volatile String decision;
        public volatile String by;
        public volatile String userReason;
        public final java.util.concurrent.CompletableFuture<Boolean> future =
                new java.util.concurrent.CompletableFuture<>();
    }

    /** 结构化提问：阻塞在 Agent 工具里，客户端作答后 future 带回逐题答案。 */
    public static class QuestionRequest {
        public String requestId;
        public volatile AgentSession requestedBy;
        /** 规范化后的问题列表：[{question, header, multi_select, options:[{label, description}]}]。 */
        public List<Map<String, Object>> questions = List.of();
        public long requestedAt = System.currentTimeMillis();
        public long expiresAt;
        public volatile String status = "pending";
        public volatile String by;
        public volatile List<Map<String, Object>> answers = List.of();
        public volatile String note;
        public final java.util.concurrent.CompletableFuture<List<Map<String, Object>>> future =
                new java.util.concurrent.CompletableFuture<>();
    }

    public static final class SubAgentTask {
        public final String taskId;
        public final String type;
        public final String description;
        public final String workspace;
        public final int depth;
        public final long createdAt = System.currentTimeMillis();
        public volatile long startedAt;
        public volatile long finishedAt;
        public volatile String status = "queued";
        public volatile String activity = "等待可用执行槽位";
        public volatile int round;
        public volatile int maxRounds = 30;
        public volatile String currentTool;
        public volatile String lastTool;
        public volatile int toolCalls;
        public volatile int completedTools;
        public volatile int failedTools;
        public volatile long promptTokens;
        public volatile long completionTokens;
        public volatile String conclusion;
        public volatile String error;
        public volatile List<?> changedFiles = List.of();
        public volatile AgentSession execution;

        public SubAgentTask(String taskId, String type, String description, AgentSession execution) {
            this.taskId = taskId;
            this.type = type;
            this.description = description;
            this.workspace = execution.workspace.toString();
            this.depth = execution.depth;
            this.execution = execution;
        }

        public long createdAt() {
            return createdAt;
        }

        public synchronized void markRunning() {
            if ("queued".equals(status)) {
                status = "running";
                startedAt = System.currentTimeMillis();
                activity = "开始执行";
            }
        }

        public synchronized void requestCancel() {
            if (List.of("completed", "failed", "timeout", "cancelled").contains(status)) {
                return;
            }
            status = "cancelled";
            finishedAt = System.currentTimeMillis();
            activity = "已随父会话中断";
        }

        public synchronized void finish(String status, String conclusion, String error, List<?> changedFiles) {
            if (!List.of("completed", "failed", "timeout", "cancelled").contains(this.status)) {
                this.status = status;
            }
            finishedAt = System.currentTimeMillis();
            this.conclusion = conclusion;
            this.error = error;
            this.changedFiles = changedFiles == null ? List.of() : List.copyOf(changedFiles);
            this.activity = switch (this.status) {
                case "completed" -> "已完成";
                case "failed" -> "执行失败";
                case "timeout" -> "已超时";
                default -> "已取消";
            };
        }

        public synchronized Map<String, Object> snapshot() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("task_id", taskId);
            m.put("type", type);
            m.put("description", description);
            m.put("workspace", workspace);
            m.put("depth", depth);
            m.put("status", status);
            m.put("activity", activity);
            m.put("round", round);
            m.put("max_rounds", maxRounds);
            m.put("current_tool", currentTool);
            m.put("last_tool", lastTool);
            m.put("tool_calls", toolCalls);
            m.put("completed_tools", completedTools);
            m.put("failed_tools", failedTools);
            m.put("prompt_tokens", promptTokens);
            m.put("completion_tokens", completionTokens);
            m.put("conclusion", conclusion);
            m.put("error", error);
            m.put("changed_files", changedFiles);
            m.put("created_at", createdAt);
            m.put("started_at", startedAt);
            m.put("finished_at", finishedAt);
            long end = finishedAt > 0 ? finishedAt : System.currentTimeMillis();
            m.put("elapsed_ms", Math.max(0, end - (startedAt > 0 ? startedAt : createdAt)));
            return m;
        }
    }

    public static class BackgroundTask {
        public String taskId;
        public String command;
        public Path logFile;
        public volatile Process process;
        public volatile String status = "running";
        public volatile Integer exitCode;
        public volatile boolean lost = false;
        public final long startedAt = System.currentTimeMillis();
    }
}