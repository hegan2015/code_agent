package com.codeagent.observability;

import java.math.BigDecimal;
import java.util.Arrays;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.DoubleAdder;

/**
 * 零依赖进程内指标注册表：计数器 / 仪表 / 耗时直方图（含 p50/p95/p99 与有界蓄水池）。
 * 不引入 Micrometer（离线仓库无与 Spring Boot 3.5 匹配版本），但保留 Prometheus 文本输出。
 */
@Component
public class MetricsRegistry {

    private static final int RESERVOIR = 512;

    private record Key(String name, List<String> labelPairs) {
    }

    private static final class Histogram {
        private int count;
        private double sum;
        private double min = Double.MAX_VALUE;
        private double max;
        private final double[] reservoir = new double[RESERVOIR];
        private int next;
        private int filled;

        synchronized void add(double v) {
            if (!Double.isFinite(v) || v < 0) {
                return;
            }
            count++;
            sum += v;
            min = Math.min(min, v);
            max = Math.max(max, v);
            reservoir[next] = v;
            next = (next + 1) % RESERVOIR;
            if (filled < RESERVOIR) {
                filled++;
            }
        }

        synchronized Map<String, Object> snapshot() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("count", count);
            m.put("sum_ms", round(sum));
            m.put("avg_ms", count == 0 ? 0.0 : round(sum / count));
            m.put("min_ms", count == 0 ? 0.0 : round(min));
            m.put("max_ms", count == 0 ? 0.0 : round(max));
            m.put("p50_ms", round(percentile(0.50)));
            m.put("p95_ms", round(percentile(0.95)));
            m.put("p99_ms", round(percentile(0.99)));
            return m;
        }

        synchronized double percentile(double p) {
            if (filled == 0) {
                return 0;
            }
            double[] copy = new double[filled];
            System.arraycopy(reservoir, 0, copy, 0, filled);
            Arrays.sort(copy);
            int idx = (int) Math.ceil(p * filled) - 1;
            return copy[Math.max(0, Math.min(filled - 1, idx))];
        }

        synchronized long count() {
            return count;
        }

        synchronized double sum() {
            return sum;
        }

