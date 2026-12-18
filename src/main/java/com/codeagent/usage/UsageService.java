package com.codeagent.usage;

import com.codeagent.config.AppProps;
import com.codeagent.context.PricingTable;
import com.codeagent.util.Json;
import com.codeagent.util.Money;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * 跨会话用量统计：从会话轨迹 jsonl 聚合，不依赖任何额外埋点。
 * 口径与 /cost 一致：金额取会话最后一次 result 的累计值（cost_total 是累计字段，不能求和），
 * token/工具计数按事件逐条求和。结果缓存 60 秒，避免每次打开面板重扫全部轨迹。
 */
@Component
public class UsageService {

    private static final Logger log = LoggerFactory.getLogger(UsageService.class);

    private static final long CACHE_MS = 60_000L;

    private final AppProps props;
    private final PricingTable pricing;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(long at, Map<String, Object> value) {
    }

    public UsageService(AppProps props, PricingTable pricing) {
        this.props = props;
        this.pricing = pricing;
    }

    public Map<String, Object> summary(int days) {
        int d = Math.max(1, Math.min(365, days));
        Cached c = cache.get("d" + d);
        long now = System.currentTimeMillis();
        if (c != null && now - c.at() < CACHE_MS) {
            return c.value();
        }
        Map<String, Object> value = scan(d);
        cache.put("d" + d, new Cached(now, value));
        return value;
    }

