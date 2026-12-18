package com.codeagent.context;

import com.codeagent.config.SettingsStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.Map;

/** compact 设置段：enabled/adaptive 开关与 evict/summary 阈值覆盖（项目级优先用户级，非法值忽略并告警）。 */
public record CompactSettings(boolean enabled, double evictRatio, double summaryRatio, boolean adaptive) {

    private static final Logger log = LoggerFactory.getLogger(CompactSettings.class);

    /** 自适应样本门槛：累计 prompt 不足该值时不调阈值，避免冷启动抖动。 */
    static final long MIN_SAMPLE_TOKENS = 2000;
    static final double MIN_RATIO = 0.5;
    static final double MAX_RATIO = 0.95;

    /** 读取 compact 段并校验覆盖值：0.5..0.95 且 evict < summary，违规回退 props 默认。 */
    public static CompactSettings resolve(SettingsStore settings, Path workspace,
                                          double defaultEvict, double defaultSummary) {
        return resolve(settings, workspace, defaultEvict, defaultSummary, true);
    }

    public static CompactSettings resolve(SettingsStore settings, Path workspace,
                                          double defaultEvict, double defaultSummary,
                                          boolean defaultAdaptive) {
        Map<String, Object> sec = settings.section(workspace, "compact");
        boolean enabled = parseBool(sec.get("enabled"), true, "enabled");
        boolean adaptive = parseBool(sec.get("adaptive"), defaultAdaptive, "adaptive");
        double evict = ratio(sec.get("evict_ratio"), defaultEvict, "evict_ratio");
        double summary = ratio(sec.get("summary_ratio"), defaultSummary, "summary_ratio");
        if (evict >= summary) {
            if (sec.containsKey("evict_ratio") || sec.containsKey("summary_ratio")) {
                log.warn("compact 阈值配置非法：evict_ratio={} 须小于 summary_ratio={}，忽略覆盖改用默认 {}/{}",
                        evict, summary, defaultEvict, defaultSummary);
            }
            evict = defaultEvict;
            summary = defaultSummary;
        }
        return new CompactSettings(enabled, evict, summary, adaptive);
    }

    /**
     * 阈值自适应：在配置基线之上按会话信号微调，结果始终落在 [0.5, 0.95] 且 evict < summary。
     * 缓存命中率高（≥0.5）时改写历史会打断服务端前缀缓存，未逼近摘要阈值则推迟驱逐，成本敏感时推迟更多；
     * 命中率低（<0.2）时更早分级驱逐腾预算，窗口压力逼近摘要阈值时同步提前摘要；
     * 样本不足（累计 prompt 未达门槛）或 adaptive=false 时原样返回。
     */
    public CompactSettings adapt(long cacheHitTokens, long promptTokens, double ratio, BigDecimal sessionCost) {
        if (!adaptive || promptTokens < MIN_SAMPLE_TOKENS) {
            return this;
        }
        double hitRate = clamp(cacheHitTokens / (double) promptTokens, 0, 1);
        double cost = sessionCost == null ? 0d : sessionCost.doubleValue();
        double sensitivity = clamp(cost, 0, 1);
        double evict = evictRatio;
        double summary = summaryRatio;
        if (hitRate >= 0.5) {
            double confidence = Math.min(1.0, (hitRate - 0.5) / 0.4);
            double headroom = summary - 0.08 - ratio;
            if (headroom > 0.05) {
                double delta = 0.08 * confidence * (0.5 + 0.5 * sensitivity);
                evict = Math.min(Math.max(MIN_RATIO, summary - 0.05), evict + delta);
            }
        } else if (hitRate < 0.2) {
            double coldness = Math.min(1.0, (0.2 - hitRate) / 0.2);
            double weight = (coldness >= 0.5 ? 1.0 : 0.5) * (0.5 + 0.5 * sensitivity);
            evict = Math.max(MIN_RATIO, evict - 0.05 * weight);
            if (ratio >= summary - 0.10) {
                summary = Math.max(0.60, summary - 0.05);
            }
        }
        evict = round2(clamp(evict, MIN_RATIO, MAX_RATIO));
        summary = round2(clamp(summary, MIN_RATIO, MAX_RATIO));
        if (evict >= summary) {
            evict = round2(Math.max(MIN_RATIO, summary - 0.05));
        }
        return new CompactSettings(enabled, evict, summary, adaptive);
    }

    /** 布尔只认布尔或 "true"/"false" 字符串，其余回退默认。 */
    private static boolean parseBool(Object o, boolean fallback, String key) {
        if (o instanceof Boolean b) {
            return b;
        }
        if (o instanceof String s && ("true".equalsIgnoreCase(s) || "false".equalsIgnoreCase(s))) {
            return Boolean.parseBoolean(s);
        }
        if (o != null) {
            log.warn("compact.{} 非法（{}），须为布尔，忽略并改用默认 {}", key, o, fallback);
        }
        return fallback;
    }

    /** 阈值覆盖须为 0.5..0.95 的数值，非法忽略并 warn。 */
    private static double ratio(Object o, double fallback, String key) {
        if (o == null) {
            return fallback;
        }
        if (o instanceof Number n) {
            double v = n.doubleValue();
            if (v >= MIN_RATIO && v <= MAX_RATIO) {
                return v;
            }
        }
        log.warn("compact.{} 非法（{}），须为 0.5..0.95 的数值，忽略并改用默认 {}", key, o, fallback);
        return fallback;
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double round2(double v) {
        return Math.round(v * 100d) / 100d;
    }
}
