package com.codeagent.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 金额计算统一入口：金额与单价一律使用 BigDecimal，禁止浮点精确计算。
 */
public final class Money {

    public static final BigDecimal ZERO = BigDecimal.ZERO;

    public static final int SCALE = 8;

    private static final BigDecimal ONE_MILLION = BigDecimal.valueOf(1_000_000L);

    private Money() {
    }

    /** 按每百万 token 单价折算指定 token 数的金额。 */
    public static BigDecimal perMillion(BigDecimal pricePerMillion, long tokens) {
        return round(safe(pricePerMillion).multiply(BigDecimal.valueOf(tokens))
                .divide(ONE_MILLION, SCALE, RoundingMode.HALF_UP));
    }

    /** 按单价（每百万 token）与命中/未命中/输出 token 数计算金额。 */
    public static BigDecimal tokenCost(BigDecimal input, BigDecimal inputCacheHit, BigDecimal output,
                                       long hitTokens, long missTokens, long outputTokens) {
        BigDecimal total = safe(input).multiply(BigDecimal.valueOf(missTokens))
                .add(safe(inputCacheHit).multiply(BigDecimal.valueOf(hitTokens)))
                .add(safe(output).multiply(BigDecimal.valueOf(outputTokens)));
        return round(total.divide(ONE_MILLION, SCALE, RoundingMode.HALF_UP));
    }

    /** 两位金额相乘并按统一精度四舍五入。 */
    public static BigDecimal multiply(BigDecimal a, BigDecimal b) {
        return round(safe(a).multiply(safe(b)));
    }

    /** 除法并按统一精度四舍五入；除数为零返回零。 */
    public static BigDecimal divide(BigDecimal a, BigDecimal b) {
        if (b == null || b.signum() == 0) {
            return ZERO;
        }
        return round(safe(a).divide(b, SCALE, RoundingMode.HALF_UP));
    }

    public static BigDecimal round(BigDecimal v) {
        return v == null ? ZERO : v.setScale(SCALE, RoundingMode.HALF_UP);
    }

    public static BigDecimal round(BigDecimal v, int scale) {
        return v == null ? ZERO : v.setScale(scale, RoundingMode.HALF_UP);
    }

    public static BigDecimal safe(BigDecimal v) {
        return v == null ? ZERO : v;
    }

    public static boolean positive(BigDecimal v) {
        return v != null && v.signum() > 0;
    }

    /** 解析 JSON/配置中的金额值；无法解析返回 null，不做猜测。 */
    public static BigDecimal of(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof BigDecimal b) {
            return b;
        }
        if (o instanceof Number n) {
            try {
                return new BigDecimal(n.toString());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (o instanceof String s) {
            String t = s.trim();
            if (t.isEmpty()) {
                return null;
            }
            try {
                return new BigDecimal(t);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    public static BigDecimal of(Object o, BigDecimal fallback) {
        BigDecimal v = of(o);
        return v == null ? fallback : v;
    }

    /** 展示用纯文本数值：去掉无意义的尾随零，避免科学计数法。 */
    public static String plain(BigDecimal v) {
        if (v == null) {
            return "0";
        }
        BigDecimal stripped = v.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0, RoundingMode.UNNECESSARY).toPlainString()
                : stripped.toPlainString();
    }
}
