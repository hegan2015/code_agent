package com.codeagent.usage;

import com.codeagent.config.AppProps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UsageServiceTest {

    @TempDir
    Path temp;

    private AppProps props() throws Exception {
        AppProps props = new AppProps();
        props.setHome(temp.toString());
        Path pricing = temp.resolve("pricing.json");
        Files.writeString(pricing, """
                {"currency":"CNY","unit":"per_million_tokens","legacy_currency":"CNY","fx_usd_cny":7.2,
                 "source":"test","fetched_at":"2026-12-01","models":{}}
                """);
        props.setPricingFile(pricing.toString());
        return props;
    }

    @SuppressWarnings("unchecked")
    private UsageService service() throws Exception {
        Path dir = Files.createDirectories(temp.resolve("sessions/p/ws"));
        Files.writeString(dir.resolve("s_1.jsonl"), """
                {"event":"result","ts":"2026-12-01T10:00:00Z","rounds":3,"prompt_tokens":1000,"completion_tokens":100,"cache_hit_tokens":800,"cache_miss_tokens":200,"cost_total":0.5}
                {"event":"tool_call","ts":"2026-12-01T10:00:01Z","name":"ReadFile","args":"{\\"path\\":\\"a.java\\"}"}
                {"event":"tool_result","ts":"2026-12-01T10:00:02Z","text":"xxxxx"}
                {"event":"compressed","ts":"2026-12-01T10:00:03Z"}
                {"event":"result","ts":"2026-12-01T10:01:00Z","rounds":5,"prompt_tokens":2000,"completion_tokens":200,"cache_hit_tokens":1600,"cache_miss_tokens":400,"cost_total":1.0}
                {"event":"tool_call","ts":"2026-12-01T10:01:01Z","name":"Bash","args":"{}"}
                """);
        return new UsageService(props(), new com.codeagent.context.PricingTable(props()));
    }

    @Test
    void aggregatesCumulativeFieldsByMaxAndCountersBySum() throws Exception {
        Map<String, Object> out = service().summary(30);
        List<Map<String, Object>> sessions = (List<Map<String, Object>>) out.get("sessions");
        assertEquals(1, sessions.size());
        Map<String, Object> s = sessions.get(0);
        assertEquals(1.0, ((Number) s.get("cost")).doubleValue(), 1e-9, "cost_total 必须取累计最大值");
        assertEquals(5L, ((Number) s.get("rounds")).longValue(), "rounds 取累计最大值");
        assertEquals(3000L, ((Number) s.get("prompt_tokens")).longValue(), "token 必须逐轮求和");
        assertEquals(2L, ((Number) s.get("tool_calls")).longValue());
        assertEquals(1L, ((Number) s.get("compressions")).longValue());
        assertEquals(0.8, ((Number) s.get("cache_hit_rate")).doubleValue(), 1e-9);

        Map<String, Object> totals = (Map<String, Object>) out.get("totals");
        assertEquals(1L, ((Number) totals.get("sessions")).longValue());
        assertEquals(1.0, ((Number) totals.get("cost")).doubleValue(), 1e-9);
        List<Map<String, Object>> reads = (List<Map<String, Object>>) out.get("top_read_files");
        assertEquals("a.java", reads.get(0).get("path"));
        assertTrue(out.get("generated_at") instanceof String);
    }

    @Test
    @SuppressWarnings("unchecked")
    void convertsUsdSessionsAndKeepsUnconvertibleSeparate() throws Exception {
        Path dir = Files.createDirectories(temp.resolve("sessions/p/ws2"));
        Files.writeString(dir.resolve("s_usd.jsonl"), """
                {"event":"result","ts":"2026-12-02T10:00:00Z","rounds":2,"prompt_tokens":10,"completion_tokens":1,"cost_total":2.0,"currency":"USD"}
                """);
        Files.writeString(dir.resolve("s_mixed.jsonl"), """
                {"event":"result","ts":"2026-12-02T11:00:00Z","rounds":2,"prompt_tokens":10,"completion_tokens":1,"cost_total":3.0,"currency":"MIXED"}
                """);
        Map<String, Object> out = new UsageService(props(), new com.codeagent.context.PricingTable(props()))
                .summary(30);
        Map<String, Object> totals = (Map<String, Object>) out.get("totals");
        assertEquals(2.0 * 7.2, ((Number) totals.get("cost")).doubleValue(), 1e-6, "USD 必须按 fx 折算后计入");
        assertEquals(3.0, ((Number) totals.get("cost_unconverted")).doubleValue(), 1e-6,
                "缺分币种明细的 MIXED 不硬凑进总额");
        assertEquals(7.2, ((Number) totals.get("fx_usd_cny")).doubleValue(), 1e-9);
        Map<String, Object> byCur = (Map<String, Object>) totals.get("cost_by_currency");
        assertEquals(2.0, ((Number) byCur.get("USD")).doubleValue(), 1e-9, "原币金额也要留档");

        List<Map<String, Object>> rows = (List<Map<String, Object>>) out.get("sessions");
        Map<String, Object> usd = rows.stream().filter(r -> "s_usd".equals(r.get("id"))).findFirst().orElseThrow();
        assertEquals(2.0 * 7.2, ((Number) usd.get("display_cost")).doubleValue(), 1e-6,
                "会话行必须带折算金额：row() 是快照，取早了 display_cost 永远为空");
        Map<String, Object> mixed = rows.stream().filter(r -> "s_mixed".equals(r.get("id"))).findFirst().orElseThrow();
        assertNull(mixed.get("display_cost"), "不可折算的会话不硬凑金额");
        assertEquals("s_usd", rows.get(0).get("id"), "排序按折算后金额，USD 会话应排在 MIXED 之前");
    }

    @Test
    @SuppressWarnings("unchecked")
    void countsReadsWhenArgsAreObjectNotJsonString() throws Exception {
        Path dir = Files.createDirectories(temp.resolve("sessions/p/ws3"));
        Files.writeString(dir.resolve("s_obj.jsonl"), """
                {"event":"tool_call","ts":"2026-12-03T10:00:00Z","name":"ReadFile","args":{"path":"src/B.java"}}
                {"event":"tool_call","ts":"2026-12-03T10:00:01Z","name":"ReadFile","args":{"path":"src/B.java"}}
                """);
        Map<String, Object> out = new UsageService(props(), new com.codeagent.context.PricingTable(props()))
                .summary(30);
        List<Map<String, Object>> reads = (List<Map<String, Object>>) out.get("top_read_files");
        assertEquals("src/B.java", reads.get(0).get("path"));
        assertEquals(2, ((Number) reads.get(0).get("reads")).intValue());
    }
}
