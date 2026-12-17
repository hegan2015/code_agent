package com.codeagent.context;

import com.codeagent.agent.AgentSession;
import com.codeagent.llm.Usage;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 金额累计。只用实测 usage 折算；子会话金额归集父，token 不混入（红线 16）。
 */
@Component
public class CostAccountant {

    private final PricingTable pricing;
    private volatile com.codeagent.llm.ModelLedger modelLedger;
    private volatile com.codeagent.observability.MetricsRegistry metrics;

    public CostAccountant(PricingTable pricing) {
        this.pricing = pricing;
    }

    /** 可选：进程内指标注册表；单测直接 new 时可为 null。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMetrics(com.codeagent.observability.MetricsRegistry metrics) {
        this.metrics = metrics;
    }

    /** Spring 注入跨会话模型成本台账；单测直接 new 时可为 null。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setModelLedger(com.codeagent.llm.ModelLedger modelLedger) {
        this.modelLedger = modelLedger;
    }

    public com.codeagent.llm.ModelLedger modelLedger() {
        return modelLedger;
    }

    public record Recorded(double delta, String currency, String warning, boolean priced) {
    }

    public Recorded record(AgentSession s, String model, Usage usage, String kind) {
        s.promptTokens += usage.promptTokens;
        s.completionTokens += usage.completionTokens;
        s.cacheHitTokens += usage.cacheHitTokens;
        s.cacheMissTokens += usage.cacheMissTokens;
        s.usageMeasured |= usage.measured;

        int miss = usage.cacheMissTokens > 0 ? usage.cacheMissTokens
                : Math.max(0, usage.promptTokens - usage.cacheHitTokens);
        int hit = usage.cacheHitTokens;
        com.codeagent.observability.MetricsRegistry m = metrics;
        if (m != null) {
            m.add("llm.tokens.prompt", usage.promptTokens, "model", model);
            m.add("llm.tokens.completion", usage.completionTokens, "model", model);
            m.add("llm.tokens.cached", hit, "model", model);
            m.add("llm.tokens.cache_miss", miss, "model", model);
        }
        PricingTable.Lookup l = pricing.lookup(model);
        if (l.price() == null) {
            return new Recorded(0, l.currency(), l.warning(), false);
        }
        double delta = (miss * l.price().input() + hit * l.price().inputCacheHit()
                + usage.completionTokens * l.price().output()) / 1_000_000d;
        if (m != null) {
            double cny = "USD".equals(l.currency()) && pricing.fxUsdCny() > 0
                    ? delta * pricing.fxUsdCny() : delta;
            m.add("llm.cost", cny, "model", model, "kind", kind, "currency", "CNY");
        }
        s.cost += delta;
        if ("USD".equals(l.currency())) {
            s.costUsd += delta;
        } else if ("CNY".equals(l.currency())) {
            s.costCny += delta;
        }
        if (s.costCurrency == null) {
            s.costCurrency = l.currency();
        } else if (l.currency() != null && !s.costCurrency.equals(l.currency())) {
            s.costCurrency = "MIXED";
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ledger = (List<Map<String, Object>>) s.extra.computeIfAbsent(
                "cost_ledger", k -> new ArrayList<Map<String, Object>>());
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("kind", kind);
        entry.put("model", model);
        entry.put("prompt_tokens", usage.promptTokens);
        entry.put("completion_tokens", usage.completionTokens);
        entry.put("cache_hit_tokens", hit);
        entry.put("cache_miss_tokens", miss);
        entry.put("measured", usage.measured);
        entry.put("cost", delta);
        entry.put("currency", l.currency());
        synchronized (ledger) {
            ledger.add(entry);
        }
        com.codeagent.llm.ModelLedger ml = modelLedger;
        if (ml != null) {
            double cny = "USD".equals(l.currency()) && pricing.fxUsdCny() > 0
                    ? delta * pricing.fxUsdCny() : delta;
            ml.record(model, kind, cny, usage.promptTokens, usage.completionTokens, hit, miss);
        }
        return new Recorded(delta, l.currency(), l.warning(), true);
    }

    /** 子会话金额归集父。token 不归集——窗口是瞬时占用，钱是累计支出。 */
    public void rollUpToParent(AgentSession child, AgentSession parent) {
        if (parent == null) {
            return;
        }
        double c = child.totalCost();
        parent.childCost += c;
        if (c > 0) {
            if ("USD".equals(child.costCurrency)) {
                parent.costUsd += c;
            } else if ("CNY".equals(child.costCurrency)) {
                parent.costCny += c;
            }
            if (parent.costCurrency == null) {
                parent.costCurrency = child.costCurrency;
            } else if (child.costCurrency != null && !parent.costCurrency.equals(child.costCurrency)) {
                parent.costCurrency = "MIXED";
            }
        }
    }

