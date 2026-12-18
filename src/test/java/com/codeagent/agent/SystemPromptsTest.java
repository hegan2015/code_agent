package com.codeagent.agent;

import com.codeagent.build.FailureTriage;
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

        String triaged = SystemPrompts.autoVerifyRan("./mvnw -o test",
                false, "Tests run: 3, Failures: 1, Errors: 0", null);
        assertTrue(triaged.contains("根因归类：test"), triaged);
        assertTrue(triaged.contains("断言"), "失败回执必须带根因归类与定向修复提示");
    }

    @Test
    void citationNudgeCoversMissingAndStale() {
        String onlyMissing = SystemPrompts.citationFixNudge(List.of("A.java:99"));
        assertTrue(onlyMissing.contains("A.java:99"));
        assertTrue(onlyMissing.contains("ReadFile/Grep"));
        assertFalse(onlyMissing.contains("已变更"));

        String both = SystemPrompts.citationFixNudge(List.of("A.java:99"), List.of("B.java:3（文件在证据采集后已变更，引用需重读确认）"));
        assertTrue(both.contains("A.java:99"));
        assertTrue(both.contains("B.java:3"));
        assertTrue(both.contains("ReadFile"), "stale 引用要求重读确认");
    }

    @Test
    void receiptFormatRepairAndFailureMemoryHint() {
        String repair = SystemPrompts.receiptFormatRepair(2000);
        assertTrue(repair.contains("\"conclusion\""));
        assertTrue(repair.contains("changed_files"));
        assertTrue(repair.contains("2000"));
        assertTrue(repair.contains("不要调用工具"));

        String hint = SystemPrompts.failureMemoryHint(
                new FailureMemory.Advice("sig", 2, 3, "./mvnw -o test", "A.java:12 cannot find symbol", "compile"));
        assertTrue(hint.contains("2 次"));
        assertTrue(hint.contains("compile"));
        assertTrue(hint.contains("./mvnw -o test"));
        assertTrue(hint.contains("A.java:12 cannot find symbol"));
    }

    @Test
    void subagentPromptCarriesStructuredReceiptSchema() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws-sub"));
        AgentSession s = new AgentSession("s_sub", ws, "local-stub");
        s.subagentType = "explore";
        s.depth = 1;
        String prompt = SystemPrompts.main(s, new ToolContext(s, ws, s.additionalDirectories), "", "");
        assertTrue(prompt.contains("\"conclusion\""), prompt);
        assertTrue(prompt.contains("changed_files"));
        assertTrue(prompt.contains("citations"));
        assertTrue(prompt.contains("2000"), "子代理系统提示必须约束结构化回执 schema 与长度");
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
    void selfReviewPlanReviewAndSecondOpinionHints() {
        String self = SystemPrompts.selfReviewNudge(List.of(
                new TurnSelfReview.Finding("unverified_claim", "正文声称测试通过，但本轮没有通过证据")));
        assertTrue(self.contains("收尾自审"));
        assertTrue(self.contains("未验证"));
        assertTrue(self.contains("正文声称测试通过"));

        String plan = SystemPrompts.planReviewHint(List.of("台账项 t1 缺少 acceptance（可复现验收命令/判据）"));
        assertTrue(plan.contains("计划质量评审"));
        assertTrue(plan.contains("acceptance"));
        assertTrue(plan.contains("回滚"));

        String opinion = SystemPrompts.secondOpinionHint("验证连续失败",
                new FailureTriage.Result("test", "断言失败，先核对测试预期与实现"), "./mvnw -o test");
        assertTrue(opinion.contains("第二意见"));
        assertTrue(opinion.contains("验证连续失败"));
        assertTrue(opinion.contains("./mvnw -o test"));
        assertTrue(opinion.contains("根因归类：test"));
        assertTrue(opinion.contains("阻塞卡"));
    }

    @Test
    void finalAnswerFormattingRulesAndNudge() throws Exception {
        String prompt = promptFor("OTHER");
        assertTrue(prompt.contains("答复排版"));
        assertTrue(prompt.contains("一句话结论"));
        assertTrue(prompt.contains("列表分点"));
        assertTrue(prompt.contains("小标题"));

        String nudge = SystemPrompts.formatNudge(420);
        assertTrue(nudge.contains("420"));
        assertTrue(nudge.contains("不要调用工具"));
        assertTrue(nudge.contains("不得删减"));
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
