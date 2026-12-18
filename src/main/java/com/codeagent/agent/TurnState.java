package com.codeagent.agent;

import com.codeagent.distill.DistillStore;
import com.codeagent.permission.PermissionMode;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.builtin.TaskLedger;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一个用户轮次的全部运行时状态。
 * 之前这些字段散落在 run() 的 700 行里，任何一段逻辑都要靠上下文猜变量含义；
 * 现在按「构造后不变」与「循环内可变」分组，让每个阶段方法只读自己需要的字段。
 */
final class TurnState {

    // —— 构造后不变 ——
    final AgentSession s;
    final String userText;
    /** 本条用户输入携带的图片 dataURL（多模态），随用户消息进 wire。 */
    final List<String> images;
    /** 系统注入（子代理回执等）开轮：不回显为用户气泡、不入需求原文档案。 */
    final boolean internal;
    final AgentEventListener out;
    final ToolContext ctx;
    final int maxRounds;
    /** 轮次告警线；maxRounds &lt; 3 时为 -1，不告警。 */
    final int roundWarnAt;
    final String turnKind;
    /** 宿主抢占的显式命令（提交/汇报）；其余语义由模型 TurnPlan 自述。 */
    final TurnPlan.Kind latchKind;
    final boolean readOnlyTurn;
    final int ledgerRevAtStart;
    final long turnStartActiveMs;
    final List<String> constraintsBefore;
    final long startPrompt;
    final long startCompletion;
    final long startHit;
    final long startMiss;

    // —— 循环内可变 ——
    int turnRounds = 0;
    boolean roundWarned = false;
    StopReason reason = StopReason.completed;
    String finalText = "";
    boolean gateHeld = false;
    int unfinishedNudges = 0;
    boolean usedToolsThisTurn = false;
    int emptyRetries = 0;
    final Set<String> modelsUsed = new LinkedHashSet<>();
    String pollutionBefore = null;
    int toolCallsThisTurn = 0;
    /** 本轮检索类调用（SemanticSearch/Grep/Glob/SymbolSearch）累计，用于重检索不派子代理的提示。 */
    int searchCallsThisTurn = 0;
    int lastProgressRev;
    /** 本轮台账快照：每轮工具结果落地后同步一次，避免轮内反复 load。 */
    private TaskLedger.Ledger ledger;
    int noProgressRounds = 0;
    /** 连续「只有新证据、没有硬进展」的轮数：施工轮据此取消取证宽限。 */
    int evidenceOnlyRounds = 0;
    boolean noProgressWarned = false;
    int droppedAtStart;
    boolean dropWarned = false;
    final Map<String, Integer> repeatCounts = new HashMap<>();
    final Set<String> repeatWarned = new HashSet<>();
    final Map<String, Integer> failureCounts = new HashMap<>();
    final Set<String> failureWarned = new HashSet<>();
    int permissionDeniedStreak = 0;
    boolean dirtySinceVerify = false;
    boolean verifyNudged = false;
    /** 引用纠正每轮只给一次机会。 */
    boolean citationNudged = false;
    int autoVerifyRuns = 0;
    String lastAutoVerifySig = null;
    final Set<String> droppedSeen = new HashSet<>();
    int replanNudges = 0;
    /** 重检索委派提示次数：每轮重新计数，5 次提示、12 次升级要求。 */
    int heavySearchNudges = 0;
    /** 已交给蒸馏观察的 toolLog 前缀长度：压缩前增量沉淀，避免重复全量观察。 */
    int distillObserved = 0;
    /** 首轮冻结的工具表：轮内保持字节级稳定，避免打断服务端前缀缓存。 */
    List<Map<String, Object>> frozenSchemas;
    /** 冻结时的轮类型：意图变化才允许换表。 */
    TurnPlan.Kind frozenKind;
    /** 单轮软预算基线与会话内状态：软预算只提示（turnStopTools=true 时才摘工具）。 */
    BigDecimal turnStartCost = BigDecimal.ZERO;
    boolean turnSoftHalfWarned = false;
    boolean turnSoftFullWarned = false;
    boolean turnSoftConverged = false;
    /** 同一验证失败签名的连续轮数：连续失败触发计费止损。 */
    String lastVerifyFailSig;
    int verifyFailStreak = 0;
    /** 已注入过根因归类提示的验证失败签名：同一签名每轮只提示一次。 */
    final Set<String> verifyTriageInjected = new HashSet<>();
    /** 已注入过历史失败模式提示的失败签名。 */
    final Set<String> failureMemoryInjected = new HashSet<>();
    /** 收尾自审每轮只审一次：注入修正提示后不再重复打断。 */
    boolean selfReviewed = false;
    /** 长段落排版纠正每轮只做一次。 */
    boolean formatNudged = false;
    /** 本轮是否取得过验证通过证据（Bash 验收命令 / VerifyItem / 自动验证）。 */
    boolean verificationSeen = false;
    /** 计划质量评审每轮只做一次。 */
    boolean planReviewDone = false;
    boolean planReviewInjected = false;
    /** 验证连续失败时第二意见只尝试一次，仍失败就按原逻辑止损。 */
    boolean verifySecondOpinionTried = false;
    /** 最近一次验证命令与失败归类信息：供收尾回滚建议与经验沉淀复用。 */
    String lastVerifyCommand = null;
    String verifyFailKind = null;
    String lastVerifyFailSummary = null;
    String verifyFailHint = null;
    /** 上一轮实际调用的模型：用于在 model_usage 里标注本轮是否发生模型切换。 */
    String lastCalledModel;