    /** 金额闸比较口径：能折算为 CNY 时用折算值，避免历史 USD 金额与 CNY 阈值直接比较。 */
    public double gateAmount(AgentSession s) {
        Map<String, Object> m = summary(s);
        Object cur = m.get("display_currency");
        Object total = m.get("display_cost_total");
        if ("CNY".equals(cur) && total instanceof Number n) {
            return n.doubleValue();
        }
        return s.totalCost();
    }

    /** 某模型在本会话的实测均次成本（只统计主循环调用）；取最近 3 次样本，不足则返回 null。
     *  用近样本而非全量均值：上下文越滚越大，早期便宜调用的均价会低估后续成本。 */
    public Double measuredCostPerCall(AgentSession s, String model) {
        Object raw = s.extra.get("cost_ledger");
        if (!(raw instanceof List<?> ledger) || ledger.isEmpty()) {
            return null;
        }
        List<Double> recent = new ArrayList<>();
        synchronized (ledger) {
            for (Object o : ledger) {
                if (!(o instanceof Map<?, ?> e) || !"turn".equals(e.get("kind")) || !model.equals(e.get("model"))) {
                    continue;
                }
                if (e.get("cost") instanceof Number c) {
                    recent.add(c.doubleValue());
                    if (recent.size() > 3) {
                        recent.remove(0);
                    }
                }
            }
        }
        if (recent.size() < 3) {
            return null;
        }
        double sum = recent.stream().mapToDouble(Double::doubleValue).sum();
        return Math.round(sum / recent.size() * 1_000_000d) / 1_000_000d;
    }

    /** 缓存命中率 = cache_hit_tokens / prompt_tokens，保留四位小数；prompt 为 0 时记 0。 */
    private static double cacheHitRate(long hitTokens, long promptTokens) {
        return promptTokens <= 0 ? 0d : Math.round(hitTokens * 10000d / promptTokens) / 10000d;
    }

    /** 单轮预估：按当前占用、会话历史缓存命中率与近几轮输出均值估算，仅用于事前提示，不参与计费。 */
    public record Estimate(boolean priced, String currency, double amount, double hitRate,
                           int assumedOutputTokens, String warning) {
    }

    public Estimate estimateNextRound(AgentSession s, String model, int occupancyTokens) {
        PricingTable.Lookup l = pricing.lookup(model);
        if (l.price() == null) {
            return new Estimate(false, l.currency(), 0, 0, 0, l.warning());
        }
        double hitRate = s.promptTokens > 0
                ? Math.min(1d, (double) s.cacheHitTokens / s.promptTokens) : 0.8d;
        int hit = (int) Math.round(occupancyTokens * hitRate);
        int miss = Math.max(0, occupancyTokens - hit);
        int out = avgCompletionTokens(s);
        double amount = estimateCost(l.price(), hit, miss, out);
        String currency = l.currency();
        double display = amount;
        if ("USD".equals(currency) && pricing.fxUsdCny() > 0) {
            currency = "CNY≈";
            display = amount * pricing.fxUsdCny();
        }
        return new Estimate(true, currency, display, Math.round(hitRate * 10000d) / 10000d, out, l.warning());
    }

    static double estimateCost(PricingTable.Price p, int hit, int miss, int out) {
        return (miss * p.input() + hit * p.inputCacheHit() + out * p.output()) / 1_000_000d;
    }

