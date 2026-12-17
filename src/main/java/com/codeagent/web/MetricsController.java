package com.codeagent.web;

import com.codeagent.observability.MetricsRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 进程内结构化运行指标：/api/metrics（JSON，含摘要）与 /api/metrics/prometheus（文本抓取）。 */
@RestController
@RequestMapping("/api")
public class MetricsController {

    private final MetricsRegistry metrics;

    public MetricsController(MetricsRegistry metrics) {
        this.metrics = metrics;
    }

    @GetMapping("/metrics")
    public Map<String, Object> metrics() {
        Map<String, Object> out = new LinkedHashMap<>(metrics.snapshot());
        out.put("summary", summary());
        return out;
    }

    @GetMapping(value = "/metrics/prometheus", produces = "text/plain;version=0.0.4;charset=utf-8")
    public String prometheus() {
        return metrics.prometheus();
    }

    private Map<String, Object> summary() {
        Map<String, Object> s = new LinkedHashMap<>();
        double prompt = metrics.counterTotal("llm.tokens.prompt");
        double cached = metrics.counterTotal("llm.tokens.cached");
        double miss = metrics.counterTotal("llm.tokens.cache_miss");
        double completion = metrics.counterTotal("llm.tokens.completion");
        double denom = cached + miss;
        s.put("rounds", (long) metrics.counterTotal("agent.rounds"));
        s.put("llm_calls", (long) metrics.counterTotal("llm.calls"));
        s.put("prompt_tokens", (long) prompt);
        s.put("completion_tokens", (long) completion);
        s.put("cached_tokens", (long) cached);
        s.put("cache_hit_ratio", denom > 0 ? Math.round(cached / denom * 10000.0) / 10000.0 : null);
        s.put("ttft", metrics.timerAggregate("llm.ttft_ms"));
        s.put("llm_latency", metrics.timerAggregate("llm.latency_ms"));
        s.put("tool_calls", (long) metrics.counterTotal("tool.calls"));
        s.put("tool_latency", metrics.timerAggregate("tool.duration_ms"));
        s.put("compactions", (long) metrics.counterTotal("context.compactions"));
        s.put("no_progress_warns", (long) metrics.counterTotal("agent.no_progress_warns"));
        s.put("no_progress_blocks", (long) metrics.counterTotal("agent.no_progress_blocks"));
        return s;
    }
}