    private Map<String, Object> scan(int days) {
        Path root = Path.of(props.getHome(), "sessions");
        long since = System.currentTimeMillis() - days * 86_400_000L;
        List<Map<String, Object>> sessions = new ArrayList<>();
        Map<String, long[]> toolCalls = new LinkedHashMap<>();
        Map<String, long[]> toolChars = new LinkedHashMap<>();
        Map<String, Integer> reads = new LinkedHashMap<>();
        Map<String, BigDecimal> costByCurrency = new LinkedHashMap<>();
        long[] totals = new long[8];
        BigDecimal totalCny = BigDecimal.ZERO;
        BigDecimal unconverted = BigDecimal.ZERO;
        BigDecimal fx = pricing == null ? BigDecimal.ZERO : pricing.fxUsdCny();
        boolean anyConverted = false;

        /* P2-11 扩口径聚合：只消费新轨迹事件（model_usage / result.intent / turn_rounds /
           subagent_done.summary.cost）；旧轨迹没有这些事件时保持空列表或零值结构，不影响既有 totals/sessions。 */
        Map<String, long[]> modelAgg = new LinkedHashMap<>(); // model -> [calls, prompt, completion, hit, miss]
        Map<String, BigDecimal> modelCost = new LinkedHashMap<>(); // model -> 估算 CNY（缺价或无法折算的调用不计）
        Map<String, long[]> intentAgg = new LinkedHashMap<>(); // intent -> [turns, rounds, prompt, completion, hit]
        long[][] buckets = new long[4][4]; // [turns, prompt, completion, miss]
        long[] compaction = new long[3]; // [calls, prompt, completion]
        BigDecimal compactionCost = BigDecimal.ZERO;
        long subagentTasks = 0;
        BigDecimal subagentCost = BigDecimal.ZERO;
        Map<String, long[]> missGroups = new LinkedHashMap<>(); // 归因分组 -> [calls, miss]
        for (String k : List.of("normal", "after_evict", "after_summary", "after_switch")) {
            missGroups.put(k, new long[2]);
        }
        Map<String, PricingTable.Lookup> lookups = new LinkedHashMap<>();

        for (Path f : jsonlFiles(root)) {
            try {
                if (Files.getLastModifiedTime(f).toMillis() < since) {
                    continue;
                }
            } catch (Exception e) {
                log.debug("usage file mtime fail file={} msg={}", f, e.getMessage());
                continue;
            }
            Session s = new Session(f.getFileName().toString().replace(".jsonl", ""));
            List<String> lines;
            try {
                lines = Files.readAllLines(f);
            } catch (Exception e) {
                log.debug("usage file read fail file={} msg={}", f, e.getMessage());
                continue;
            }
            for (String line : lines) {
                Map<String, Object> r;
                try {
                    r = Json.readMap(line);
                } catch (Exception e) {
                    log.debug("usage line parse skip file={} msg={}", f, e.getMessage());
                    continue;
                }
                String ev = String.valueOf(r.get("event"));
                if (r.get("ts") instanceof String ts && ts.compareTo(s.lastTs) > 0) {
                    s.lastTs = ts;
                }
                switch (ev) {
                    case "tool_call" -> {
                        String name = String.valueOf(r.get("name"));
                        toolCalls.computeIfAbsent(name, k -> new long[1])[0]++;
                        s.toolCalls++;
                        if ("ReadFile".equals(name)) {
                            String p = arg(r.get("args"), "path");
                            if (p != null && !p.isBlank()) {
                                reads.merge(p, 1, Integer::sum);
                            }
                        }
                    }
                    case "tool_result" -> {
                        String text = r.get("text") instanceof String t ? t : "";
                        s.toolChars += text.length();
                        totals[5] += text.length();
                    }
                    case "compressed" -> s.compressions++;
                    case "subagent_start" -> {
                        s.subagents++;
                        subagentTasks++;
                    }
                    case "subagent_done" -> {
                        /* 旧轨迹的 summary 可能没有 cost/currency，缺字段或无法折算的跳过，不猜币种 */
                        if (r.get("summary") instanceof Map<?, ?> summary) {
                            BigDecimal v = Money.of(summary.get("cost"));
                            if (v != null) {
                                String cur = summary.get("currency") instanceof String cs && !cs.isBlank() ? cs : null;
                                if (cur == null && pricing != null) {
                                    cur = pricing.legacyCurrency();
                                }
                                if ("CNY".equalsIgnoreCase(cur)) {
                                    subagentCost = subagentCost.add(v);
                                } else if ("USD".equalsIgnoreCase(cur) && Money.positive(fx)) {
                                    subagentCost = subagentCost.add(Money.multiply(v, fx));
                                }
                            }
                        }
                    }
                    case "model_usage" -> {
                        String model = r.get("model") instanceof String ms && !ms.isBlank() ? ms : "unknown";
                        String kind = r.get("kind") instanceof String ks ? ks : "";
                        long promptInc = num(r.get("prompt_tokens"));
                        long completionInc = num(r.get("completion_tokens"));
                        long hitInc = num(r.get("cache_hit_tokens"));
                        long missInc = num(r.get("cache_miss_tokens"));
                        long[] ma = modelAgg.computeIfAbsent(model, k -> new long[5]);
                        ma[0]++;
                        ma[1] += promptInc;
                        ma[2] += completionInc;
                        ma[3] += hitInc;
                        ma[4] += missInc;
                        BigDecimal cny = null;
                        if (pricing != null) {
                            PricingTable.Lookup lk;
                            if (lookups.containsKey(model)) {
                                lk = lookups.get(model);
                            } else {
                                lk = pricing.lookup(model);
                                lookups.put(model, lk);
                            }
                            cny = estimateCny(lk, promptInc, completionInc, hitInc, missInc, fx);
                        }
                        if (cny != null) {
                            modelCost.merge(model, cny, BigDecimal::add);
                        }
                        if ("compaction".equals(kind)) {
                            compaction[0]++;
                            compaction[1] += promptInc;
                            compaction[2] += completionInc;
                            if (cny != null) {
                                compactionCost = compactionCost.add(cny);
                            }
                        } else if ("turn".equals(kind)) {
                            /* 多个标记同时为 true 时按 after_summary > after_evict > after_switch > normal 归因 */
                            String group;
                            if (truthy(r.get("after_summary"))) {
                                group = "after_summary";
                            } else if (truthy(r.get("after_evict"))) {
                                group = "after_evict";
                            } else if (truthy(r.get("after_switch")) || truthy(r.get("model_switched"))) {
                                group = "after_switch";
                            } else {
                                group = "normal";
                            }
                            long[] g = missGroups.get(group);
                            g[0]++;
                            g[1] += missInc;
                        }
                    }
                    case "result" -> {
                        s.turns++;
                        if (r.get("rounds") instanceof Number n) {
                            s.rounds = Math.max(s.rounds, n.longValue());
                        } else if (r.get("turn_rounds") instanceof Number n) {
                            s.rounds = Math.max(s.rounds, n.longValue());
                        }
                        long promptInc = num(r.get("prompt_tokens"));
                        long completionInc = num(r.get("completion_tokens"));
                        long hitInc = num(r.get("cache_hit_tokens"));
                        long missInc = num(r.get("cache_miss_tokens"));
                        s.prompt += promptInc;
                        s.completion += completionInc;
                        s.hit += hitInc;
                        s.miss += missInc;
                        BigDecimal cost = Money.of(r.get("cost_total"));
                        if (cost != null && cost.compareTo(s.cost) > 0) {
                            s.cost = cost;
                        }
                        if (r.get("currency") instanceof String cur && !cur.isBlank()) {
                            s.currency = cur;
                        }
                        if (r.get("intent") instanceof String intent && !intent.isBlank()) {
                            long tr = r.get("turn_rounds") instanceof Number tn ? tn.longValue() : 0L;
                            long[] ia = intentAgg.computeIfAbsent(intent, k -> new long[5]);
                            ia[0]++;
                            ia[1] += tr;
                            ia[2] += promptInc;
                            ia[3] += completionInc;
                            ia[4] += hitInc;
                        }
                        if (r.get("turn_rounds") instanceof Number tr) {
                            long[] b = buckets[bucketIndex(tr.longValue())];
                            b[0]++;
                            b[1] += promptInc;
                            b[2] += completionInc;
                            b[3] += missInc;
                        }
                    }
                    default -> {
                    }
                }
            }
            if (s.turns == 0 && s.toolCalls == 0) {
                continue;
            }
            totals[0]++;
            totals[1] += s.turns;
            totals[2] += s.rounds;
            totals[3] += s.prompt;
            totals[4] += s.completion;
            totals[6] += s.toolCalls;
            totals[7] += s.hit;
            String cur = s.currency != null ? s.currency
                    : (pricing == null ? null : pricing.legacyCurrency());
            s.currency = cur;
            costByCurrency.merge(cur == null ? "UNKNOWN" : cur, s.cost, BigDecimal::add);
            /* 与 /cost 展示口径一致：USD 按 fx_usd_cny 折算后相加；
               MIXED 缺少分币种明细时不硬凑，单列「未折算」而不是混进总额。 */
            if ("USD".equals(cur) && Money.positive(fx)) {
                s.displayCost = Money.multiply(s.cost, fx);
                anyConverted = true;
            } else if ("CNY".equals(cur)) {
                s.displayCost = s.cost;
            } else {
                s.displayCost = null;
            }
            if (s.displayCost == null) {
                unconverted = unconverted.add(s.cost);
            } else {
                totalCny = totalCny.add(s.displayCost);
            }
            // row() 是快照：必须在币种与折算金额算完之后再取，否则 display_cost 永远不进结果
            sessions.add(s.row());
        }
        sessions.sort(Comparator.comparing((Map<String, Object> m) -> {
            BigDecimal d = Money.of(m.get("display_cost"));
            return d != null ? d : Money.of(m.get("cost"), BigDecimal.ZERO);
        }).reversed());

        long prompt = totals[3];
        long hit = totals[7];
        BigDecimal totalCostCny = Money.round(totalCny, 6);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generated_at", Instant.now().toString());
        out.put("days", days);
        out.put("sessions", sessions);
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("sessions", totals[0]);
        t.put("turns", totals[1]);
        t.put("rounds", totals[2]);
        t.put("prompt_tokens", prompt);
        t.put("completion_tokens", totals[4]);
        t.put("in_out_ratio", totals[4] == 0 ? null : Math.round(prompt * 10.0 / totals[4]) / 10.0);
        t.put("cache_hit_rate", prompt == 0 ? null : Math.round((double) hit * 1000 / prompt) / 1000.0);
        t.put("cost", totalCostCny);
        t.put("cost_currency", "CNY");
        Map<String, Object> byCur = new LinkedHashMap<>();
        costByCurrency.forEach((k, v) -> byCur.put(k, Money.round(v, 6)));
        t.put("cost_by_currency", byCur);
        t.put("cost_unconverted", Money.round(unconverted, 6));
        if (anyConverted) {
            t.put("fx_usd_cny", fx);
        }
        t.put("tool_calls", totals[6]);
        t.put("tool_result_chars", totals[5]);
        t.put("cost_basis", "金额为各会话 /cost 累计值之和，USD 按 fx_usd_cny 折算为 CNY 后相加"
                + "（与 /cost 展示口径一致，底层轨迹不回写）；无法折算的部分单列 cost_unconverted，"
                + "cost_by_currency 为折算前的原币金额；token 与工具计数按轨迹事件求和");
        out.put("totals", t);
        out.put("top_tools", top(toolCalls, 10));
        out.put("top_read_files", reads.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(10)
                .map(e -> Map.of("path", e.getKey(), "reads", e.getValue()))
                .toList());
        out.put("by_model", byModel(modelAgg, modelCost));
        out.put("by_intent", byIntent(intentAgg));
        out.put("by_rounds_bucket", byRoundsBucket(buckets, prompt));
        out.put("compaction_cost", compactionView(compaction, compactionCost, totalCostCny));
        out.put("subagent_cost", subagentView(subagentTasks, subagentCost, totalCostCny));
        out.put("cache_miss_attribution", cacheMissAttribution(missGroups));
        return out;
    }

