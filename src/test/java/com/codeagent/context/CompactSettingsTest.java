package com.codeagent.context;

import com.codeagent.config.SettingsStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CompactSettingsTest {

    private static CompactSettings base() {
        return new CompactSettings(true, 0.55, 0.85, true);
    }

    @Test
    void warmCacheDelaysEvictionAndCostSensitivityAmplifies() {
        CompactSettings plain = base().adapt(8000, 10000, 0.40, BigDecimal.ZERO);
        CompactSettings costly = base().adapt(8000, 10000, 0.40, BigDecimal.ONE);
        assertTrue(plain.evictRatio() > 0.55, "暖缓存应推迟驱逐：" + plain);
        assertTrue(costly.evictRatio() > plain.evictRatio(), "成本敏感会话应推迟更多：" + costly + " vs " + plain);
        assertTrue(plain.evictRatio() < plain.summaryRatio(), "evict 必须小于 summary：" + plain);
        assertEquals(0.85, plain.summaryRatio());
        assertTrue(plain.evictRatio() <= 0.95 && plain.evictRatio() >= 0.5);
    }

    @Test
    void warmCacheDoesNotDelayWhenPressureNearSummary() {
        CompactSettings high = base().adapt(9000, 10000, 0.80, BigDecimal.ONE);
        assertEquals(0.55, high.evictRatio(), "接近摘要阈值时不应再推迟驱逐：" + high);
    }

    @Test
    void coldCacheEvictsEarlierAndLowersSummaryUnderPressure() {
        CompactSettings normal = base().adapt(500, 10000, 0.40, BigDecimal.ZERO);
        CompactSettings costly = base().adapt(500, 10000, 0.40, BigDecimal.ONE);
        assertTrue(normal.evictRatio() < 0.55, "冷缓存应更早驱逐：" + normal);
        assertTrue(costly.evictRatio() < normal.evictRatio(), "成本敏感会话冷缓存下应更早驱逐：" + costly);
        CompactSettings pressure = base().adapt(500, 10000, 0.78, BigDecimal.ONE);
        assertTrue(pressure.summaryRatio() < 0.85, "压力逼近摘要阈值时应提前摘要：" + pressure);
        assertTrue(pressure.evictRatio() < pressure.summaryRatio(), "始终满足 evict < summary：" + pressure);
        assertTrue(pressure.evictRatio() >= 0.5 && pressure.summaryRatio() <= 0.95);
    }

    @Test
    void insufficientSampleOrDisabledReturnsBaseline() {
        assertEquals(base(), base().adapt(0, 0, 0.4, BigDecimal.ONE));
        assertEquals(base(), base().adapt(1900, 1999, 0.4, BigDecimal.ONE));
        CompactSettings off = new CompactSettings(true, 0.55, 0.85, false);
        assertEquals(off, off.adapt(9000, 10000, 0.40, BigDecimal.ONE));
    }

    @Test
    void adaptKeepsInvariantsOnExtremeOverrides() {
        CompactSettings tight = new CompactSettings(true, 0.60, 0.62, true);
        CompactSettings warm = tight.adapt(10000, 10000, 0.10, BigDecimal.ONE);
        assertTrue(warm.evictRatio() < warm.summaryRatio(), "极端基线也要保持 evict < summary：" + warm);
        CompactSettings cold = tight.adapt(0, 10000, 0.61, BigDecimal.ONE);
        assertTrue(cold.evictRatio() >= 0.5 && cold.evictRatio() < cold.summaryRatio()
                && cold.summaryRatio() <= 0.95, "极端基线冷缓存结果应合法：" + cold);
    }

    @Test
    void resolveParsesAdaptiveFlagAndInvalidValuesFallback() {
        SettingsStore settings = mock(SettingsStore.class);
        when(settings.section(any(), eq("compact"))).thenReturn(Map.of("adaptive", false, "enabled", "false"));
        CompactSettings cfg = CompactSettings.resolve(settings, Path.of("/tmp/ws"), 0.55, 0.85, true);
        assertFalse(cfg.enabled());
        assertFalse(cfg.adaptive());
        assertEquals(0.55, cfg.evictRatio());
        assertEquals(0.85, cfg.summaryRatio());

        when(settings.section(any(), eq("compact"))).thenReturn(Map.of("adaptive", "maybe"));
        CompactSettings fallback = CompactSettings.resolve(settings, Path.of("/tmp/ws"), 0.55, 0.85, true);
        assertTrue(fallback.adaptive(), "非法 adaptive 回退默认");
    }
}