    /** 近 5 轮主循环输出的均值：首轮无样本按 600 估。 */
    private static int avgCompletionTokens(AgentSession s) {
        Object raw = s.extra.get("cost_ledger");
        if (!(raw instanceof List<?> ledger) || ledger.isEmpty()) {
            return 600;
        }
        long sum = 0;
        int n = 0;
        synchronized (ledger) {
            for (int i = ledger.size() - 1; i >= 0 && n < 5; i--) {
                if (ledger.get(i) instanceof Map<?, ?> e && "turn".equals(e.get("kind"))
                        && e.get("completion_tokens") instanceof Number c) {
                    sum += c.longValue();
                    n++;
                }
            }
        }
        return n == 0 ? 600 : (int) Math.max(1, sum / n);
    }

    public Map<String, Object> summary(AgentSession s) {
        String lookupModel = s.lastModelUsed != null ? s.lastModelUsed : s.modelName;
        /* auto 是虚拟模型：首轮前没有具体模型可查价，不能据此报「无单价」吓人。 */
        boolean autoPending = com.codeagent.llm.ModelCatalog.AUTO.equals(lookupModel);
        PricingTable.Lookup l = autoPending
                ? new PricingTable.Lookup(null, null, null, false)
                : pricing.lookup(lookupModel);
        /* 历史金额按入账时的币种标注；旧轨迹没记币种的按单价表 legacy 口径，绝不按现值重标。 */
        String currency = s.costCurrency;
        if (currency == null && s.totalCost() > 0) {
            currency = pricing.legacyCurrency();
        }
        if (currency == null) {
            currency = l.currency();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("model", s.modelName);
        if (s.lastModelUsed != null && !s.lastModelUsed.equals(s.modelName)) {
            m.put("effective_model", s.lastModelUsed);
        }
        m.put("prompt_tokens", s.promptTokens);
        m.put("completion_tokens", s.completionTokens);
        m.put("cache_hit_tokens", s.cacheHitTokens);
        m.put("cache_miss_tokens", s.cacheMissTokens);
        m.put("cache_hit_rate", cacheHitRate(s.cacheHitTokens, s.promptTokens));
        m.put("compaction_calls", s.compactionCalls);
        m.put("usage_basis", s.usageMeasured ? "API 实测 usage" : "本地确定性计数（非 API 实测）");
        m.put("cost_total", s.totalCost());
        m.put("cost_self", s.cost);
        m.put("cost_children", s.childCost);
        m.put("currency", currency);
        /* 展示口径：历史 USD 金额按 fx_usd_cny 折算为 ≈CNY；底层金额与轨迹不回写。 */
        double fx = pricing.fxUsdCny();
        String displayCurrency = currency;
        double displayTotal = s.totalCost();
        boolean converted = false;
        String displayBasis = null;
        if ("USD".equals(currency) && fx > 0) {
            displayCurrency = "CNY";
            displayTotal = s.totalCost() * fx;
            converted = true;
            displayBasis = "按 1 USD≈" + fx + " CNY 折算展示；原金额 " + s.totalCost() + " USD";
        } else if ("MIXED".equals(currency)) {
            boolean known = Math.abs(s.costUsd + s.costCny - s.totalCost()) < 1e-6
                    && (s.costUsd > 0 || s.costCny > 0);
            if (known && fx > 0) {
                displayCurrency = "CNY";
                displayTotal = s.costCny + s.costUsd * fx;
                converted = true;
                displayBasis = "混合币种折算：CNY " + s.costCny
                        + " + USD " + s.costUsd + "×" + fx;
            } else {
                displayCurrency = null;
                displayBasis = "混合币种历史金额缺少分币种明细，无法折算为单一金额";
            }
        }
        m.put("display_currency", displayCurrency);
        m.put("display_cost_total", displayCurrency == null ? null : displayTotal);
        m.put("display_converted", converted);
        m.put("display_basis", displayBasis);
        boolean priced = l.price() != null
                || (autoPending && displayCurrency != null && s.totalCost() > 0);
        m.put("priced", priced);
        m.put("cost_gate_effective", priced);
        m.put("warning", l.warning());
        m.put("hard_gate", s.hardCost);
        return m;
    }
}