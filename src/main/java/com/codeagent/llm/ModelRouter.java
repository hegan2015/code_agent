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
 * （有实测样本用实测，否则用挂牌单价估算），最后按已花金额决定是否从强模型降到最便宜可用模型。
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

    public ModelRouter(ModelCatalog catalog, CostAccountant cost, AppProps props) {
        this.catalog = catalog;
        this.cost = cost;
        this.props = props;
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
    public static Decision decide(List<Candidate> pool, String strong,
                                  double spent, double downgradeAt) {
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
        Candidate chosen;
        String reason;
        if (downgradeAt > 0 && spent >= downgradeAt) {
            chosen = cheap;
            reason = "已花 " + spent + " 达自动降档线 " + downgradeAt + " → 切最便宜可用 "
                    + cheap.name() + costBasis(cheap);
        } else if (strongC != null) {
            chosen = strongC;
            reason = "干活请求 → 默认强模型 " + strongC.name() + costBasis(strongC) + windowNote(strongC);
        } else {
            chosen = cheap;
            reason = "默认强模型 " + strong + " 不可用（缺 Key/单价或窗口不足）→ 降级到最便宜可用 "
                    + cheap.name() + costBasis(cheap);
        }
        List<String> fallbacks = new ArrayList<>();
        for (Candidate c : pool) {
            if (!c.name().equals(chosen.name()) && fallbacks.size() < 3) {
                fallbacks.add(c.name());
            }
        }
        return new Decision(chosen.name(), reason, fallbacks);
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
        int minWindow = (int) Math.ceil(occupancyTokens * WINDOW_MARGIN);
        List<Candidate> out = new ArrayList<>();
        for (Map<String, Object> m : catalog.describe()) {
            String name = String.valueOf(m.get("name"));
            if (excluded != null && excluded.contains(name)) {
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
        double spent = cost.gateAmount(s);
        double downgradeAt = props.getAutoDowngradeCost();
        return decide(candidates(s, occupancyTokens, excluded), catalog.strongDefault(), spent, downgradeAt);
    }

    /**
     * 规划/探索的能力优先路由：显式强模型在候选内则用它，否则取窗口够用的最贵候选。
     * 不参与 cost 降档——这两类调用 token 量小，却是决定后续全部动作质量的地方。
     */
    public Decision routeStrong(AgentSession s, int occupancyTokens, Set<String> excluded) {
        return routeCapability(s, occupancyTokens, excluded, "规划/探索");
    }

    /** 只读定位同样能力优先：便宜模型会用 Bash 代替检索、编造引用，省下的钱不够返工。 */
    public Decision routeReadOnly(AgentSession s, int occupancyTokens, Set<String> excluded) {
        return routeCapability(s, occupancyTokens, excluded, "只读定位");
    }

    private Decision routeCapability(AgentSession s, int occupancyTokens, Set<String> excluded,
                                     String phase) {
        List<Candidate> pool = candidates(s, occupancyTokens, excluded);
        if (pool.isEmpty()) {
            return new Decision(null, "无可用候选（缺 Key/单价，或窗口容不下当前占用），沿用默认强模型",
                    List.of());
        }
        String preferred = catalog.strongModel();
        Candidate chosen = null;
        for (Candidate c : pool) {
            if (c.name().equals(preferred)) {
                chosen = c;
                break;
            }
        }
        String reason;
        if (chosen != null) {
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