    private static final String[] BUCKET_NAMES = {"1-5", "6-15", "16-40", "41+"};

    /** turn_rounds 分桶：缺失 turn_rounds 的结果不入桶（旧轨迹各桶为零值），<=5（含 0）归入 1-5。 */
    private static int bucketIndex(long rounds) {
        if (rounds <= 5) {
            return 0;
        }
        if (rounds <= 15) {
            return 1;
        }
        if (rounds <= 40) {
            return 2;
        }
        return 3;
    }

    private static boolean truthy(Object o) {
        return Boolean.TRUE.equals(o) || (o instanceof String s && "true".equalsIgnoreCase(s));
    }

    /** 按 model_usage 的 model 字段聚合，调用次数降序；cost 按单价表估算并折算 CNY，缺价或无法折算记 0。 */
    private static List<Map<String, Object>> byModel(Map<String, long[]> agg, Map<String, BigDecimal> cost) {
        return agg.entrySet().stream()
                .sorted((a, b) -> {
                    int c = Long.compare(b.getValue()[0], a.getValue()[0]);
                    return c != 0 ? c : a.getKey().compareTo(b.getKey());
                })
                .map(e -> {
                    long[] v = e.getValue();
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("model", e.getKey());
                    m.put("calls", v[0]);
                    m.put("prompt_tokens", v[1]);
                    m.put("completion_tokens", v[2]);
                    m.put("cache_hit_tokens", v[3]);
                    m.put("cache_miss_tokens", v[4]);
                    m.put("cache_hit_rate", v[1] == 0 ? null : round4((double) v[3] / v[1]));
                    m.put("cost", Money.round(cost.getOrDefault(e.getKey(), BigDecimal.ZERO), 6));
                    return m;
                })
                .toList();
    }

