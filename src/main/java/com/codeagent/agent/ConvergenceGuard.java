package com.codeagent.agent;

import com.codeagent.build.BuildOutputParser;
import com.codeagent.build.FailureTriage;
import com.codeagent.error.ErrorCode;
import com.codeagent.index.TestMap;
import com.codeagent.llm.ChatMessage;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.llm.ToolCall;
import com.codeagent.permission.PermissionMode;
import com.codeagent.tool.ToolResult;
import com.codeagent.tool.builtin.TaskLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * 收敛与止损闸门：工具预算、时长时间上限、台账放弃、验证连败、重复调用、
 * 权限连拒、写后验证提示、依赖重规划与计划质量评审。
 */
final class ConvergenceGuard {

    private static final Logger log = LoggerFactory.getLogger(ConvergenceGuard.class);

    private final SessionEventBus bus;
    private final ModelSelector modelSelector;
    private final AutoVerifier autoVerifier;
    private final Supplier<FailureMemory> failureMemory;
    private final BiConsumer<TurnState, String> blocker;

    ConvergenceGuard(SessionEventBus bus, ModelSelector modelSelector, AutoVerifier autoVerifier,
                     Supplier<FailureMemory> failureMemory, BiConsumer<TurnState, String> blocker) {
        this.bus = bus;
        this.modelSelector = modelSelector;
        this.autoVerifier = autoVerifier;
        this.failureMemory = failureMemory;
        this.blocker = blocker;
    }

    /** 计划预算：达到本轮工具调用上限即摘工具收敛。 */
    void applyToolBudgetLimit(TurnState t) {
        AgentSession s = t.s;
        if (s.turnToolBudget <= 0 || t.toolCallsThisTurn < s.turnToolBudget || s.toolsWithdrawn) {
            return;
        }
        s.toolsWithdrawn = true;
        TurnPlan.Kind kind = t.effectiveKind();
        boolean reportClosing = TurnPlan.closingAsReport(kind);
        error(t, ErrorCode.E_LOOP_WARN, "本轮已用 " + t.toolCallsThisTurn + " 次工具，达到"
                + TurnPlan.label(kind) + "预算 " + s.turnToolBudget + "，已摘工具收敛");
        String closing = kind == TurnPlan.Kind.ANALYZE
                ? SystemPrompts.ANALYZE_CONVERGE : SystemPrompts.REPORT_CONVERGE;
        s.history.add(ChatMessage.user(reportClosing ? closing : SystemPrompts.CONVERGE));
        t.reason = reportClosing ? StopReason.completed : StopReason.unfinished;
    }

    /** 单轮活跃时长上限：超限强制收敛，遗留项留到下一轮。 */
    void applyTimeCap(TurnState t) {
        AgentSession s = t.s;
        long turnCap = s.extra.get("max_turn_active_ms") instanceof Number tn
                ? tn.longValue() : AgentLoop.TURN_ACTIVE_CAP_MS;
        if (!t.workTurn() || s.toolsWithdrawn || s.activeMillis() - t.turnStartActiveMs < turnCap) {
            return;
        }
        s.toolsWithdrawn = true;
        error(t, ErrorCode.E_TIME_BUDGET_EXCEEDED, "本轮活跃时长已超 " + (turnCap / 60_000)
                + " 分钟，已摘工具强制收敛；遗留项可下一轮继续");
        s.history.add(ChatMessage.user(SystemPrompts.CONVERGE));
        t.reason = StopReason.time_exceeded;
    }

    /** 本轮连续放弃台账任务 → 止损；全局放弃过多 → 提醒一次。返回 true 表示已止损（应 continue）。 */
    boolean checkDroppedTasks(TurnState t) {
        AgentSession s = t.s;
        int droppedNow = AgentLoop.countDropped(t.ledger());
        if (t.workTurn() && !s.toolsWithdrawn && droppedNow - t.droppedAtStart >= 2) {
            blocker.accept(t, "本轮连续放弃 " + (droppedNow - t.droppedAtStart) + " 项台账任务");
            return true;
        }
        if (t.workTurn() && !t.dropWarned && droppedNow >= 2) {
            t.dropWarned = true;
            error(t, ErrorCode.E_LOOP_WARN, "台账已放弃 " + droppedNow
                    + " 项：如属主线，请停止并输出阻塞卡，把决定权交还用户");
        }
        return false;
    }

