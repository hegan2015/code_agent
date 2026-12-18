package com.codeagent.context;

import com.codeagent.agent.AgentSession;
import com.codeagent.llm.Usage;
import com.codeagent.util.Money;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 金额累计。只用实测 usage 折算；子会话金额归集父，token 不混入（红线 16）。
 */
@Component
public class CostAccountant {

    private static final BigDecimal LEGACY_MIX_TOLERANCE = new BigDecimal("0.000001");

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

    public record Recorded(BigDecimal delta, String currency, String warning, boolean priced) {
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
            return new Recorded(Money.ZERO, l.currency(), l.warning(), false);
        }
        BigDecimal delta = estimateCost(l.price(), hit, miss, usage.completionTokens);
        BigDecimal cny = toCny(delta, l.currency());
        if (m != null) {
            m.add("llm.cost", cny, "model", model, "kind", kind, "currency", "CNY");
        }
        s.cost = s.cost.add(delta);
        if ("USD".equals(l.currency())) {
            s.costUsd = s.costUsd.add(delta);
        } else if ("CNY".equals(l.currency())) {
            s.costCny = s.costCny.add(delta);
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
            ml.record(model, kind, cny, usage.promptTokens, usage.completionTokens, hit, miss);
        }
        return new Recorded(delta, l.currency(), l.warning(), true);
    }

    /** 将 delta 从原币种折算为 CNY；非 USD 或未配置汇率时原值返回。 */
    private BigDecimal toCny(BigDecimal delta, String currency) {
        BigDecimal fx = pricing.fxUsdCny();
        if ("USD".equals(currency) && Money.positive(fx)) {
            return Money.multiply(delta, fx);
        }
        return delta;
    }

    /** 子会话金额归集父。token 不归集——窗口是瞬时占用，钱是累计支出。 */
    public void rollUpToParent(AgentSession child, AgentSession parent) {
        if (parent == null) {
            return;
        }
        BigDecimal c = child.totalCost();
        parent.childCost = parent.childCost.add(c);
        if (Money.positive(c)) {
            if ("USD".equals(child.costCurrency)) {
                parent.costUsd = parent.costUsd.add(c);
            } else if ("CNY".equals(child.costCurrency)) {
                parent.costCny = parent.costCny.add(c);
            }
            if (parent.costCurrency == null) {
                parent.costCurrency = child.costCurrency;
            } else if (child.costCurrency != null && !parent.costCurrency.equals(child.costCurrency)) {
                parent.costCurrency = "MIXED";
            }
        }
    }

    /** 金额闸比较口径：能折算为 CNY 时用折算值，避免历史 USD 金额与 CNY 阈值直接比较。 */
    public BigDecimal gateAmount(AgentSession s) {
        Map<String, Object> m = summary(s);
        Object cur = m.get("display_currency");
        Object total = m.get("display_cost_total");
        BigDecimal display = Money.of(total);
        if ("CNY".equals(cur) && display != null) {
            return display;
        }
        return s.totalCost();
    }

    /** 某模型在本会话的实测均次成本（只统计主循环调用）；取最近 3 次样本，不足则返回 null。
     *  用近样本而非全量均值：上下文越滚越大，早期便宜调用的均价会低估后续成本。 */
    public BigDecimal measuredCostPerCall(AgentSession s, String model) {
        Object raw = s.extra.get("cost_ledger");
        if (!(raw instanceof List<?> ledger) || ledger.isEmpty()) {
            return null;
        }
        List<BigDecimal> recent = new ArrayList<>();
        synchronized (ledger) {
            for (Object o : ledger) {
                if (!(o instanceof Map<?, ?> e) || !"turn".equals(e.get("kind")) || !model.equals(e.get("model"))) {
                    continue;
                }
                BigDecimal c = Money.of(e.get("cost"));
                if (c != null) {
                    recent.add(c);
                    if (recent.size() > 3) {
                        recent.remove(0);
                    }
                }
            }
        }
        if (recent.size() < 3) {
            return null;
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (BigDecimal v : recent) {
            sum = sum.add(v);
        }
        return sum.divide(BigDecimal.valueOf(recent.size()), 6, RoundingMode.HALF_UP);
    }

    /** 缓存命中率 = cache_hit_tokens / prompt_tokens，保留四位小数；prompt 为 0 时记 0。 */
    private static double cacheHitRate(long hitTokens, long promptTokens) {
        return promptTokens <= 0 ? 0d : Math.round(hitTokens * 10000d / promptTokens) / 10000d;
    }

    /** 单轮预估：按当前占用、会话历史缓存命中率与近几轮输出均值估算，仅用于事前提示，不参与计费。 */
    public record Estimate(boolean priced, String currency, BigDecimal amount, double hitRate,
                           int assumedOutputTokens, String warning) {
    }

    public Estimate estimateNextRound(AgentSession s, String model, int occupancyTokens) {
        PricingTable.Lookup l = pricing.lookup(model);
        if (l.price() == null) {
            return new Estimate(false, l.currency(), Money.ZERO, 0, 0, l.warning());
        }
        double hitRate = s.promptTokens > 0
                ? Math.min(1d, (double) s.cacheHitTokens / s.promptTokens) : 0.8d;
        int hit = (int) Math.round(occupancyTokens * hitRate);
        int miss = Math.max(0, occupancyTokens - hit);
        int out = avgCompletionTokens(s);
        BigDecimal amount = estimateCost(l.price(), hit, miss, out);
        String currency = l.currency();
        BigDecimal display = amount;
        BigDecimal fx = pricing.fxUsdCny();
        if ("USD".equals(currency) && Money.positive(fx)) {
            currency = "CNY≈";
            display = Money.multiply(amount, fx);
        }
        return new Estimate(true, currency, display, Math.round(hitRate * 10000d) / 10000d, out, l.warning());
    }

    static BigDecimal estimateCost(PricingTable.Price p, int hit, int miss, int out) {
        return Money.tokenCost(p.input(), p.inputCacheHit(), p.output(), hit, miss, out);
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
        BigDecimal total = s.totalCost();
        if (currency == null && Money.positive(total)) {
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
        m.put("cost_total", total);
        m.put("cost_self", s.cost);
        m.put("cost_children", s.childCost);
        m.put("currency", currency);
        /* 展示口径：历史 USD 金额按 fx_usd_cny 折算为 ≈CNY；底层金额与轨迹不回写。 */
        BigDecimal fx = pricing.fxUsdCny();
        String displayCurrency = currency;
        BigDecimal displayTotal = total;
        boolean converted = false;
        String displayBasis = null;
        if ("USD".equals(currency) && Money.positive(fx)) {
            displayCurrency = "CNY";
            displayTotal = Money.multiply(total, fx);
            converted = true;
            displayBasis = "按 1 USD≈" + Money.plain(fx) + " CNY 折算展示；原金额 "
                    + Money.plain(total) + " USD";
        } else if ("MIXED".equals(currency)) {
            boolean known = s.costUsd.add(s.costCny).subtract(total).abs()
                    .compareTo(LEGACY_MIX_TOLERANCE) < 0
                    && (Money.positive(s.costUsd) || Money.positive(s.costCny));
            if (known && Money.positive(fx)) {
                displayCurrency = "CNY";
                displayTotal = s.costCny.add(Money.multiply(s.costUsd, fx));
                converted = true;
                displayBasis = "混合币种折算：CNY " + Money.plain(s.costCny)
                        + " + USD " + Money.plain(s.costUsd) + "×" + Money.plain(fx);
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
                || (autoPending && displayCurrency != null && Money.positive(total));
        m.put("priced", priced);
        m.put("cost_gate_effective", priced);
        m.put("warning", l.warning());
        m.put("hard_gate", s.hardCost);
        return m;
    }
}
