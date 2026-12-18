package com.codeagent.context;

import com.codeagent.config.AppProps;
import com.codeagent.util.Json;
import com.codeagent.util.Money;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单价表。仓库外配置，取不到就只报 token，绝不猜价（红线 16）。
 */
@Component
public class PricingTable {

    public record Price(BigDecimal input, BigDecimal inputCacheHit, BigDecimal output, boolean cacheConfigured) {
        public Price {
            input = Money.safe(input);
            inputCacheHit = Money.safe(inputCacheHit);
            output = Money.safe(output);
        }
    }

    public record Lookup(Price price, String currency, String warning, boolean stale) {
    }

    private final AppProps props;

    public PricingTable(AppProps props) {
        this.props = props;
    }

    public Path file() {
        return Path.of(props.getPricingFile());
    }

    @SuppressWarnings("unchecked")
    public Lookup lookup(String model) {
        Path f = file();
        if (!Files.exists(f)) {
            return new Lookup(null, null, "未配置单价（" + f + " 不存在），无法折算金额；金额闸未生效", false);
        }
        Map<String, Object> root;
        try {
            root = Json.readMap(Files.readString(f));
        } catch (Exception e) {
            return new Lookup(null, null, "单价文件解析失败：" + e.getMessage() + "；金额闸未生效", false);
        }
        String currency = String.valueOf(root.getOrDefault("currency", ""));
        String unit = String.valueOf(root.getOrDefault("unit", ""));
        if (!"per_million_tokens".equals(unit)) {
            return new Lookup(null, currency, "单价量纲非法：" + unit + "（只支持 per_million_tokens）；金额闸未生效", false);
        }
        Object models = root.get("models");
        if (!(models instanceof Map<?, ?> mm) || !(mm.get(model) instanceof Map<?, ?> raw)) {
            return new Lookup(null, currency, "单价表无模型 " + model + "，无法折算金额；金额闸未生效", false);
        }
        Map<String, Object> m = (Map<String, Object>) raw;
        BigDecimal in = num(m.get("input"));
        BigDecimal out = num(m.get("output"));
        if (in == null || out == null) {
            return new Lookup(null, currency, "模型 " + model + " 的 input/output 单价缺失或非法；金额闸未生效", false);
        }
        BigDecimal hit = num(m.get("input_cache_hit"));
        boolean stale = false;
        String warning = null;
        Object fetched = root.get("fetched_at");
        if (fetched instanceof String ds) {
            try {
                long days = ChronoUnit.DAYS.between(LocalDate.parse(ds), LocalDate.now());
                if (days > 30) {
                    stale = true;
                    warning = "单价 fetched_at=" + ds + " 已超 30 天，金额按过期单价估算";
                }
            } catch (Exception e) {
                warning = "单价 fetched_at 非法：" + ds;
            }
        } else {
            warning = "单价缺 fetched_at，无法判断是否过期";
        }
        if (!(root.get("source") instanceof String src) || src.isBlank()) {
            warning = (warning == null ? "" : warning + "；") + "单价缺 source，来源不可复核";
        }
        if (hit == null) {
            warning = (warning == null ? "" : warning + "；") + "未配缓存价，全部输入按未命中计，金额偏高";
        }
        return new Lookup(new Price(in, hit == null ? in : hit, out, hit != null), currency, warning, stale);
    }

    /** 旧轨迹未记录币种时的兜底口径；单价表未声明则返回 null（不猜）。 */
    public String legacyCurrency() {
        Path f = file();
        if (!Files.exists(f)) {
            return null;
        }
        try {
            Map<String, Object> root = Json.readMap(Files.readString(f));
            Object v = root.get("legacy_currency");
            return v instanceof String s && !s.isBlank() ? s : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 历史 USD 金额的展示折算汇率；未声明返回 0（不做折算，不猜汇率）。 */
    public BigDecimal fxUsdCny() {
        Path f = file();
        if (!Files.exists(f)) {
            return Money.ZERO;
        }
        try {
            BigDecimal v = num(Json.readMap(Files.readString(f)).get("fx_usd_cny"));
            return v != null && v.signum() > 0 ? v : Money.ZERO;
        } catch (Exception e) {
            return Money.ZERO;
        }
    }

    private BigDecimal num(Object o) {
        return Money.of(o);
    }

    public Map<String, Object> describe(String model) {
        Lookup l = lookup(model);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("file", file().toString());
        m.put("configured", l.price() != null);
        m.put("currency", l.currency());
        m.put("stale", l.stale());
        m.put("warning", l.warning());
        if (l.price() != null) {
            m.put("input", l.price().input());
            m.put("input_cache_hit", l.price().inputCacheHit());
            m.put("output", l.price().output());
            m.put("unit", "per_million_tokens");
        }
        return m;
    }
}
