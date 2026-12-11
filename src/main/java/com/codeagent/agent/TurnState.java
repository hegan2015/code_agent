package com.codeagent.agent;

import com.codeagent.distill.DistillStore;
import com.codeagent.permission.PermissionMode;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.builtin.TaskLedger;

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
    final AgentEventListener out;
    final ToolContext ctx;
    final int maxRounds;
    /** 轮次告警线；maxRounds &lt; 3 时为 -1，不告警。 */
    final int roundWarnAt;
    final String turnKind;
    final IntentClassifier.Intent intent;
    final boolean readOnlyTurn;
    final boolean workTurn;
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
    int lastProgressRev;
    int noProgressRounds = 0;
    boolean noProgressWarned = false;
    int droppedAtStart;
    boolean dropWarned = false;
    boolean locateHinted = false;
    boolean analyzeHinted = false;
    final Map<String, Integer> repeatCounts = new HashMap<>();
    final Set<String> repeatWarned = new HashSet<>();
    final Map<String, Integer> failureCounts = new HashMap<>();
    final Set<String> failureWarned = new HashSet<>();
    int permissionDeniedStreak = 0;
    boolean dirtySinceVerify = false;
    boolean verifyNudged = false;
    int autoVerifyRuns = 0;
    String lastAutoVerifySig = null;
    final Set<String> droppedSeen = new HashSet<>();
    int replanNudges = 0;

    /** 本轮工具结果分析结论：进度分析与收敛增强两个阶段共用。 */
    boolean ledgerProgress = false;
    boolean fileProgress = false;
    boolean verifyProgress = false;
    boolean anyOkThisRound = false;

    final List<Map<String, Object>> turnDone = new ArrayList<>();
    final List<Map<String, Object>> turnFailed = new ArrayList<>();
    final LinkedHashMap<String, Map<String, Object>> turnFiles = new LinkedHashMap<>();
    final List<DistillStore.Observed> toolLog = new ArrayList<>();

    TurnState(AgentSession s, String userText, AgentEventListener out, int defaultMaxRounds) {
        this.s = s;
        this.userText = userText;
        this.out = out;
        this.ctx = new ToolContext(s, s.root(), s.additionalDirectories);
        this.maxRounds = s.extra.get("max_rounds") instanceof Number n ? n.intValue() : defaultMaxRounds;
        this.roundWarnAt = maxRounds >= 3 ? maxRounds * 7 / 10 : -1;
        this.turnKind = AgentLoop.classifyTurn(userText);
        this.intent = IntentClassifier.classify(userText);
        this.readOnlyTurn = s.mode == PermissionMode.READ_ONLY || s.mode == PermissionMode.PLAN;
        this.workTurn = !isReportOnly(intent) && !"commit".equals(turnKind);
        this.ledgerRevAtStart = TaskLedger.load(s.workspace, s.id).rev();
        this.lastProgressRev = ledgerRevAtStart;
        this.droppedAtStart = AgentLoop.countDropped(s);
        this.turnStartActiveMs = s.activeMillis();
        this.constraintsBefore = List.copyOf(s.pinnedConstraints);
        this.startPrompt = s.promptTokens;
        this.startCompletion = s.completionTokens;
        this.startHit = s.cacheHitTokens;
        this.startMiss = s.cacheMissTokens;
    }

    static boolean isReportOnly(IntentClassifier.Intent intent) {
        return intent == IntentClassifier.Intent.REPORT || intent == IntentClassifier.Intent.ANALYZE;
    }
}
