package com.codeagent.agent;

import com.codeagent.context.ContextManager;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompactNotifyTest {

    @Test
    void zeroSavingEvictIsNotAnnounced() {
        ContextManager.CompressResult cr = new ContextManager.CompressResult(
                false, true, "evict", 97237, 97237, null, List.of());
        assertFalse(AgentLoop.shouldAnnounceCompaction(cr));
    }

    @Test
    void realSavingIsAnnounced() {
        ContextManager.CompressResult cr = new ContextManager.CompressResult(
                false, true, "evict", 98349, 98183, null, List.of());
        assertTrue(AgentLoop.shouldAnnounceCompaction(cr));
    }

    @Test
    void summaryAndWarningsAreAnnounced() {
        ContextManager.CompressResult summary = new ContextManager.CompressResult(
                false, true, "summary", 100000, 20000, "摘要", List.of());
        ContextManager.CompressResult warnOnly = new ContextManager.CompressResult(
                false, false, null, 95000, 95000, null, List.of("历史不足可压缩量"));
        assertTrue(AgentLoop.shouldAnnounceCompaction(summary));
        assertTrue(AgentLoop.shouldAnnounceCompaction(warnOnly));
    }
}
