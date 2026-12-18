package com.codeagent.agent;

import com.codeagent.checkpoint.CheckpointService;
import com.codeagent.config.AppProps;
import com.codeagent.context.CostAccountant;
import com.codeagent.distill.DistillStore;
import com.codeagent.hook.HookBus;
import com.codeagent.hook.HookEvent;
import com.codeagent.memory.MemoryService;
import com.codeagent.tool.builtin.Evidence;
import com.codeagent.tool.builtin.TaskLedger;
import com.codeagent.tool.builtin.TodoListTool;
import com.codeagent.util.Money;
import java.math.BigDecimal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** 轮次收尾：状态迁移、结果载荷组装、回滚建议与轮末产物（记忆/蒸馏/未完成清单）。 */
final class TurnFinalizer {

    private static final Logger log = LoggerFactory.getLogger(TurnFinalizer.class);

    private final WorkspaceWriteGate writeGate;
    private final HookBus hooks;
    private final SessionEventBus bus;
    private final CitationVerifier citationVerifier;
    private final CostAccountant cost;
    private final MemoryService memory;
    private final AppProps props;
    private final DistillStore distill;
    private final Supplier<CheckpointService> checkpoints;

    TurnFinalizer(WorkspaceWriteGate writeGate, HookBus hooks, SessionEventBus bus,
                  CitationVerifier citationVerifier, CostAccountant cost, MemoryService memory,
                  AppProps props, DistillStore distill, Supplier<CheckpointService> checkpoints) {
        this.writeGate = writeGate;
        this.hooks = hooks;
        this.bus = bus;
        this.citationVerifier = citationVerifier;
        this.cost = cost;
        this.memory = memory;
        this.props = props;
        this.distill = distill;
        this.checkpoints = checkpoints;
    }

    void finishTurn(TurnState t) {
        AgentSession s = t.s;
        if (t.gateHeld) {
            writeGate.release(s);
        }
        s.lastTurnRounds = t.turnRounds;
        s.lastMaxRounds = t.maxRounds;
        s.lastStopReason = t.reason.name();
        hooks.fire(HookEvent.STOP, s, Map.of("stop_reason", t.reason.name(), "rounds", t.turnRounds));
        SessionState next = t.reason == StopReason.error || t.reason == StopReason.breaker
                ? SessionState.FAILED : SessionState.IDLE;
        s.leaveRunning(next);
        bus.emit(s.id, "phase", Map.of("state", next.name()));

        t.syncLedger();
        TaskLedger.Ledger finalLedger = t.ledger();
        // 收尾台账行由宿主生成并追加到正文：不经过模型，无法被「总结掉」
        String ledgerReport = TaskLedger.reportLine(finalLedger);
        if (!ledgerReport.isEmpty()) {
            t.finalText = t.finalText == null || t.finalText.isBlank()
                    ? ledgerReport : t.finalText + "\n\n" + ledgerReport;
        }
        if (t.reason == StopReason.blocked) {
            String why = s.blockedReason == null ? "需要用户决定" : s.blockedReason;
            t.finalText = (t.finalText == null || t.finalText.isBlank() ? "" : t.finalText + "\n\n")
                    + "⛔ 已暂停施工：" + why + "。处理后回复「继续」即可接着做。";
        }

        Map<String, Object> citations = citationVerifier.summary(s, t.finalText);
        Map<String, Object> rp = buildResultPayload(t, finalLedger, ledgerReport, citations);
        bus.emit(s.id, "result", rp);
        if (next == SessionState.FAILED) {
            s.leaveRunning(SessionState.IDLE);
            bus.emit(s.id, "phase", Map.of("state", SessionState.IDLE.name()));
        }
    }

