package com.codeagent.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class TurnSelfReviewTest {

    @TempDir
    Path temp;

    @Test
    void flagsUnverifiedChangeAndUnverifiedClaim() throws Exception {
        Files.writeString(temp.resolve("a.txt"), "x");
        List<TurnSelfReview.Finding> findings = TurnSelfReview.review(
                temp, List.of("a.txt"), "已修改 a.txt，测试全部通过。", false, true);
        assertTrue(findings.stream().anyMatch(f -> f.code().equals("unverified_change")));
        assertTrue(findings.stream().anyMatch(f -> f.code().equals("unverified_claim")));
        assertTrue(findings.stream().noneMatch(f -> f.code().equals("missing_claimed_file")));
    }

    @Test
    void verifiedExistingFilePasses() throws Exception {
        Files.writeString(temp.resolve("a.txt"), "x");
        List<TurnSelfReview.Finding> findings = TurnSelfReview.review(
                temp, List.of("a.txt"), "已修改 a.txt，验证通过。", true, false);
        assertTrue(findings.isEmpty());
    }

    @Test
    void flagsMissingClaimedFileAndSkipsUrls() throws Exception {
        Files.writeString(temp.resolve("a.txt"), "x");
        List<TurnSelfReview.Finding> findings = TurnSelfReview.review(
                temp, List.of("a.txt"),
                "已修改 a.txt 和 missing/ghost.java，参考 https://example.com/x.html 与 /abs/p.png", true, false);
        assertTrue(findings.stream().anyMatch(f -> f.code().equals("missing_claimed_file")
                && f.detail().contains("missing/ghost.java")));
        assertTrue(findings.stream().noneMatch(f -> f.detail().contains("example.com")));
        assertTrue(findings.stream().noneMatch(f -> f.detail().contains("/abs/p.png")));
    }

    @Test
    void plainAnswerWithoutChangeClaimPasses() {
        assertTrue(TurnSelfReview.review(temp, List.of(), "结论如下：无需改动。", false, false).isEmpty());
        assertTrue(TurnSelfReview.review(temp, List.of(), "  ", false, true).isEmpty());
    }
}
