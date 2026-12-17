package com.codeagent.index;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalRerankerTest {

    @Test
    void coverageAndPhraseOutweighBareFusedRank() {
        LocalReranker.Doc relevant = new LocalReranker.Doc("src/main/java/RetryPolicy.java",
                "class RetryPolicy { int retryBackoff(int attempt) { return attempt * 2; } }",
                0.6, 0.6, 0.2, 0);
        LocalReranker.Doc irrelevant = new LocalReranker.Doc("src/main/java/Other.java",
                "class Other { String hello() { return \"world\"; } }", 0.95, 0.95, 0, 0);
        double rs = LocalReranker.score("retry backoff", relevant);
        double is = LocalReranker.score("retry backoff", irrelevant);
        assertTrue(rs > is, "覆盖查询词的候选应排到裸融合分更高的无关候选之前: " + rs + " vs " + is);
    }

    @Test
    void pathBonusPrefersMainImplementation() {
        assertTrue(LocalReranker.pathBonus("src/main/java/A.java") > 0);
        assertTrue(LocalReranker.pathBonus("src/test/java/ATest.java") < 0);
        assertTrue(LocalReranker.pathBonus("docs/a.md") < 0);
    }

    @Test
    void channelsAndSymbolHelpOnTies() {
        LocalReranker.Doc single = new LocalReranker.Doc("a.java", "same text", 0.5, 0.5, 0, 0);
        LocalReranker.Doc multi = new LocalReranker.Doc("a.java", "same text", 0.5, 0.5, 0.5, 0.5);
        assertTrue(LocalReranker.score("same text", multi) > LocalReranker.score("same text", single));
    }
}
