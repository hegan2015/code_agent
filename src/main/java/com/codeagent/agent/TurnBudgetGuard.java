package com.codeagent.agent;

import com.codeagent.config.AppProps;
import com.codeagent.context.BudgetBreakdown;
import com.codeagent.context.CostAccountant;
import com.codeagent.error.ErrorCode;
import com.codeagent.llm.ChatMessage;
import com.codeagent.llm.ChatModel;
import com.codeagent.llm.ChatResponse;
import com.codeagent.util.Money;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/** 轮次级预算闸门与预算/成本事件：硬闸、软预算、budget 与 cost_estimate 广播。 */
final class TurnBudgetGuard {

    private static final Logger log = LoggerFactory.getLogger(TurnBudgetGuard.class);
    private static final int EVENT_SCALE = 6;

    private final AppProps props;
    private final CostAccountant cost;
    private final SessionEventBus bus;

    TurnBudgetGuard(AppProps props, CostAccountant cost, SessionEventBus bus) {
        this.props = props;
        this.cost = cost;
        this.bus = bus;
    }

    /** 预调用硬闸：组轮前已超硬闸时直接摘工具转文本收敛，避免再付一次模型调用。 */
    void preCallHardCostGate(TurnState t) {
        AgentSession s = t.s;
        if (s.toolsWithdrawn) {
            return;
        }
        BigDecimal hard = effectiveHardCost(s);
        if (Money.positive(hard) && cost.gateAmount(s).compareTo(hard) >= 0) {
            error(t.out, ErrorCode.E_COST_BUDGET_EXCEEDED,
                    "累计金额已触硬闸 " + Money.plain(hard) + "（调用前检查），已摘工具强制收敛。可调闸或新开会话。");
            s.toolsWithdrawn = true;
            s.history.add(ChatMessage.user(SystemPrompts.CONVERGE));
            t.reason = StopReason.cost_exceeded;
        }
    }

    private BigDecimal effectiveHardCost(AgentSession s) {
        return Money.positive(s.hardCost) ? s.hardCost : Money.safe(props.getSessionHardCost());
    }

    /**
     * 单轮软预算：过半提示收敛，到顶按 turnStopTools 决定只提示还是摘工具转文本；
     * 配置了多项阈值（金额/轮次/token）时任一命中即触发。默认只提示不摘工具。
     */
    void applyTurnSoftBudget(TurnState t) {
        AgentSession s = t.s;
        if (s.toolsWithdrawn || !t.workTurn() || Boolean.TRUE.equals(s.extra.get("turn_budget_exempt"))) {
            return;
        }
        BigDecimal softCost = Money.safe(props.getTurnSoftCost());
        int softRounds = props.getTurnSoftRounds();
        long softTokens = props.getTurnSoftTokens();
        BigDecimal spentRaw = cost.gateAmount(s).subtract(t.turnStartCost);
        BigDecimal spentCost = spentRaw.signum() < 0 ? Money.ZERO : spentRaw;
        long spentTokens = Math.max(0, (s.promptTokens - t.startPrompt)
                + (s.completionTokens - t.startCompletion));
        boolean costOn = Money.positive(softCost);
        boolean roundsOn = softRounds > 0;
        boolean tokensOn = softTokens > 0;
        boolean full = (costOn && spentCost.compareTo(softCost) >= 0)
                || (roundsOn && t.turnRounds >= softRounds)
                || (tokensOn && spentTokens >= softTokens);
        BigDecimal twiceSpent = spentCost.multiply(BigDecimal.valueOf(2));
        boolean half = (costOn && twiceSpent.compareTo(softCost) >= 0)
                || (roundsOn && t.turnRounds >= Math.max(1, softRounds / 2))
                || (tokensOn && spentTokens >= softTokens / 2d);
        if (full && !t.turnSoftFullWarned) {
            t.turnSoftHalfWarned = true;
            t.turnSoftFullWarned = true;
            s.history.add(ChatMessage.user(SystemPrompts.TURN_SOFT_CONVERGE));
            if (props.isTurnStopTools()) {
                s.toolsWithdrawn = true;
                t.turnSoftConverged = true;
                t.reason = StopReason.cost_exceeded;
            }
            emitTurnBudget(t, "full", spentCost, spentTokens, softCost, softRounds, softTokens);
        } else if (half && !t.turnSoftHalfWarned) {
            t.turnSoftHalfWarned = true;
            s.history.add(ChatMessage.user(SystemPrompts.TURN_SOFT_HALF));
            emitTurnBudget(t, "half", spentCost, spentTokens, softCost, softRounds, softTokens);
        }
    }