        private static double round(double v) {
            return Math.round(v * 100.0) / 100.0;
        }
    }

    private final long startedAtMs = System.currentTimeMillis();
    private final ConcurrentHashMap<Key, DoubleAdder> counters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Key, AtomicReference<Double>> gauges = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Key, Histogram> timers = new ConcurrentHashMap<>();

    private static Key key(String name, String... tags) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("指标名不能为空");
        }
        if (tags == null || tags.length == 0) {
            return new Key(name, List.of());
        }
        List<String> pairs = new ArrayList<>(tags.length);
        for (int i = 0; i + 1 < tags.length; i += 2) {
            if (tags[i] != null && tags[i + 1] != null) {
                pairs.add(tags[i]);
                pairs.add(tags[i + 1]);
            }
        }
        return new Key(name, List.copyOf(pairs));
    }

    public void inc(String name, String... tags) {
        add(name, 1.0, tags);
    }

    public void add(String name, double delta, String... tags) {
        counters.computeIfAbsent(key(name, tags), k -> new DoubleAdder()).add(delta);
    }

    /** 金额类计数器统一用十进制转 double 入账，避免调用方浮点累加误差进入指标。 */
    public void add(String name, BigDecimal delta, String... tags) {
        if (delta != null) {
            add(name, delta.doubleValue(), tags);
        }
    }

    public void gauge(String name, double value, String... tags) {
        gauges.computeIfAbsent(key(name, tags), k -> new AtomicReference<>(0.0)).set(value);
    }

    /** 记录一次毫秒耗时（负数/NaN 忽略）。 */
    public void observeMs(String name, double ms, String... tags) {
        timers.computeIfAbsent(key(name, tags), k -> new Histogram()).add(ms);
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("uptime_s", (System.currentTimeMillis() - startedAtMs) / 1000);
        Map<String, Object> c = new TreeMap<>();
        counters.forEach((k, v) -> c.put(display(k), num(v.sum())));
        out.put("counters", c);
        Map<String, Object> g = new TreeMap<>();
        gauges.forEach((k, v) -> g.put(display(k), num(v.get())));
        out.put("gauges", g);
        Map<String, Object> t = new TreeMap<>();
        timers.forEach((k, v) -> t.put(display(k), v.snapshot()));
        out.put("timers", t);
        return out;
    }

    /** 按指标名前缀聚合计数（忽略标签），供摘要与面板使用。 */
    public double counterTotal(String namePrefix) {
        double sum = 0;
        for (Map.Entry<Key, DoubleAdder> e : counters.entrySet()) {
            if (e.getKey().name().equals(namePrefix)) {
                sum += e.getValue().sum();
            }
        }
        return sum;
    }

    /** 按指标名前缀聚合耗时（跨标签合并蓄水池近似：按 count 加权平均，分位取最大 count 序列）。 */
    public Map<String, Object> timerAggregate(String name) {
        List<Histogram> hits = new ArrayList<>();
        for (Map.Entry<Key, Histogram> e : timers.entrySet()) {
            if (e.getKey().name().equals(name)) {
                hits.add(e.getValue());
            }
        }
        if (hits.isEmpty()) {
            return Map.of("count", 0, "avg_ms", 0.0, "p50_ms", 0.0, "p95_ms", 0.0, "p99_ms", 0.0);
        }
        Histogram largest = hits.get(0);
        double totalCount = 0;
        double totalSum = 0;
        for (Histogram h : hits) {
            totalCount += h.count();
            totalSum += h.sum();
            if (h.count() > largest.count()) {
                largest = h;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", (long) totalCount);
        out.put("avg_ms", totalCount == 0 ? 0.0 : Math.round(totalSum / totalCount * 100.0) / 100.0);
        out.put("p50_ms", Math.round(largest.percentile(0.50) * 100.0) / 100.0);
        out.put("p95_ms", Math.round(largest.percentile(0.95) * 100.0) / 100.0);
        out.put("p99_ms", Math.round(largest.percentile(0.99) * 100.0) / 100.0);
        return out;
    }

    /** Prometheus 文本格式（counter / gauge / summary），空注册表也输出进程运行时长，避免抓取到空体。 */
    public String prometheus() {
        StringBuilder sb = new StringBuilder();
        long uptimeSec = Math.max(0, (System.currentTimeMillis() - startedAtMs) / 1000);
        sb.append("# TYPE codeagent_uptime_seconds gauge\n");
        sb.append("codeagent_uptime_seconds ").append(uptimeSec).append('\n');
        Map<String, List<String>> counterFamilies = new TreeMap<>();
        counters.forEach((k, v) -> counterFamilies
                .computeIfAbsent(promName(k.name()), x -> new ArrayList<>())
                .add(promLabels(k) + " " + v.sum()));
        counterFamilies.forEach((name, lines) -> {
            sb.append("# TYPE ").append(name).append(" counter\n");
            lines.forEach(l -> sb.append(name).append(l).append('\n'));
        });
        Map<String, List<String>> gaugeFamilies = new TreeMap<>();
        gauges.forEach((k, v) -> gaugeFamilies
                .computeIfAbsent(promName(k.name()), x -> new ArrayList<>())
                .add(promLabels(k) + " " + v.get()));
        gaugeFamilies.forEach((name, lines) -> {
            sb.append("# TYPE ").append(name).append(" gauge\n");
            lines.forEach(l -> sb.append(name).append(l).append('\n'));
        });
        Map<String, List<Histogram>> timerFamilies = new TreeMap<>();
        Map<String, List<Key>> timerKeys = new TreeMap<>();
        timers.forEach((k, h) -> {
            String n = promName(k.name());
            timerFamilies.computeIfAbsent(n, x -> new ArrayList<>()).add(h);
            timerKeys.computeIfAbsent(n, x -> new ArrayList<>()).add(k);
        });
        timerFamilies.forEach((name, list) -> {
            sb.append("# TYPE ").append(name).append(" summary\n");
            for (int i = 0; i < list.size(); i++) {
                Histogram h = list.get(i);
                String labels = promLabels(timerKeys.get(name).get(i));
                sb.append(name).append("_count").append(labels).append(" ").append(h.count()).append('\n');
                sb.append(name).append("_sum").append(labels).append(" ").append(h.sum()).append('\n');
            }
        });
        return sb.toString();
    }

    private static String display(Key k) {
        if (k.labelPairs().isEmpty()) {
            return k.name();
        }
        StringBuilder sb = new StringBuilder(k.name()).append('{');
        for (int i = 0; i + 1 < k.labelPairs().size(); i += 2) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(k.labelPairs().get(i)).append('=').append(k.labelPairs().get(i + 1));
        }
        return sb.append('}').toString();
    }

    private static String promName(String raw) {
        String n = raw.replaceAll("[^a-zA-Z0-9_]", "_");
        if (n.isEmpty() || Character.isDigit(n.charAt(0))) {
            n = "_" + n;
        }
        return n;
    }

    private static String promLabels(Key k) {
        if (k.labelPairs().isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i + 1 < k.labelPairs().size(); i += 2) {
            if (i > 0) {
                sb.append(',');
            }
            String v = k.labelPairs().get(i + 1).replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
            sb.append(k.labelPairs().get(i)).append("=\"").append(v).append('"');
        }
        return sb.append('}').toString();
    }

    private static Object num(double v) {
        if (Double.isFinite(v) && v == Math.rint(v) && Math.abs(v) < 9e15) {
            return (long) v;
        }
        return Math.round(v * 10000.0) / 10000.0;
    }

    /** 测试与调试：清空所有指标。 */
    public void reset() {
        counters.clear();
        gauges.clear();
        timers.clear();
    }

    public Map<String, Object> snapshotForTests() {
        return Collections.unmodifiableMap(snapshot());
    }
}
