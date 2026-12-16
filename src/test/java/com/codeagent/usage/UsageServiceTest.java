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

    @Test
    @SuppressWarnings("unchecked")
    void aggregatesModelUsageIntentBucketsCompactionAndSubagentCost() throws Exception {
        AppProps props = props();
        Files.writeString(Path.of(props.getPricingFile()), """
                {"currency":"CNY","unit":"per_million_tokens","legacy_currency":"CNY","fx_usd_cny":7.2,
                 "source":"test","fetched_at":"2026-12-01",
                 "models":{"m-a":{"input":10,"input_cache_hit":1,"output":20},
                           "m-b":{"input":20,"output":40}}}
                """);
        Path dir = Files.createDirectories(temp.resolve("sessions/p/ws_new"));
        Files.writeString(dir.resolve("s_new.jsonl"), """
                {"event":"subagent_start","ts":"2026-12-04T10:00:00Z","task_id":"t1"}
                {"event":"model_usage","ts":"2026-12-04T10:00:01Z","round":1,"model":"m-a","kind":"turn","prompt_tokens":1000,"completion_tokens":100,"cache_hit_tokens":800,"cache_miss_tokens":200,"after_evict":false,"after_summary":false,"model_switched":false}
                {"event":"model_usage","ts":"2026-12-04T10:00:02Z","round":2,"model":"m-a","kind":"turn","prompt_tokens":2000,"completion_tokens":200,"cache_hit_tokens":1000,"cache_miss_tokens":1000,"after_evict":true,"after_summary":false,"model_switched":false}
                {"event":"model_usage","ts":"2026-12-04T10:00:03Z","round":2,"model":"m-b","kind":"compaction","prompt_tokens":500,"completion_tokens":50,"cache_hit_tokens":0,"cache_miss_tokens":500,"after_evict":false,"after_summary":true,"model_switched":false}
                {"event":"model_usage","ts":"2026-12-04T10:00:04Z","round":3,"model":"m-b","kind":"turn","prompt_tokens":400,"completion_tokens":40,"cache_hit_tokens":0,"cache_miss_tokens":400,"after_evict":true,"after_summary":true,"model_switched":true}
                {"event":"model_usage","ts":"2026-12-04T10:00:05Z","round":4,"model":"m-a","kind":"turn","prompt_tokens":1000,"completion_tokens":100,"cache_hit_tokens":500,"cache_miss_tokens":500,"after_evict":false,"after_summary":false,"model_switched":true}
                {"event":"result","ts":"2026-12-04T10:00:06Z","turn_rounds":3,"intent":"EDIT","prompt_tokens":1000,"completion_tokens":100,"cache_hit_tokens":800,"cache_miss_tokens":200,"cost_total":3.0,"currency":"CNY"}
                {"event":"result","ts":"2026-12-04T10:00:07Z","turn_rounds":10,"intent":"EDIT","prompt_tokens":2000,"completion_tokens":200,"cache_hit_tokens":1000,"cache_miss_tokens":1000,"cost_total":6.0,"currency":"CNY"}
                {"event":"result","ts":"2026-12-04T10:00:08Z","turn_rounds":50,"intent":"QUESTION","prompt_tokens":400,"completion_tokens":40,"cache_hit_tokens":0,"cache_miss_tokens":400,"cost_total":10.0,"currency":"CNY"}
                {"event":"subagent_done","ts":"2026-12-04T10:00:09Z","task_id":"t1","summary":{"status":"ok","cost":0.7,"currency":"CNY"}}
                {"event":"subagent_done","ts":"2026-12-04T10:00:10Z","task_id":"t2","summary":{"status":"ok","cost":1.0,"currency":"USD"}}
                {"event":"subagent_done","ts":"2026-12-04T10:00:11Z","task_id":"t3","summary":{"status":"ok"}}
                """);
        Map<String, Object> out = new UsageService(props, new com.codeagent.context.PricingTable(props)).summary(30);

        // 既有汇总口径不变：cost_total 取会话最后一次累计最大值，token 逐轮求和
        Map<String, Object> totals = (Map<String, Object>) out.get("totals");
        assertEquals(10.0, ((Number) totals.get("cost")).doubleValue(), 1e-6);
        assertEquals(3400L, ((Number) totals.get("prompt_tokens")).longValue());

        List<Map<String, Object>> byModel = (List<Map<String, Object>>) out.get("by_model");
        assertEquals(2, byModel.size());
        Map<String, Object> ma = byModel.get(0);
        assertEquals("m-a", ma.get("model"), "按 calls 降序");
        assertEquals(3L, ((Number) ma.get("calls")).longValue());
        assertEquals(4000L, ((Number) ma.get("prompt_tokens")).longValue());
        assertEquals(400L, ((Number) ma.get("completion_tokens")).longValue());
        assertEquals(2300L, ((Number) ma.get("cache_hit_tokens")).longValue());
        assertEquals(1700L, ((Number) ma.get("cache_miss_tokens")).longValue());
        assertEquals(0.575, ((Number) ma.get("cache_hit_rate")).doubleValue(), 1e-9);
        assertEquals(0.0273, ((Number) ma.get("cost")).doubleValue(), 1e-9);
        Map<String, Object> mb = byModel.get(1);
        assertEquals("m-b", mb.get("model"));
        assertEquals(2L, ((Number) mb.get("calls")).longValue());
        assertEquals(900L, ((Number) mb.get("prompt_tokens")).longValue());
        assertEquals(0.0216, ((Number) mb.get("cost")).doubleValue(), 1e-9,
                "未配 input_cache_hit 时按全部输入未命中计，与 PricingTable 口径一致");

        List<Map<String, Object>> byIntent = (List<Map<String, Object>>) out.get("by_intent");
        assertEquals(2, byIntent.size());
        Map<String, Object> edit = byIntent.get(0);
        assertEquals("EDIT", edit.get("intent"), "按 turns 降序");
        assertEquals(2L, ((Number) edit.get("turns")).longValue());
        assertEquals(13L, ((Number) edit.get("rounds")).longValue(), "turn_rounds 求和 3+10");
        assertEquals(3000L, ((Number) edit.get("prompt_tokens")).longValue());
        assertEquals(300L, ((Number) edit.get("completion_tokens")).longValue());
        assertEquals(0.6, ((Number) edit.get("cache_hit_rate")).doubleValue(), 1e-9);
        Map<String, Object> q = byIntent.get(1);
        assertEquals("QUESTION", q.get("intent"));
        assertEquals(1L, ((Number) q.get("turns")).longValue());
        assertEquals(50L, ((Number) q.get("rounds")).longValue());

        List<Map<String, Object>> buckets = (List<Map<String, Object>>) out.get("by_rounds_bucket");
        assertEquals(4, buckets.size());
        assertEquals("1-5", buckets.get(0).get("bucket"));
        assertEquals(1L, ((Number) buckets.get(0).get("turns")).longValue());
        assertEquals(1000L, ((Number) buckets.get(0).get("prompt_tokens")).longValue());
        assertEquals(200L, ((Number) buckets.get(0).get("cache_miss_tokens")).longValue());
        assertEquals(0.2941, ((Number) buckets.get(0).get("share")).doubleValue(), 1e-9);
        assertEquals("6-15", buckets.get(1).get("bucket"));
        assertEquals(2000L, ((Number) buckets.get(1).get("prompt_tokens")).longValue());
        assertEquals(1000L, ((Number) buckets.get(1).get("cache_miss_tokens")).longValue());
        assertEquals(0.5882, ((Number) buckets.get(1).get("share")).doubleValue(), 1e-9);
        assertEquals("16-40", buckets.get(2).get("bucket"));
        assertEquals(0L, ((Number) buckets.get(2).get("turns")).longValue());
        assertEquals(0.0, ((Number) buckets.get(2).get("share")).doubleValue(), 1e-9);
        assertEquals("41+", buckets.get(3).get("bucket"));
        assertEquals(1L, ((Number) buckets.get(3).get("turns")).longValue());
        assertEquals(400L, ((Number) buckets.get(3).get("prompt_tokens")).longValue());
        assertEquals(400L, ((Number) buckets.get(3).get("cache_miss_tokens")).longValue());
        assertEquals(0.1176, ((Number) buckets.get(3).get("share")).doubleValue(), 1e-9);

        Map<String, Object> compaction = (Map<String, Object>) out.get("compaction_cost");
        assertEquals(1L, ((Number) compaction.get("calls")).longValue());
        assertEquals(500L, ((Number) compaction.get("prompt_tokens")).longValue());
        assertEquals(50L, ((Number) compaction.get("completion_tokens")).longValue());
        assertEquals(0.012, ((Number) compaction.get("cost")).doubleValue(), 1e-9);
        assertEquals(0.0012, ((Number) compaction.get("share_of_total_cost")).doubleValue(), 1e-9);

        Map<String, Object> sub = (Map<String, Object>) out.get("subagent_cost");
        assertEquals(1L, ((Number) sub.get("tasks")).longValue());
        assertEquals(7.9, ((Number) sub.get("cost")).doubleValue(), 1e-6, "USD 子会话按 fx 折算后与 CNY 相加");
        assertEquals(0.79, ((Number) sub.get("share_of_total_cost")).doubleValue(), 1e-9);

        Map<String, Object> attr = (Map<String, Object>) out.get("cache_miss_attribution");
        Map<String, Object> normal = (Map<String, Object>) attr.get("normal");
        assertEquals(1L, ((Number) normal.get("calls")).longValue());
        assertEquals(200L, ((Number) normal.get("cache_miss_tokens")).longValue());
        assertEquals(200.0, ((Number) normal.get("avg_cache_miss")).doubleValue(), 1e-9);
        Map<String, Object> evict = (Map<String, Object>) attr.get("after_evict");
        assertEquals(1L, ((Number) evict.get("calls")).longValue());
        assertEquals(1000L, ((Number) evict.get("cache_miss_tokens")).longValue());
        Map<String, Object> summaryGroup = (Map<String, Object>) attr.get("after_summary");
        assertEquals(1L, ((Number) summaryGroup.get("calls")).longValue(), "summary 与 evict/switch 同时为 true 时优先归 after_summary");
        assertEquals(400L, ((Number) summaryGroup.get("cache_miss_tokens")).longValue());
        Map<String, Object> sw = (Map<String, Object>) attr.get("after_switch");
        assertEquals(1L, ((Number) sw.get("calls")).longValue());
        assertEquals(500L, ((Number) sw.get("cache_miss_tokens")).longValue());
        assertTrue(attr.get("basis") instanceof String b && !b.isBlank());
    }

    @Test
    @SuppressWarnings("unchecked")
    void oldTrajectoryWithoutModelUsageReturnsZeroStructures() throws Exception {
        Path dir = Files.createDirectories(temp.resolve("sessions/p/ws_old"));
        Files.writeString(dir.resolve("s_old.jsonl"), """
                {"event":"result","ts":"2026-12-05T10:00:00Z","rounds":4,"prompt_tokens":1000,"completion_tokens":100,"cache_hit_tokens":800,"cache_miss_tokens":200}
                {"event":"subagent_start","ts":"2026-12-05T10:00:01Z","task_id":"t1"}
                {"event":"subagent_done","ts":"2026-12-05T10:00:02Z","task_id":"t1","summary":{"status":"ok"}}
                {"event":"compressed","ts":"2026-12-05T10:00:03Z"}
                """);
        Map<String, Object> out = new UsageService(props(), new com.codeagent.context.PricingTable(props())).summary(30);

        Map<String, Object> totals = (Map<String, Object>) out.get("totals");
        assertEquals(1L, ((Number) totals.get("sessions")).longValue());
        assertEquals(1L, ((Number) totals.get("turns")).longValue());
        assertEquals(1000L, ((Number) totals.get("prompt_tokens")).longValue());
        assertTrue(((List<?>) out.get("by_model")).isEmpty());
        assertTrue(((List<?>) out.get("by_intent")).isEmpty());

        List<Map<String, Object>> buckets = (List<Map<String, Object>>) out.get("by_rounds_bucket");
        assertEquals(4, buckets.size());
        for (Map<String, Object> b : buckets) {
            assertEquals(0L, ((Number) b.get("turns")).longValue());
            assertEquals(0L, ((Number) b.get("prompt_tokens")).longValue());
        }
        Map<String, Object> compaction = (Map<String, Object>) out.get("compaction_cost");
        assertEquals(0L, ((Number) compaction.get("calls")).longValue());
        assertEquals(0.0, ((Number) compaction.get("cost")).doubleValue(), 1e-9);
        assertNull(compaction.get("share_of_total_cost"), "总金额为 0 时 share 为 null");
        Map<String, Object> sub = (Map<String, Object>) out.get("subagent_cost");
        assertEquals(1L, ((Number) sub.get("tasks")).longValue());
        assertEquals(0.0, ((Number) sub.get("cost")).doubleValue(), 1e-9, "旧轨迹 summary 无 cost 时按 0 容错");
        assertNull(sub.get("share_of_total_cost"));
        Map<String, Object> attr = (Map<String, Object>) out.get("cache_miss_attribution");
        for (String k : List.of("normal", "after_evict", "after_summary", "after_switch")) {
            Map<String, Object> g = (Map<String, Object>) attr.get(k);
            assertEquals(0L, ((Number) g.get("calls")).longValue());
            assertEquals(0L, ((Number) g.get("cache_miss_tokens")).longValue());
            assertEquals(0.0, ((Number) g.get("avg_cache_miss")).doubleValue(), 1e-9);
        }
        assertTrue(attr.get("basis") instanceof String b && !b.isBlank());
    }
}
