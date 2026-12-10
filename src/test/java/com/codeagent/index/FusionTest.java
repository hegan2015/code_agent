package com.codeagent.index;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FusionTest {

    @Test
    void rrfRewardsDocumentsRankedHighAcrossChannels() {
        Map<String, Double> fused = Fusion.rrf(List.of(
                new Fusion.Channel("vector", 1.0, List.of("a", "b", "c")),
                new Fusion.Channel("lexical", 1.0, List.of("b", "a")),
                new Fusion.Channel("symbol", 1.0, List.of("a"))));

        assertTrue(fused.get("a") > fused.get("b"), "a 在 3 路都靠前，应高于 b");
        assertTrue(fused.get("b") > fused.get("c"));
        assertEquals(List.of("a", "b", "c"), Fusion.ranked(fused));
    }

    @Test
    void duplicateIdsWithinChannelCountOnlyFirstRank() {
        Map<String, Double> once = Fusion.rrf(List.of(new Fusion.Channel("v", 1.0, List.of("a", "b"))));
        Map<String, Double> dup = Fusion.rrf(List.of(new Fusion.Channel("v", 1.0, List.of("a", "a", "a", "b"))));
        assertEquals(once.get("a"), dup.get("a"), 1e-9);
        assertEquals(once.get("b"), dup.get("b"), 1e-9);
    }

    @Test
    void weightScalesContributionAndZeroWeightIsIgnored() {
        Map<String, Double> onlySecond = Fusion.rrf(List.of(
                new Fusion.Channel("v", 1.0, List.of("a")),
                new Fusion.Channel("dead", 0.0, List.of("z"))));
        assertTrue(onlySecond.containsKey("a"));
        assertTrue(!onlySecond.containsKey("z"));
    }

    @Test
    void normalizeMapsMaxToOneAndKeepsOrder() {
        Map<String, Double> norm = Fusion.normalize(Fusion.rrf(List.of(
                new Fusion.Channel("v", 1.0, List.of("a", "b")))));
        assertEquals(1.0, norm.get("a"), 1e-9);
        assertTrue(norm.get("b") < 1.0 && norm.get("b") > 0);
        assertTrue(Fusion.normalize(Map.of()).isEmpty());
    }
}