    /**
     * 收敛增强：焦点指代、重复调用、权限连拒、写后验证、依赖重规划。
     * 任一止损条件命中返回 true（应 continue），否则继续走轮末的转向消息与资源闸门。
     */
    boolean convergenceGuard(TurnState t, ChatMessage assistant, List<ToolResult> results) {
        AgentSession s = t.s;
        AgentLoop.updateFocus(s, assistant.toolCalls, results);
        boolean permDenied = false;
        boolean verifiedNow = t.verifyProgress;
        boolean verifyFailedNow = false;
        String verifyFailSig = null;
        String verifyFailCmd = null;
        String verifyOkCmd = null;
        String verifyFailSummary = null;
        FailureTriage.Result verifyTriage = null;
        for (int i = 0; i < assistant.toolCalls.size(); i++) {
            ToolCall c = assistant.toolCalls.get(i);
            ToolResult r = results.get(i);
            if (!r.ok && AgentLoop.isPermissionDenial(r.text)) {
                permDenied = true;
            }
            if (r.ok && "Bash".equals(c.name) && AgentLoop.isVerificationRun(s, t, c.arguments, r.text)) {
                verifiedNow = true;
                verifyOkCmd = c.arguments != null && c.arguments.get("command") instanceof String cs
                        ? cs : null;
            }
            if (!r.ok && "Bash".equals(c.name) && AgentLoop.isVerificationRun(s, t, c.arguments, r.text)) {
                verifyFailedNow = true;
                String outSig = BuildOutputParser.signature(c.name, r.text);
                String cmd = c.arguments != null && c.arguments.get("command") instanceof String cs ? cs : c.name;
                verifyFailSig = cmd.strip() + "|" + (outSig == null
                        ? String.valueOf(r.text == null ? "" : r.text.hashCode()) : outSig);
                verifyFailCmd = cmd;
                verifyFailSummary = BuildOutputParser.summary(r.text);
                verifyTriage = FailureTriage.classify(cmd, r.text);
            }
        }
        if (verifiedNow) {
            t.lastVerifyFailSig = null;
            t.verifyFailStreak = 0;
            t.verificationSeen = true;
            if (verifyOkCmd != null && !verifyOkCmd.isBlank()) {
                t.lastVerifyCommand = verifyOkCmd.strip();
            } else if (t.verifyFailKind != null) {
                // 仅 VerifyItem 通过但拿不到具体命令时，避免沿用上一轮失败命令
                t.lastVerifyCommand = null;
            }
            t.verifyFailKind = null;
            t.lastVerifyFailSummary = null;
            t.verifyFailHint = null;
        } else if (verifyFailedNow && t.workTurn() && !s.toolsWithdrawn) {
            if (verifyFailCmd != null && !verifyFailCmd.isBlank()) {
                t.lastVerifyCommand = verifyFailCmd.strip();
            }
            if (verifyTriage != null) {
                t.verifyFailKind = verifyTriage.kind();
                t.verifyFailHint = verifyTriage.hint();
            }
            if (verifyFailSummary != null) {
                t.lastVerifyFailSummary = verifyFailSummary;
            }
            if (verifyFailSig != null && t.verifyTriageInjected.add(verifyFailSig)) {
                s.history.add(ChatMessage.user(SystemPrompts.verifyTriageHint(verifyFailCmd, verifyTriage)));
                Map<String, Object> tp = new LinkedHashMap<>();
                tp.put("round", t.turnRounds);
                tp.put("kind", verifyTriage == null ? "other" : verifyTriage.kind());
                tp.put("command", verifyFailCmd == null ? "" : verifyFailCmd);
                tp.put("signature", verifyFailSig);
                bus.emit(s.id, "verify_triage", tp);
            }
            if (verifyFailSig != null && verifyFailSig.equals(t.lastVerifyFailSig)) {
                t.verifyFailStreak++;
            } else {
                t.lastVerifyFailSig = verifyFailSig;
                t.verifyFailStreak = 1;
            }
            if (t.verifyFailStreak >= 2) {
                if (ModelCatalog.AUTO.equals(s.modelName) && !t.verifySecondOpinionTried) {
                    t.verifySecondOpinionTried = true;
                    s.extra.put("second_opinion_pending", "验证连续失败");
                    s.history.add(ChatMessage.user(SystemPrompts.secondOpinionHint(
                            "验证连续失败", verifyTriage, verifyFailCmd)));
                    Map<String, Object> sp = new LinkedHashMap<>();
                    sp.put("round", t.turnRounds);
                    sp.put("reason", "verify_failed");
                    sp.put("streak", t.verifyFailStreak);
                    sp.put("command", verifyFailCmd == null ? "" : verifyFailCmd);
                    sp.put("signature", String.valueOf(t.lastVerifyFailSig));
                    if (verifyTriage != null) {
                        sp.put("kind", verifyTriage.kind());
                        sp.put("hint", verifyTriage.hint());
                    }
                    bus.emit(s.id, "second_opinion_request", sp);
                    return true;
                }
                s.history.add(ChatMessage.user(SystemPrompts.verifyStreakStop(verifyTriage)));
                Map<String, Object> sp = new LinkedHashMap<>();
                sp.put("round", t.turnRounds);
                sp.put("streak", t.verifyFailStreak);
                sp.put("signature", String.valueOf(t.lastVerifyFailSig));
                if (verifyTriage != null) {
                    sp.put("kind", verifyTriage.kind());
                    sp.put("hint", verifyTriage.hint());
                }
                bus.emit(s.id, "verify_streak", sp);
                blocker.accept(t, "同一验证连续 " + t.verifyFailStreak + " 轮失败且失败签名一致，已暂停施工避免重复计费");
                return true;
            }
        }
        t.permissionDeniedStreak = t.anyOkThisRound ? 0 : (permDenied ? t.permissionDeniedStreak + 1 : 0);
        if (t.fileProgress || t.ledgerProgress || verifiedNow) {
            t.repeatCounts.clear();
            t.repeatWarned.clear();
            t.failureCounts.clear();
            t.failureWarned.clear();
        }
        if (t.fileProgress && !verifiedNow) {
            t.dirtySinceVerify = true;
        }
        if (verifiedNow) {
            t.dirtySinceVerify = false;
            s.extra.remove("verify_failed_turn");
        }
        FailureMemory failureMemory = this.failureMemory.get();
        if (t.workTurn() && !s.toolsWithdrawn) {
            String warnTool = null;
            String warnSummary = null;
            String memoryHint = null;
            String memorySig = null;
            for (int i = 0; i < assistant.toolCalls.size(); i++) {
                ToolResult r = results.get(i);
                if (r.ok) {
                    continue;
                }
                ToolCall c = assistant.toolCalls.get(i);
                String sig = BuildOutputParser.signature(c.name, r.text);
                if (sig == null) {
                    continue;
                }
                if ("Bash".equals(c.name) && failureMemory != null) {
                    String cmd = c.arguments != null && c.arguments.get("command") instanceof String cs ? cs : "";
                    String kind = FailureTriage.classify(cmd, r.text).kind();
                    FailureMemory.Advice advice = failureMemory.recordAndLookup(
                            s.workspace.toString(), cmd, sig, kind, BuildOutputParser.summary(r.text));
                    if (advice != null && advice.priorCount() > 0 && memoryHint == null
                            && t.failureMemoryInjected.add(sig)) {
                        memoryHint = SystemPrompts.failureMemoryHint(advice);
                        memorySig = sig;
                    }
                }
                int n = t.failureCounts.merge(sig, 1, Integer::sum);
                if (n == 2 && t.failureWarned.add(sig)) {
                    warnTool = c.name;
                    warnSummary = BuildOutputParser.summary(r.text);
                }
            }
            if (warnTool != null) {
                s.history.add(ChatMessage.user(SystemPrompts.failureHint(warnTool, warnSummary)));
                bus.emit(s.id, "failure_hint", Map.of("tool", warnTool, "round", t.turnRounds));
            }
            if (memoryHint != null) {
                s.history.add(ChatMessage.user(memoryHint));
                Map<String, Object> mp = new LinkedHashMap<>();
                mp.put("round", t.turnRounds);
                mp.put("signature", memorySig);
                bus.emit(s.id, "failure_memory", mp);
            }
        }
        if (t.workTurn() && !s.toolsWithdrawn) {
            String repeatedTool = null;
            for (ToolCall c : assistant.toolCalls) {
                String key = AgentLoop.fingerprint(c);
                int n = t.repeatCounts.merge(key, 1, Integer::sum);
                if (n == 2 && t.repeatWarned.add(key)) {
                    s.history.add(ChatMessage.user(SystemPrompts.repeatHint(c.name)));
                    bus.emit(s.id, "repeat_hint", Map.of("tool", c.name, "round", t.turnRounds));
                }
                if (n >= 3) {
                    repeatedTool = c.name;
                }
            }
            if (repeatedTool != null) {
                blocker.accept(t, "同一工具同参数已重复调用 3 次且状态没有变化（"
                        + repeatedTool + "），换方案或交给用户决定");
                return true;
            }
        }
        if (t.workTurn() && !s.toolsWithdrawn && t.permissionDeniedStreak >= 2) {
            blocker.accept(t, "权限链连续两轮拒绝本次操作，不要换写法绕行；请说明被拒原因并交还用户决定");
            return true;
        }
        if (t.workTurn() && !s.toolsWithdrawn && t.dirtySinceVerify) {
            String command = TestMap.verifyCommand(s.workspace,
                    AgentLoop.changedPaths(List.copyOf(t.turnFiles.values())));
            boolean auto = AutoVerifier.autoVerifyEnabled() && s.mode == PermissionMode.AUTO
                    && command != null && !command.isBlank();
            String sig = command + "|" + AutoVerifier.verifySignature(s.workspace, List.copyOf(t.turnFiles.values()));
            // 首轮必发提示；自动验证失败后，仅当文件自上次失败又被改过才重跑（上限 3 次）
            boolean due = !t.verifyNudged || (auto && t.autoVerifyRuns < AgentLoop.AUTO_VERIFY_MAX_RUNS
                    && !sig.equals(t.lastAutoVerifySig));
            if (due) {
                t.verifyNudged = true;
                Boolean passed = auto ? autoVerifier.autoVerify(s, t.ctx, t.out, t.turnRounds, command) : null;
                if (passed == null) {
                    if (!auto) {
                        s.history.add(ChatMessage.user(SystemPrompts.verifyHint(command)));
                        bus.emit(s.id, "verify_nudge", Map.of("round", t.turnRounds));
                    }
                } else {
                    t.autoVerifyRuns++;
                    t.lastAutoVerifySig = sig;
                    t.dirtySinceVerify = !passed;
                    t.lastVerifyCommand = command;
                    if (passed) {
                        t.verificationSeen = true;
                        t.verifyFailKind = null;
                        t.lastVerifyFailSummary = null;
                        t.verifyFailHint = null;
                    } else {
                        if (t.verifyFailKind == null || t.verifyFailKind.isBlank()) {
                            t.verifyFailKind = "验证未通过";
                        }
                        bus.emit(s.id, "verify_retry", Map.of("round", t.turnRounds,
                                "attempt", t.autoVerifyRuns, "max", AgentLoop.AUTO_VERIFY_MAX_RUNS));
                    }
                }
            }
        }
        if (t.workTurn() && t.ledgerProgress && t.replanNudges < 2) {
            List<Map<String, Object>> tasksNow = t.ledger().tasks();
            Set<String> droppedNowIds = new HashSet<>();
            for (Map<String, Object> task : tasksNow) {
                if ("dropped".equals(String.valueOf(task.get("status")))) {
                    droppedNowIds.add(String.valueOf(task.get("id")));
                }
            }
            droppedNowIds.removeAll(t.droppedSeen);
            t.droppedSeen.addAll(droppedNowIds);
            List<String> dependents = TaskLedger.dependents(tasksNow, droppedNowIds);
            if (!droppedNowIds.isEmpty() && !dependents.isEmpty()) {
                t.replanNudges++;
                s.history.add(ChatMessage.user(SystemPrompts.replanHint(dependents)));
                bus.emit(s.id, "replan_hint", Map.of("round", t.turnRounds, "dependents", dependents.size()));
            }
        }
        if (t.workTurn() && !s.toolsWithdrawn && !t.planReviewDone) {
            TaskLedger.Ledger ledgerNow = t.ledger();
            if (!ledgerNow.tasks().isEmpty()) {
                t.planReviewDone = true;
                boolean hasOpen = ledgerNow.tasks().stream().anyMatch(task -> {
                    String st = String.valueOf(task.get("status"));
                    return "pending".equals(st) || "in_progress".equals(st);
                });
                if (hasOpen) {
                    String planText = String.valueOf(s.extra.getOrDefault(TurnPlan.GOAL, ""));
                    List<String> issues = PlanReviewer.review(ledgerNow.tasks(), planText);
                    if (!issues.isEmpty()) {
                        t.planReviewInjected = true;
                        s.history.add(ChatMessage.user(SystemPrompts.planReviewHint(issues)));
                        Map<String, Object> pv = new LinkedHashMap<>();
                        pv.put("round", t.turnRounds);
                        pv.put("issues", issues);
                        bus.emit(s.id, "plan_review", pv);
                    }
                }
            }
        }
        return false;
    }

    private static void error(TurnState t, ErrorCode code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code.name());
        m.put("message", message);
        m.put("recoverable", code.recoverable());
        t.out.onEvent("error", m);
    }
}
