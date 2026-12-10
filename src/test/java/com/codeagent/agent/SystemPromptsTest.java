package com.codeagent.agent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class SystemPromptsTest {

    @Test
    void autoVerifyReceiptCarriesCommandAndOutcome() {
        String ok = SystemPrompts.autoVerifyRan("./mvnw -q test", true, "BUILD SUCCESS", null);
        assertTrue(ok.contains("./mvnw -q test"));
        assertTrue(ok.contains("通过"));
        assertTrue(ok.contains("BUILD SUCCESS"));

        String fail = SystemPrompts.autoVerifyRan("npm test", false, "x".repeat(2000), null);
        assertTrue(fail.contains("失败"));
        assertTrue(fail.contains("已截断"));

        String baselineFail = SystemPrompts.autoVerifyRan("npm test", false, "err", Boolean.FALSE);
        assertTrue(baselineFail.contains("写前基线失败"));
    }

    @Test
    void receiptRepairListsIssues() {
        String prompt = SystemPrompts.receiptRepair(List.of("声明改动但文件不存在：A.java", "验收无证据：b"));
        assertTrue(prompt.contains("- 声明改动但文件不存在：A.java"));
        assertTrue(prompt.contains("- 验收无证据：b"));
    }
}
