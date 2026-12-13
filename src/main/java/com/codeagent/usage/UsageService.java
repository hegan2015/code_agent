package com.codeagent.usage;

import com.codeagent.config.AppProps;
import com.codeagent.context.PricingTable;
import com.codeagent.util.Json;
import org.springframework.stereotype.Component;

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
        Map<String, Double> costByCurrency = new LinkedHashMap<>();
        long[] totals = new long[8];
        double totalCny = 0;
        double unconverted = 0;
        double fx = pricing == null ? 0 : pricing.fxUsdCny();
        boolean anyConverted = false;

        for (Path f : jsonlFiles(root)) {
            try {
                if (Files.getLastModifiedTime(f).toMillis() < since) {
                    continue;
                }
            } catch (Exception e) {
                continue;
            }
            Session s = new Session(f.getFileName().toString().replace(".jsonl", ""));
            List<String> lines;
            try {
                lines = Files.readAllLines(f);
            } catch (Exception e) {
                continue;
            }
            for (String line : lines) {
                Map<String, Object> r;
                try {
                    r = Json.readMap(line);
                } catch (Exception e) {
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
                    case "subagent_start" -> s.subagents++;
                    case "result" -> {
                        s.turns++;
                        if (r.get("rounds") instanceof Number n) {
                            s.rounds = Math.max(s.rounds, n.longValue());
                        }
                        s.prompt += num(r.get("prompt_tokens"));
                        s.completion += num(r.get("completion_tokens"));
                        s.hit += num(r.get("cache_hit_tokens"));
                        s.miss += num(r.get("cache_miss_tokens"));
                        if (r.get("cost_total") instanceof Number cost) {
                            s.cost = Math.max(s.cost, cost.doubleValue());
                        }
                        if (r.get("currency") instanceof String cur && !cur.isBlank()) {
                            s.currency = cur;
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
            costByCurrency.merge(cur == null ? "UNKNOWN" : cur, s.cost, Double::sum);
            /* 与 /cost 展示口径一致：USD 按 fx_usd_cny 折算后相加；
               MIXED 缺少分币种明细时不硬凑，单列「未折算」而不是混进总额。 */
            if ("USD".equals(cur) && fx > 0) {
                s.displayCost = s.cost * fx;
                anyConverted = true;
            } else if ("CNY".equals(cur)) {
                s.displayCost = s.cost;
            } else {
                s.displayCost = null;
            }
            if (s.displayCost == null) {
                unconverted += s.cost;
            } else {
                totalCny += s.displayCost;
            }
            // row() 是快照：必须在币种与折算金额算完之后再取，否则 display_cost 永远不进结果
            sessions.add(s.row());
        }
        sessions.sort(Comparator.comparingDouble((Map<String, Object> m) ->
                m.get("display_cost") instanceof Number n ? n.doubleValue()
                        : ((Number) m.get("cost")).doubleValue()).reversed());

        long prompt = totals[3];
        long hit = totals[7];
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
        t.put("cost", Math.round(totalCny * 1_000_000d) / 1_000_000d);
        t.put("cost_currency", "CNY");
        Map<String, Object> byCur = new LinkedHashMap<>();
        costByCurrency.forEach((k, v) -> byCur.put(k, Math.round(v * 1_000_000d) / 1_000_000d));
        t.put("cost_by_currency", byCur);
        t.put("cost_unconverted", Math.round(unconverted * 1_000_000d) / 1_000_000d);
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
        return out;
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
        double cost;
        String currency;
        Double displayCost;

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
            m.put("cost", Math.round(cost * 1_000_000d) / 1_000_000d);
            m.put("currency", currency);
            m.put("display_cost", displayCost == null ? null : Math.round(displayCost * 1_000_000d) / 1_000_000d);
            m.put("compressions", compressions);
            m.put("tool_calls", toolCalls);
            m.put("tool_result_chars", toolChars);
            m.put("subagents", subagents);
            return m;
        }
    }
}
