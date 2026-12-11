package com.codeagent.llm;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.context.CostAccountant;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * auto 模型路由（详细设计 §4.6）。成本决策三件事：
 * 规划/探索、只读定位、修复阶段按能力选（routeStrong/routeReadOnly/routeRepair），
 * 其余按成本选：先用「可用性 + 上下文窗口」筛掉跑不动的候选，再按成本排序
 * （有实测样本用实测，否则用挂牌单价估算）。干活轮与问答一样便宜档起步：
 * 调用失败换下一候选，验收失败下一轮走修复档升级。累计金额过降档线后，能力档也降到最便宜可用。
 * 只读定位曾走最便宜档，评测显示便宜模型会拿 Bash 代替检索、编造引用，故改回能力优先。
 */
@Component
public class ModelRouter {

    /** 名义单价折算到「一次调用」时假设的 token 量，仅用于与实测均次成本同尺度比较。 */
    private static final double ASSUMED_TOKENS_PER_CALL = 8000d;
    /** 窗口余量：压缩、尾注入还会再加一段，不留余量就会在下一轮撑爆。 */
    private static final double WINDOW_MARGIN = 1.2d;

    private final ModelCatalog catalog;
    private final CostAccountant cost;
    private final AppProps props;
    private final ModelHealth health;
    private final ModelProfile profile;

    public ModelRouter(ModelCatalog catalog, CostAccountant cost, AppProps props,
                       ModelHealth health, ModelProfile profile) {
        this.catalog = catalog;
        this.cost = cost;
        this.props = props;
        this.health = health;
        this.profile = profile;
    }

    /** 健康度窗口只读访问（诊断/测试用）。 */
    public ModelHealth health() {
        return health;
    }

    /** 候选：窗口达标、已配 Key、有单价。成本字段用于排序。 */
    public record Candidate(String name, int contextWindow, double nominalPerCall, Double measuredPerCall) {
        public double estPerCall() {
            return measuredPerCall != null ? measuredPerCall : nominalPerCall;
        }
    }

    public record Decision(String model, String reason, List<String> fallbacks) {
    }

    /** 纯决策函数，便于单测；pool 需已按可用性与窗口过滤并按成本升序。 */
    public static Decision decide(List<Candidate> pool, String strong) {
        if (pool.isEmpty()) {
            return new Decision(null, "无可用候选（缺 Key/单价，或窗口容不下当前占用），沿用默认强模型", List.of());
        }
        Candidate cheap = pool.get(0);
        Candidate strongC = null;
        for (Candidate c : pool) {
            if (c.name().equals(strong)) {
                strongC = c;
                break;
            }
        }
        String reason;
        if (strongC == null || strongC.name().equals(cheap.name())) {
            reason = "干活请求 → 最便宜可用 " + cheap.name() + costBasis(cheap) + windowNote(cheap);
        } else {
            /* 与问答同思路：先便宜档，调用失败自动换下一候选，验收失败下一轮走修复档升强 */
            reason = "干活请求 → 便宜档起步 " + cheap.name() + costBasis(cheap)
                    + "（调用失败换下一候选，验收失败下轮升 " + strongC.name() + "）" + windowNote(cheap);
        }
        List<String> fallbacks = new ArrayList<>();
        for (Candidate c : pool) {
            if (!c.name().equals(cheap.name()) && fallbacks.size() < 3) {
                fallbacks.add(c.name());
            }
        }
        return new Decision(cheap.name(), reason, fallbacks);
    }

    private static String costBasis(Candidate c) {
        return c.measuredPerCall() != null
                ? "（实测均次 " + round(c.measuredPerCall()) + "）"
                : "（名义估算 " + round(c.nominalPerCall()) + "）";
    }

    private static String windowNote(Candidate c) {
        return c.contextWindow() > 0 ? "，窗口 " + c.contextWindow() : "";
    }

    private static String round(double v) {
        return String.valueOf(Math.round(v * 10000d) / 10000d);
    }

    /** 按当前占用 token 过滤候选并按成本升序（实测优先）；excluded 为本轮流式失败的模型。 */
    public List<Candidate> candidates(AgentSession s, int occupancyTokens, Set<String> excluded) {
        List<Candidate> all = collect(s, occupancyTokens, excluded, false);
        List<Candidate> healthy = collect(s, occupancyTokens, excluded, true);
        // 全部处于失败冷却时不能把候选清空：退回未过滤集合，让调用方正常换模重试
        return healthy.isEmpty() ? all : healthy;
    }

    private List<Candidate> collect(AgentSession s, int occupancyTokens, Set<String> excluded,
                                    boolean onlyHealthy) {
        int minWindow = (int) Math.ceil(occupancyTokens * WINDOW_MARGIN);
        List<Candidate> out = new ArrayList<>();
        for (Map<String, Object> m : catalog.describe()) {
            String name = String.valueOf(m.get("name"));
            if (excluded != null && excluded.contains(name)) {
                continue;
            }
            if (onlyHealthy && !health.healthy(name)) {
                continue;
            }
            if (!Boolean.TRUE.equals(m.get("key_configured")) || !(m.get("input_price") instanceof Number in)) {
                continue;
            }
            int window = m.get("context_window") instanceof Number n ? n.intValue() : 0;
            if (window > 0 && window < minWindow) {
                continue;
            }
            Object outp = m.get("output_price");
            double nominal = in.doubleValue()
                    + (outp instanceof Number on ? on.doubleValue() : 0d);
            Double measured = cost.measuredCostPerCall(s, name);
            out.add(new Candidate(name, window, nominal / 1_000_000d * ASSUMED_TOKENS_PER_CALL, measured));
        }
        out.sort(Comparator.comparingDouble(Candidate::estPerCall).thenComparing(Candidate::name));
        return out;
    }