    private Map<String, Object> buildResultPayload(TurnState t, TaskLedger.Ledger finalLedger,
                                                   String ledgerReport, Map<String, Object> citations) {
        AgentSession s = t.s;
        Map<String, Object> rp = new LinkedHashMap<>();
        rp.put("status", t.reason.status().name());
        rp.put("stop_reason", t.reason.name());
        rp.put("rounds", s.rounds.get());
        rp.put("turn_rounds", t.turnRounds);
        rp.put("prompt_tokens", s.promptTokens - t.startPrompt);
        rp.put("completion_tokens", s.completionTokens - t.startCompletion);
        rp.put("cache_hit_tokens", s.cacheHitTokens - t.startHit);
        rp.put("cache_miss_tokens", s.cacheMissTokens - t.startMiss);
        rp.put("cost_total", s.totalCost());
        if (s.costCurrency != null) {
            rp.put("currency", s.costCurrency);
        }
        BigDecimal turnCost = cost.gateAmount(s).subtract(t.turnStartCost);
        rp.put("turn_cost", Money.round(
                turnCost.signum() < 0 ? Money.ZERO : turnCost, 6));
        rp.put("turn_tokens", Math.max(0, (s.promptTokens - t.startPrompt) + (s.completionTokens - t.startCompletion)));
        if (t.turnSoftHalfWarned || t.turnSoftFullWarned) {
            Map<String, Object> soft = new LinkedHashMap<>();
            soft.put("half_warned", t.turnSoftHalfWarned);
            soft.put("full_warned", t.turnSoftFullWarned);
            soft.put("tools_withdrawn", t.turnSoftConverged);
            rp.put("turn_soft_budget", soft);
        }
        rp.put("active_ms", s.activeMillis());
        log.info("turn end session={} status={} stop={} turn_rounds={} rounds={} prompt_tokens={}"
                        + " completion_tokens={} cache_hit={} cache_miss={} cost={} active_ms={}",
                s.id, t.reason.status().name(), t.reason.name(), t.turnRounds, s.rounds.get(),
                s.promptTokens - t.startPrompt, s.completionTokens - t.startCompletion,
                s.cacheHitTokens - t.startHit, s.cacheMissTokens - t.startMiss,
                s.totalCost(), s.activeMillis());
        maybeAttachRollback(t, rp);
        rp.put("final_text", t.finalText);
        rp.put("citations", citations);
        if (!((List<?>) citations.get("missing")).isEmpty()) {
            bus.emit(s.id, "citation_warning", Map.of("missing", citations.get("missing")));
        }
        rp.put("turn_kind", t.turnKind);
        rp.put("intent", t.effectiveKind().name());
        rp.put("tool_calls", t.toolCallsThisTurn);
        rp.put("tool_budget", s.turnToolBudget);
        Map<String, Object> confirm = new LinkedHashMap<>();
        confirm.put("question_cards", s.sessionAskCards.get());
        confirm.put("spec_cards", AgentLoop.intExtra(s, "spec_cards_asked"));
        confirm.put("plan_cards", AgentLoop.planCardShown(s, t.effectiveKind(), t.finalText) ? 1 : 0);
        confirm.put("wait_ms", s.askWaitMs.get());
        rp.put("confirm", confirm);
        if (t.reason == StopReason.blocked) {
            rp.put("blocked", true);
            rp.put("blocked_reason", s.blockedReason == null ? "需要用户决定" : s.blockedReason);
        }
        Map<String, Object> ledgerPayload = new LinkedHashMap<>();
        ledgerPayload.put("rev", finalLedger.rev());
        ledgerPayload.put("tasks", finalLedger.tasks());
        ledgerPayload.put("report", ledgerReport);
        rp.put("ledger", ledgerPayload);
        rp.put("changed_files", new ArrayList<>(t.turnFiles.values()));
        rp.put("models_used", new ArrayList<>(t.modelsUsed));
        if (s.lastModelUsed != null) {
            rp.put("model_used", s.lastModelUsed);
        }
        Object autoReason = s.extra.get("auto_reason");
        if (autoReason != null) {
            rp.put("model_reason", autoReason);
        }
        rp.put("empty_retries", t.emptyRetries);
        Map<String, Object> verify = verifySummary(s, finalLedger);
        rp.put("verify", verify);
        String stage = deriveStage(t.reason, verify);
        rp.put("stage", stage);
        bus.emit(s.id, "stage", Map.of("stage", stage, "round", t.turnRounds));
        applyEndArtifacts(t, rp, finalLedger);
        return rp;
    }

