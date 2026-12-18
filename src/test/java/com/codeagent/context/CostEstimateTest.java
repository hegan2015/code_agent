package com.codeagent.context;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CostEstimateTest {

    @TempDir
    Path temp;

    private CostAccountant accountant() throws Exception {
        Path pricing = temp.resolve("pricing.json");
        Files.writeString(pricing, """
                {"currency":"CNY","unit":"per_million_tokens","fetched_at":"2026-12-01","source":"test",
                 "models":{"m":{"input":10,"input_cache_hit":1,"output":30}}}
                """);
        AppProps props = new AppProps();
        props.setPricingFile(pricing.toString());
        return new CostAccountant(new PricingTable(props));
    }

    @Test
    void estimateUsesSessionHitRateAndRecentOutput() throws Exception {
        CostAccountant c = accountant();
        AgentSession s = new AgentSession("s", temp, "m");
        s.promptTokens = 1000;
        s.cacheHitTokens = 800;

        CostAccountant.Estimate e = c.estimateNextRound(s, "m", 10_000);
        assertTrue(e.priced());
        assertEquals(0.8, e.hitRate(), 1e-9);
        assertEquals(600, e.assumedOutputTokens(), "无历史样本默认 600");
        // hit 8000 * 1 + miss 2000 * 10 + 600 * 30 = 46000 / 1e6
        assertEquals(0, new BigDecimal("0.046").compareTo(e.amount()));
    }

    @Test
    void estimateUsesRecentCompletionAverage() throws Exception {
        CostAccountant c = accountant();
        AgentSession s = new AgentSession("s", temp, "m");
        com.codeagent.llm.Usage u = new com.codeagent.llm.Usage();
        u.promptTokens = 1000;
        u.cacheHitTokens = 500;
        u.cacheMissTokens = 500;
        u.completionTokens = 2000;
        u.measured = true;
        c.record(s, "m", u, "turn");

        CostAccountant.Estimate e = c.estimateNextRound(s, "m", 0);
        assertEquals(2000, e.assumedOutputTokens(), "应采用近轮实测输出");
        assertEquals(0, new BigDecimal("0.06").compareTo(e.amount()), "2000*30/1e6");
    }

    @Test
    void unpricedModelIsReportedNotThrown() throws Exception {
        CostAccountant c = accountant();
        AgentSession s = new AgentSession("s", temp, "m");
        CostAccountant.Estimate e = c.estimateNextRound(s, "unknown", 1000);
        assertFalse(e.priced());
        assertEquals(0, BigDecimal.ZERO.compareTo(e.amount()));
        assertTrue(e.warning() != null && !e.warning().isBlank());
    }
}