    /** auto 主模型选择；返回 null 模型表示交回调用方回退 strongDefault。 */
    public Decision route(AgentSession s, int occupancyTokens, Set<String> excluded) {
        return decide(candidates(s, occupancyTokens, excluded), catalog.strongDefault());
    }

    /**
     * 规划/探索的能力优先路由：能力档里实测通过率更高的优先（画像样本 ≥3），
     * 其次用显式强模型；不参与 cost 降档——这两类调用的质量决定后续全部动作。
     * 画像键与 ab_bench 写入键一致（locate/edit）：写任务的实测通过率是干活能力的度量。
     */
    public Decision routeStrong(AgentSession s, int occupancyTokens, Set<String> excluded) {
        return routeCapability(s, occupancyTokens, excluded, "规划/探索", "edit");
    }

    /** 只读定位同样能力优先：便宜模型会用 Bash 代替检索、编造引用，省下的钱不够返工。 */
    public Decision routeReadOnly(AgentSession s, int occupancyTokens, Set<String> excluded) {
        return routeCapability(s, occupancyTokens, excluded, "只读定位", "locate");
    }

    /** 问答/汇报类纯文本请求：不追求强模型，窗口够用的最便宜候选即可。 */
    public Decision routeLight(AgentSession s, int occupancyTokens, Set<String> excluded) {
        List<Candidate> pool = candidates(s, occupancyTokens, excluded);
        if (pool.isEmpty()) {
            return new Decision(null, "无可用候选，沿用默认强模型", List.of());
        }
        Candidate cheap = pool.get(0);
        List<String> fallbacks = new ArrayList<>();
        for (Candidate c : pool) {
            if (!c.name().equals(cheap.name()) && fallbacks.size() < 3) {
                fallbacks.add(c.name());
            }
        }
        return new Decision(cheap.name(),
                "问答/汇报请求 → 成本优先 " + cheap.name() + costBasis(cheap) + windowNote(cheap), fallbacks);
    }

    private Decision routeCapability(AgentSession s, int occupancyTokens, Set<String> excluded,
                                     String phase, String phaseKey) {
        List<Candidate> pool = candidates(s, occupancyTokens, excluded);
        if (pool.isEmpty()) {
            return new Decision(null, "无可用候选（缺 Key/单价，或窗口容不下当前占用），沿用默认强模型",
                    List.of());
        }
        double line = props.getAutoDowngradeCost();
        double spent = cost.gateAmount(s);
        if (line > 0 && spent >= line) {
            Candidate cheap = pool.get(0);
            List<String> fallbacks = new ArrayList<>();
            for (Candidate c : pool) {
                if (!c.name().equals(cheap.name()) && fallbacks.size() < 3) {
                    fallbacks.add(c.name());
                }
            }
            return new Decision(cheap.name(), "已花 " + round(spent) + " 达自动降档线 " + line
                    + " → " + phase + "也取最便宜可用 " + cheap.name() + costBasis(cheap) + windowNote(cheap),
                    fallbacks);
        }
        String preferred = catalog.strongModel();
        Candidate chosen = null;
        for (Candidate c : pool) {
            if (c.name().equals(preferred)) {
                chosen = c;
                break;
            }
        }
        double chosenRate = chosen == null ? -1 : profile.rate(phaseKey, chosen.name());
        Candidate best = null;
        double bestRate = -1;
        for (Candidate c : pool) {
            double r = profile.rate(phaseKey, c.name());
            if (r > bestRate) {
                bestRate = r;
                best = c;
            }
        }
        String reason;
        if (best != null && bestRate >= 0.6 && bestRate > chosenRate + 0.05) {
            chosen = best;
            reason = phase + "请求 → 实测通过率最优 " + chosen.name() + "（"
                    + Math.round(bestRate * 1000d) / 10d + "%）" + costBasis(chosen) + windowNote(chosen);
        } else if (chosen != null) {
            reason = phase + "请求 → 强模型 " + chosen.name() + costBasis(chosen) + windowNote(chosen);
        } else {
            chosen = pool.get(pool.size() - 1);
            reason = phase + "请求 → 能力候选 " + chosen.name() + costBasis(chosen) + windowNote(chosen)
                    + (preferred == null || preferred.isBlank() ? "" : "（首选 " + preferred + " 不可用）");
        }
        List<String> fallbacks = new ArrayList<>();
        for (Candidate c : pool) {
            if (!c.name().equals(chosen.name()) && fallbacks.size() < 3) {
                fallbacks.add(c.name());
            }
        }
        return new Decision(chosen.name(), reason, fallbacks);
    }

    /** 压缩/摘要这类纯文本辅助调用：在窗口够用的候选里取最便宜的，没有则回退主模型。 */
    public String auxModel(AgentSession s, int occupancyTokens, String fallback, Set<String> excluded) {
        List<Candidate> pool = candidates(s, occupancyTokens, excluded);
        return pool.isEmpty() ? fallback : pool.get(0).name();
    }

    /**
     * 修复/收尾阶段：验证未通过后切回能力优先，不参与降档——便宜模型修 bug 更容易反复试探。
     */
    public Decision routeRepair(AgentSession s, int occupancyTokens, Set<String> excluded) {
        Decision d = routeStrong(s, occupancyTokens, excluded);
        String why = d.reason() == null ? "" : d.reason().replace("规划/探索请求 → ", "");
        return new Decision(d.model(), "修复阶段（验证未通过）→ " + why, d.fallbacks());
    }
}
