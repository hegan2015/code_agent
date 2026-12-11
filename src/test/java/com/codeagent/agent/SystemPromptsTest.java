package com.codeagent.agent;

import com.codeagent.tool.ToolContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SystemPromptsTest {

    @TempDir
    Path temp;

    private String promptFor(String latch) throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws-" + latch));
        AgentSession s = new AgentSession("s", ws, "local-stub");
        s.extra.put(TurnPlan.LATCH, latch);
        return SystemPrompts.main(s, new ToolContext(s, ws, s.additionalDirectories), "", "");
    }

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

    @Test
    void turnPlanNudgeTiersEvidenceByKind() {
        String nudge = SystemPrompts.TURN_PLAN_NUDGE;
        assertTrue(nudge.contains("TurnPlan"));
        assertTrue(nudge.contains("QUESTION"));
        assertTrue(nudge.contains("VERIFY"));
        assertTrue(nudge.contains("evidence_plan"));
        assertTrue(nudge.contains("运行时测量"));
        assertTrue(nudge.contains("ScratchRun"), "VERIFY 的运行时测量要保留探针选项");
        assertTrue(nudge.contains("证据足够就收口"), "QUESTION 不得被强制多轮运行时验证");

        String verify = SystemPrompts.VERIFY_HINT;
        assertTrue(verify.contains("可替代证据"), verify);
        assertFalse(verify.contains("「未验证」"), "只留三字标注会让模型把可测问题推回用户：" + verify);
    }

    @Test
    void closingRulesOnlyInjectedForMatchingTurn() throws Exception {
        assertTrue(promptFor("COMMIT").contains("提交与推送"));
        assertTrue(promptFor("REPORT").contains("报告模式"));
        String work = promptFor("OTHER");
        assertFalse(work.contains("提交与推送"), "普通轮不该背负提交细节");
        assertFalse(work.contains("报告模式"), "普通轮不该背负汇报细节");
        assertTrue(work.contains("行为验证"));
    }
}
