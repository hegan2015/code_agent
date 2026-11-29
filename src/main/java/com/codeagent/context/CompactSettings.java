package com.codeagent.context;

import com.codeagent.config.SettingsStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Map;

/** compact 设置段：enabled 开关与 evict/summary 阈值覆盖（项目级优先用户级，非法值忽略并告警）。 */
public record CompactSettings(boolean enabled, double evictRatio, double summaryRatio) {

    private static final Logger log = LoggerFactory.getLogger(CompactSettings.class);

    /** 读取 compact 段并校验覆盖值：0.5..0.95 且 evict < summary，违规回退 props 默认。 */
    public static CompactSettings resolve(SettingsStore settings, Path workspace,
                                          double defaultEvict, double defaultSummary) {
        Map<String, Object> sec = settings.section(workspace, "compact");
        boolean enabled = parseEnabled(sec.get("enabled"));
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
        return new CompactSettings(enabled, evict, summary);
    }

    /** enabled 默认 true，只认布尔或 "true"/"false" 字符串，其余忽略。 */
    private static boolean parseEnabled(Object o) {
        if (o instanceof Boolean b) {
            return b;
        }
        if (o instanceof String s && ("true".equalsIgnoreCase(s) || "false".equalsIgnoreCase(s))) {
            return Boolean.parseBoolean(s);
        }
        return true;
    }

    /** 阈值覆盖须为 0.5..0.95 的数值，非法忽略并 warn。 */
    private static double ratio(Object o, double fallback, String key) {
        if (o == null) {
            return fallback;
        }
        if (o instanceof Number n) {
            double v = n.doubleValue();
            if (v >= 0.5 && v <= 0.95) {
                return v;
            }
        }
        log.warn("compact.{} 非法（{}），须为 0.5..0.95 的数值，忽略并改用默认 {}", key, o, fallback);
        return fallback;
    }
}