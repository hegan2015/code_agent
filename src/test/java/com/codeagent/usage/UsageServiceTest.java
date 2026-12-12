package com.codeagent.usage;

import com.codeagent.config.AppProps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UsageServiceTest {

    @TempDir
    Path temp;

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
        AppProps props = new AppProps();
        props.setHome(temp.toString());
        return new UsageService(props);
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
}
