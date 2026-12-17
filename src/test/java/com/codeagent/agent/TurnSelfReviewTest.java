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

    @Test
    void denseSingleParagraphNeedsFormattingButStructuredTextDoesNot() {
        String dense = "引用更正是那个文件实际并非那个路径我已核实定义在别处确认几个事件各自独立对应独立文件探针实测解码后参数时长起音过零率这些差异只是听不出区别的可疑来源另外文档只要求说明音效采用外部素材不再在运行时合成因此需要先确定哪条路只调整参数或重新合成替换文件。".repeat(3);
        assertTrue(TurnSelfReview.needsFormat(dense));

        assertTrue(!TurnSelfReview.needsFormat("结论：无需改动。"));
        assertTrue(!TurnSelfReview.needsFormat("结论：需要分两处改。\n\n- 第一处：A.java\n- 第二处：B.java"));
        assertTrue(!TurnSelfReview.needsFormat("结论：先给结论。\n\n" + dense));
        assertTrue(!TurnSelfReview.needsFormat("```json\n{\"a\":1}\n```"));
    }
}
