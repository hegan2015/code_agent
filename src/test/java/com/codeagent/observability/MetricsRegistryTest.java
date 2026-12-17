package com.codeagent.observability;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricsRegistryTest {

    @Test
    @SuppressWarnings("unchecked")
    void countersGaugesTimersSnapshotAndSummary() {
        MetricsRegistry m = new MetricsRegistry();
        m.inc("agent.rounds");
        m.inc("agent.rounds");
        m.add("llm.tokens.prompt", 100, "model", "m1");
        m.add("llm.tokens.cached", 80, "model", "m1");
        m.add("llm.tokens.cache_miss", 20, "model", "m1");
        m.add("llm.cost", 0.5, "model", "m1", "kind", "turn");
        m.gauge("queue.depth", 3);
        m.observeMs("llm.ttft_ms", 120, "model", "m1");
        m.observeMs("llm.ttft_ms", 80, "model", "m1");
        m.observeMs("llm.ttft_ms", -5, "model", "m1");
        m.observeMs("llm.ttft_ms", Double.NaN, "model", "m1");

        Map<String, Object> snap = m.snapshot();
        Map<String, Object> counters = (Map<String, Object>) snap.get("counters");
        assertEquals(2L, counters.get("agent.rounds"));
        assertEquals(100L, counters.get("llm.tokens.prompt{model=m1}"));
        assertEquals(0.5, counters.get("llm.cost{model=m1,kind=turn}"));
        assertEquals(3L, ((Map<String, Object>) snap.get("gauges")).get("queue.depth"));

        Map<String, Object> timers = (Map<String, Object>) snap.get("timers");
        Map<String, Object> ttft = (Map<String, Object>) timers.get("llm.ttft_ms{model=m1}");
        assertEquals(2, ttft.get("count"));
        assertEquals(100.0, ttft.get("avg_ms"));
        assertEquals(80.0, ttft.get("min_ms"));
        assertEquals(120.0, ttft.get("max_ms"));
        assertEquals(80.0, ttft.get("p50_ms"));

        assertEquals(100.0, m.counterTotal("llm.tokens.prompt"));
        Map<String, Object> agg = m.timerAggregate("llm.ttft_ms");
        assertEquals(2L, agg.get("count"));
        assertEquals(100.0, agg.get("avg_ms"));
    }

    @Test
    void prometheusExpositionIsWellFormed() {
        MetricsRegistry m = new MetricsRegistry();
        m.add("llm.tokens.prompt", 42, "model", "deepseek");
        m.inc("tool.calls", "tool", "Bash", "ok", "true");
        m.gauge("queue.depth", 1);
        m.observeMs("tool.duration_ms", 15, "tool", "Bash");
        m.observeMs("tool.duration_ms", 25, "tool", "Read");

        String text = m.prometheus();
        assertTrue(text.contains("# TYPE llm_tokens_prompt counter"), text);
        assertTrue(text.contains("llm_tokens_prompt{model=\"deepseek\"} 42.0"), text);
        assertTrue(text.contains("tool_calls{tool=\"Bash\",ok=\"true\"} 1.0"), text);
        assertTrue(text.contains("# TYPE queue_depth gauge"), text);
        assertTrue(text.contains("# TYPE tool_duration_ms summary"), text);
        assertTrue(text.contains("tool_duration_ms_count{tool=\"Bash\"} 1"), text);
        assertTrue(text.contains("tool_duration_ms_sum{tool=\"Read\"} 25.0"), text);
        assertTrue(text.contains("codeagent_uptime_seconds "), text);
        assertTrue(new MetricsRegistry().prometheus().contains("codeagent_uptime_seconds "),
                "空注册表也应输出运行时长，避免 Prometheus 抓到空体");
    }
}