    /** 失败回滚建议：只给可执行恢复命令/检查点提示，绝不自动执行破坏性回退。 */
    private void maybeAttachRollback(TurnState t, Map<String, Object> rp) {
        if (t.turnFiles.isEmpty() || t.reason.status() == ResultStatus.success) {
            return;
        }
        AgentSession s = t.s;
        List<String> files = AgentLoop.changedPaths(List.copyOf(t.turnFiles.values()));
        Integer cpRound = checkpointRound(s);
        boolean gitRepo = Files.exists(s.root().resolve(".git"));
        RollbackAdvisor.Suggestion sug = RollbackAdvisor.suggest(s.root(), s.id, files, cpRound, gitRepo);
        rp.put("rollback", sug.toMap());
        if (t.finalText == null || !t.finalText.contains(sug.summary())) {
            t.finalText = (t.finalText == null || t.finalText.isBlank() ? "" : t.finalText + "\n\n")
                    + "↩ 回滚建议：" + sug.summary();
        }
        Map<String, Object> ev = new LinkedHashMap<>(sug.toMap());
        ev.put("round", t.turnRounds);
        bus.emit(s.id, "rollback_suggestion", ev);
    }

    private Integer checkpointRound(AgentSession s) {
        CheckpointService svc = checkpoints.get();
        if (svc == null) {
            return null;
        }
        try {
            Integer min = null;
            for (Map<String, Object> row : svc.list(s.id)) {
                int r = row.get("round") instanceof Number n ? n.intValue() : -1;
                if (r > s.turnStartRound && (min == null || r < min)) {
                    min = r;
                }
            }
            return min;
        } catch (RuntimeException e) {
            log.debug("checkpoint round lookup fail session={} msg={}", s.id, e.getMessage());
            return null;
        }
    }

    /** 轮末产物：自动记忆萃取、只读污染检测、蒸馏观察、未完成清单。 */
    private void applyEndArtifacts(TurnState t, Map<String, Object> rp, TaskLedger.Ledger finalLedger) {
        AgentSession s = t.s;
        /* 自动记忆萃取：用户新说的约束落项目记忆，偏好落用户级记忆（固定召回），下次会话直接继承。
           约束是用户意图而非本轮成果，失败/部分完成的轮次同样要落盘，否则重启即丢。 */
        if (s.depth == 0 && !t.internal) {
            List<String> fresh = new ArrayList<>(s.pinnedConstraints);
            fresh.removeAll(t.constraintsBefore);
            boolean prefEnabled = props.isPreferenceMemoryEnabled();
            UserPreferenceSediment.Result split = prefEnabled
                    ? UserPreferenceSediment.extract(t.userText, fresh)
                    : new UserPreferenceSediment.Result(List.of(), fresh);
            if (!split.projectConstraints().isEmpty()) {
                try {
                    String body = "- " + String.join("\n- ", split.projectConstraints());
                    String title = "约束-" + Integer.toHexString(body.hashCode());
                    String path = memory.remember(s, "project", "约束", title, body);
                    rp.put("memory_written", path);
                } catch (Exception e) {
                    log.debug("auto memory fail session={} msg={}", s.id, e.getMessage());
                }
            }
            if (!split.preferences().isEmpty()) {
                List<String> saved = new ArrayList<>();
                for (UserPreferenceSediment.Preference pref : split.preferences()) {
                    try {
                        String path = memory.remember(s, "user", "user", pref.title(), pref.body());
                        saved.add(path);
                        Map<String, Object> pp = new LinkedHashMap<>();
                        pp.put("title", pref.title());
                        pp.put("path", path);
                        pp.put("line", pref.line());
                        bus.emit(s.id, "preference_saved", pp);
                    } catch (Exception e) {
                        log.debug("auto preference fail session={} msg={}", s.id, e.getMessage());
                    }
                }
                if (!saved.isEmpty()) {
                    rp.put("preference_written", saved);
                }
            }
        }
        /* 长期经验沉淀：本轮通过的验证命令或失败归类写成短项目记忆，跨会话经记忆索引继承。 */
        if (s.depth == 0 && !t.internal && props.isLessonMemoryEnabled()) {
            try {
                List<String> changed = AgentLoop.changedPaths(List.copyOf(t.turnFiles.values()));
                boolean success = t.reason.status() == ResultStatus.success;
                String verifiedCmd = t.verificationSeen && !t.dirtySinceVerify ? t.lastVerifyCommand : null;
                ExperienceSediment.Lesson lesson = ExperienceSediment.extract(
                        s.root().toString(), verifiedCmd, changed,
                        t.lastVerifyCommand, t.verifyFailKind, t.lastVerifyFailSummary, t.verifyFailHint, success);
                if (lesson != null) {
                    String path = memory.remember(s, "project", "经验", lesson.title(), lesson.body());
                    rp.put("lesson_saved", path);
                    Map<String, Object> lp = new LinkedHashMap<>();
                    lp.put("title", lesson.title());
                    lp.put("path", path);
                    bus.emit(s.id, "lesson_saved", lp);
                }
            } catch (Exception e) {
                log.debug("lesson sediment fail session={} msg={}", s.id, e.getMessage());
            }
        }
        /* 只读/规划轮的运行时污染检测：宿主当场发现并广播，不再只靠评测脚本事后 diff */
        if (t.pollutionBefore != null) {
            String pollutionAfter = AgentLoop.gitStatusSnapshot(s.root());
            if (!t.pollutionBefore.equals(pollutionAfter)) {
                String delta = AgentLoop.statusDelta(t.pollutionBefore, pollutionAfter);
                log.warn("read-only pollution session={} delta={}", s.id, delta);
                Map<String, Object> pv = new LinkedHashMap<>();
                pv.put("delta", delta);
                pv.put("round", t.turnRounds);
                bus.emit(s.id, "pollution", pv);
                rp.put("pollution", delta);
            }
        }
        int learned = distillIncremental(t);
        if (learned > 0) {
            rp.put("distill_learned", learned);
        }
        if (t.reason.status() == ResultStatus.partial) {
            rp.put("completed", t.turnDone);
            Map<String, Object> remaining = new LinkedHashMap<>();
            remaining.put("failed_tools", t.turnFailed);
            List<Map<String, Object>> todos = TodoListTool.load(TodoListTool.todoFile(t.ctx));
            remaining.put("open_todos", todos.stream()
                    .filter(x -> !"completed".equals(String.valueOf(x.get("status")))).toList());
            remaining.put("open_tasks", TaskLedger.openItems(finalLedger.tasks()));
            remaining.put("reason", t.reason.name());
            rp.put("remaining", remaining);
        }
    }