    private static List<Map<String, Object>> byIntent(Map<String, long[]> agg) {
        return agg.entrySet().stream()
                .sorted((a, b) -> {
                    int c = Long.compare(b.getValue()[0], a.getValue()[0]);
                    return c != 0 ? c : a.getKey().compareTo(b.getKey());
                })
                .map(e -> {
                    long[] v = e.getValue();
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("intent", e.getKey());
                    m.put("turns", v[0]);
                    m.put("rounds", v[1]);
                    m.put("prompt_tokens", v[2]);
                    m.put("completion_tokens", v[3]);
                    m.put("cache_hit_rate", v[2] == 0 ? null : round4((double) v[4] / v[2]));
                    return m;
                })
                .toList();
    }

    private static List<Map<String, Object>> byRoundsBucket(long[][] buckets, long totalPrompt) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < BUCKET_NAMES.length; i++) {
            long[] b = buckets[i];
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("bucket", BUCKET_NAMES[i]);
            m.put("turns", b[0]);
            m.put("prompt_tokens", b[1]);
            m.put("completion_tokens", b[2]);
            m.put("cache_miss_tokens", b[3]);
            m.put("share", totalPrompt == 0 ? null : round4((double) b[1] / totalPrompt));
            out.add(m);
        }
        return out;
    }

    private static Map<String, Object> compactionView(long[] compaction, BigDecimal cost, BigDecimal totalCostCny) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("calls", compaction[0]);
        m.put("prompt_tokens", compaction[1]);
        m.put("completion_tokens", compaction[2]);
        m.put("cost", Money.round(cost, 6));
        m.put("share_of_total_cost", totalCostCny.signum() <= 0 ? null
                : Money.round(cost.divide(totalCostCny, 8, RoundingMode.HALF_UP), 6));
        return m;
    }

    private static Map<String, Object> subagentView(long tasks, BigDecimal cost, BigDecimal totalCostCny) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tasks", tasks);
        m.put("cost", Money.round(cost, 6));
        m.put("share_of_total_cost", totalCostCny.signum() <= 0 ? null
                : Money.round(cost.divide(totalCostCny, 8, RoundingMode.HALF_UP), 6));
        return m;
    }

    private static Map<String, Object> cacheMissAttribution(Map<String, long[]> groups) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : List.of("normal", "after_evict", "after_summary", "after_switch")) {
            long[] g = groups.get(k);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("calls", g[0]);
            m.put("cache_miss_tokens", g[1]);
            m.put("avg_cache_miss", g[0] == 0 ? 0.0 : round2((double) g[1] / g[0]));
            out.put(k, m);
        }
        out.put("basis", "按 model_usage(kind=turn) 调用前状态归因：同时满足多个条件时优先级 "
                + "after_summary > after_evict > after_switch > normal；avg_cache_miss 为单次调用平均未命中缓存 token；"
                + "旧轨迹无 model_usage 时各组为 0");
        return out;
    }

    /** 按单价表估算一次调用的 CNY 金额；缺价、非 CNY/USD 或 USD 缺汇率时返回 null（跳过不猜）。 */
    private static BigDecimal estimateCny(PricingTable.Lookup l, long prompt, long completion, long hit,
                                          long miss, BigDecimal fx) {
        if (l == null || l.price() == null) {
            return null;
        }
        String cur = l.currency();
        PricingTable.Price p = l.price();
        long m = miss > 0 ? miss : Math.max(0L, prompt - hit);
        BigDecimal amount = Money.tokenCost(p.input(), p.inputCacheHit(), p.output(), hit, m, completion);
        if ("USD".equalsIgnoreCase(cur)) {
            return Money.positive(fx) ? Money.multiply(amount, fx) : null;
        }
        if ("CNY".equalsIgnoreCase(cur)) {
            return amount;
        }
        return null;
    }

    private static double round2(double v) {
        return Math.round(v * 100d) / 100d;
    }

    private static double round4(double v) {
        return Math.round(v * 10_000d) / 10_000d;
    }

    private static List<Map<String, Object>> top(Map<String, long[]> counts, int limit) {
        return counts.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]))
                .limit(limit)
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", e.getKey());
                    m.put("calls", e.getValue()[0]);
                    return m;
                })
                .toList();
    }

    /** args 在轨迹里可能是对象也可能是 JSON 字符串（不同版本写入形态），两种都要能取到 path。 */
    private static String arg(Object raw, String key) {
        Object v = null;
        if (raw instanceof Map<?, ?> m) {
            v = m.get(key);
        } else if (raw instanceof String s && !s.isBlank()) {
            try {
                v = Json.readMap(s).get(key);
            } catch (Exception e) {
                log.debug("usage arg parse fail key={} msg={}", key, e.getMessage());
                return null;
            }
        }
        return v instanceof String str && !str.isBlank() ? str : null;
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static List<Path> jsonlFiles(Path root) {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> st = Files.walk(root, 4)) {
            return st.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jsonl"))
                    .toList();
        } catch (Exception e) {
            log.debug("usage dir walk fail root={} msg={}", root, e.getMessage());
            return List.of();
        }
    }

    /** 单会话聚合。rounds/cost 是累计字段取最大值；其余逐事件求和。 */
    private static final class Session {
        final String id;
        String lastTs = "";
        long turns;
        long rounds;
        long prompt;
        long completion;
        long hit;
        long miss;
        long compressions;
        long toolCalls;
        long toolChars;
        long subagents;
        BigDecimal cost = BigDecimal.ZERO;
        String currency;
        BigDecimal displayCost;

        Session(String id) {
            this.id = id;
        }

        Map<String, Object> row() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("last_active", lastTs);
            m.put("turns", turns);
            m.put("rounds", rounds);
            m.put("prompt_tokens", prompt);
            m.put("completion_tokens", completion);
            m.put("cache_hit_rate", prompt == 0 ? null : Math.round((double) hit * 1000 / prompt) / 1000.0);
            m.put("cost", Money.round(cost, 6));
            m.put("currency", currency);
            m.put("display_cost", displayCost == null ? null : Money.round(displayCost, 6));
            m.put("compressions", compressions);
            m.put("tool_calls", toolCalls);
            m.put("tool_result_chars", toolChars);
            m.put("subagents", subagents);
            return m;
        }
    }
}