    /** 本轮工具结果分析结论：进度分析与收敛增强两个阶段共用。 */
    boolean ledgerProgress = false;
    boolean fileProgress = false;
    boolean verifyProgress = false;
    /** 首次取得的工具证据（新文件/新命令/新探针），只读轮据此判断「还在推进」而不是按次数收口。 */
    boolean evidenceProgress = false;
    boolean anyOkThisRound = false;

    final List<Map<String, Object>> turnDone = new ArrayList<>();
    final List<Map<String, Object>> turnFailed = new ArrayList<>();
    final LinkedHashMap<String, Map<String, Object>> turnFiles = new LinkedHashMap<>();
    final List<DistillStore.Observed> toolLog = new ArrayList<>();

    TurnState(AgentSession s, String userText, AgentEventListener out, int defaultMaxRounds) {
        this(s, userText, List.of(), out, defaultMaxRounds);
    }

    TurnState(AgentSession s, String userText, List<String> images, AgentEventListener out, int defaultMaxRounds) {
        this(s, userText, images, out, defaultMaxRounds, false);
    }

    TurnState(AgentSession s, String userText, List<String> images, AgentEventListener out, int defaultMaxRounds,
              boolean internal) {
        this.s = s;
        this.userText = userText;
        this.images = images == null ? List.of() : List.copyOf(images);
        this.internal = internal;
        this.out = out;
        this.ctx = new ToolContext(s, s.root(), s.additionalDirectories);
        this.maxRounds = s.extra.get("max_rounds") instanceof Number n ? n.intValue() : defaultMaxRounds;
        this.roundWarnAt = maxRounds >= 3 ? maxRounds * 7 / 10 : -1;
        this.turnKind = AgentLoop.classifyTurn(userText);
        this.latchKind = TurnPlan.latch(userText);
        this.readOnlyTurn = s.mode == PermissionMode.READ_ONLY || s.mode == PermissionMode.PLAN;
        this.ledger = TaskLedger.load(s.workspace, s.id);
        this.ledgerRevAtStart = ledger.rev();
        this.lastProgressRev = ledgerRevAtStart;
        this.droppedAtStart = AgentLoop.countDropped(ledger);
        this.turnStartActiveMs = s.activeMillis();
        this.constraintsBefore = List.copyOf(s.pinnedConstraints);
        this.startPrompt = s.promptTokens;
        this.startCompletion = s.completionTokens;
        this.startHit = s.cacheHitTokens;
        this.startMiss = s.cacheMissTokens;
    }

    TaskLedger.Ledger ledger() {
        return ledger;
    }

    /** 按落盘状态刷新本轮台账快照；返回最新 rev。 */
    int syncLedger() {
        ledger = TaskLedger.load(s.workspace, s.id);
        return ledger.rev();
    }

    /** 当前生效计划：模型自述优先，未声明时用宿主抢占。 */
    TurnPlan.Kind effectiveKind() {
        TurnPlan.Kind declared = TurnPlan.declared(s);
        return declared != null ? declared : latchKind;
    }

    /** 汇报/分析轮不走施工闸门；提交轮同样按收尾处理。 */
    boolean workTurn() {
        return !TurnPlan.reportOnly(effectiveKind()) && !"commit".equals(turnKind);
    }
}