    private int distillIncremental(TurnState t) {
        if (t.toolLog.size() <= t.distillObserved) {
            return 0;
        }
        t.distillObserved = t.toolLog.size();
        try {
            return distill.observe(t.s, t.toolLog);
        } catch (RuntimeException e) {
            log.warn("distill observe fail session={} msg={}", t.s.id, e.getMessage());
            return 0;
        }
    }

    /** 轻量阶段机：execute → verify（有未验证验收）→ verified（全部通过）→ done（无验收的成功轮）。 */
    private static String deriveStage(StopReason reason, Map<String, Object> verify) {
        int withAcceptance = verify.get("with_acceptance") instanceof Number n ? n.intValue() : 0;
        int passed = verify.get("passed") instanceof Number n ? n.intValue() : 0;
        if (withAcceptance > 0 && passed < withAcceptance) {
            return "verify";
        }
        if (reason.status() == ResultStatus.success) {
            return withAcceptance > 0 ? "verified" : "done";
        }
        return "execute";
    }

    /** 验收摘要：声明了 acceptance 的台账项各有多少有通过证据，未验证项直接进结果。 */
    private static Map<String, Object> verifySummary(AgentSession s, TaskLedger.Ledger led) {
        int withAcceptance = 0;
        int passed = 0;
        List<Map<String, Object>> unverified = new ArrayList<>();
        for (Map<String, Object> t : led.tasks()) {
            String acceptance = String.valueOf(t.getOrDefault("acceptance", "")).trim();
            if (acceptance.isBlank()) {
                continue;
            }
            withAcceptance++;
            String id = String.valueOf(t.get("id"));
            if (Evidence.passed(s.workspace, s.id, id, acceptance)) {
                passed++;
            } else {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", id);
                row.put("content", t.get("content"));
                row.put("acceptance", acceptance);
                row.put("status", t.get("status"));
                unverified.add(row);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("with_acceptance", withAcceptance);
        out.put("passed", passed);
        out.put("unverified", unverified);
        return out;
    }
}