    private void emitTurnBudget(TurnState t, String level, BigDecimal spentCost, long spentTokens,
                                BigDecimal softCost, int softRounds, long softTokensLimit) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("level", level);
        ev.put("round", t.turnRounds);
        ev.put("spent_cost", Money.round(spentCost, EVENT_SCALE));
        ev.put("spent_tokens", spentTokens);
        ev.put("soft_cost", softCost);
        ev.put("soft_rounds", softRounds);
        ev.put("soft_tokens", softTokensLimit);
        ev.put("tools_withdrawn", t.s.toolsWithdrawn);
        bus.emit(t.s.id, "turn_budget", ev);
    }

    void emitBudgetEvent(TurnState t, BudgetBreakdown b) {
        AgentSession s = t.s;
        Map<String, Object> budgetPayload = breakdownMap(b);
        budgetPayload.put("turn_rounds", t.turnRounds);
        budgetPayload.put("max_rounds", t.maxRounds);
        // 即将执行的这一轮计入累计（下面才自增）：前端不用等快照就能刷「累计 N」
        budgetPayload.put("rounds", s.rounds.get() + 1);
        // 本轮起始轮次每轮都下发：没有 TaskUpdate 的轮次也要让客户端把「本轮任务」窗口翻到新轮，
        // 否则会一直停留在上一次 tasks 事件带来的旧窗口（历史任务被当本轮展示）
        budgetPayload.put("turn_start_round", s.turnStartRound);
        budgetPayload.put("round_warning", t.roundWarnAt > 0 && t.turnRounds >= t.roundWarnAt);
        bus.emit(s.id, "budget", budgetPayload);
    }

    /** 开轮前成本预估：按当前占用、历史缓存命中率与近几轮输出估算本轮金额，只作提示不阻断。 */
    void emitCostEstimate(TurnState t, ChatModel model, int occupancy) {
        AgentSession s = t.s;
        CostAccountant.Estimate est = cost.estimateNextRound(s, model.name(), occupancy);
        Map<String, Object> ep = new LinkedHashMap<>();
        ep.put("round", t.turnRounds);
        ep.put("priced", est.priced());
        ep.put("amount", Money.round(est.amount(), EVENT_SCALE));
        ep.put("currency", est.currency());
        ep.put("hit_rate", est.hitRate());
        ep.put("assumed_output_tokens", est.assumedOutputTokens());
        ep.put("occupancy_tokens", occupancy);
        ep.put("spent", cost.gateAmount(s));
        BigDecimal hard = effectiveHardCost(s);
        if (Money.positive(hard)) {
            ep.put("hard", hard);
        }
        if (est.warning() != null) {
            ep.put("warning", est.warning());
        }
        bus.emit(s.id, "cost_estimate", ep);
    }

    static Map<String, Object> breakdownMap(BudgetBreakdown b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("system", b.system());
        m.put("tools", b.tools());
        m.put("skills", b.skills());
        m.put("memory", b.memory());
        m.put("messages", b.messages());
        m.put("total", b.total());
        m.put("window", b.window());
        m.put("ratio", b.ratio());
        m.put("percent", b.percent());
        m.put("basis", b.basis());
        return m;
    }

    private static void error(AgentEventListener out, ErrorCode code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code.name());
        m.put("message", message);
        m.put("recoverable", code.recoverable());
        out.onEvent("error", m);
    }
}
