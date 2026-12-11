package com.codeagent.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TurnPlanTest {

    @Test
    void latchOnlyTakesExplicitCommitOrReport() {
        assertEquals(TurnPlan.Kind.COMMIT, TurnPlan.latch("提交推送"));
        assertEquals(TurnPlan.Kind.COMMIT, TurnPlan.latch("push 一下"));
        assertEquals(TurnPlan.Kind.REPORT, TurnPlan.latch("进度怎么样"));
        assertEquals(TurnPlan.Kind.REPORT, TurnPlan.latch("汇报一下"));
    }

    @Test
    void semanticQuestionsAreNotClassifiedByKeywords() {
        // 行为类问题必须交给模型自述：关键词只会把它误判成定位或工作轮
        assertEquals(TurnPlan.Kind.OTHER, TurnPlan.latch("1-2关有没有升降台"));
        assertEquals(TurnPlan.Kind.OTHER, TurnPlan.latch("为啥玩家看不到升降台"));
        assertEquals(TurnPlan.Kind.OTHER, TurnPlan.latch("帮我确认一下 lift 是否可见"));
        assertEquals(TurnPlan.Kind.OTHER, TurnPlan.latch("别改代码，只看一下"));
        assertEquals(TurnPlan.Kind.OTHER, TurnPlan.latch(""));
        assertEquals(TurnPlan.Kind.OTHER, TurnPlan.latch(null));
    }

    @Test
    void longOrAttachedTextNeverLatchesCommitReport() {
        assertEquals(TurnPlan.Kind.OTHER, TurnPlan.latch("x".repeat(201) + " 提交"));
        assertEquals(TurnPlan.Kind.OTHER,
                TurnPlan.latch("<attached_file path=\"/a\">请汇报" + "</attached_file>"));
    }

    @Test
    void parseIsCaseInsensitiveAndFallsBackToOther() {
        assertEquals(TurnPlan.Kind.VERIFY, TurnPlan.parse("verify"));
        assertEquals(TurnPlan.Kind.EDIT, TurnPlan.parse("  Edit "));
        assertEquals(TurnPlan.Kind.OTHER, TurnPlan.parse("not-a-kind"));
        assertEquals(TurnPlan.Kind.OTHER, TurnPlan.parse(null));
    }

    @Test
    void budgetsOnlyConstrainMechanicalClosingTurns() {
        // 定位/问答/行为验证按「无新证据」止损，不再按次数硬摘
        assertEquals(-1, TurnPlan.budget(TurnPlan.Kind.LOCATE));
        assertEquals(-1, TurnPlan.budget(TurnPlan.Kind.QUESTION));
        assertEquals(-1, TurnPlan.budget(TurnPlan.Kind.VERIFY));
        assertEquals(40, TurnPlan.budget(TurnPlan.Kind.ANALYZE));
        assertEquals(2, TurnPlan.budget(TurnPlan.Kind.REPORT));
        assertEquals(20, TurnPlan.budget(TurnPlan.Kind.COMMIT));
        assertEquals(-1, TurnPlan.budget(TurnPlan.Kind.EDIT));
        assertEquals(-1, TurnPlan.budget(TurnPlan.Kind.OTHER));
    }

    @Test
    void closingSemantics() {
        assertTrue(TurnPlan.reportOnly(TurnPlan.Kind.REPORT));
        assertTrue(TurnPlan.reportOnly(TurnPlan.Kind.ANALYZE));
        assertFalse(TurnPlan.reportOnly(TurnPlan.Kind.VERIFY));

        assertTrue(TurnPlan.closingAsReport(TurnPlan.Kind.LOCATE));
        assertTrue(TurnPlan.closingAsReport(TurnPlan.Kind.VERIFY));
        assertFalse(TurnPlan.closingAsReport(TurnPlan.Kind.EDIT));
        assertFalse(TurnPlan.closingAsReport(TurnPlan.Kind.COMMIT));
        assertFalse(TurnPlan.closingAsReport(TurnPlan.Kind.OTHER));
    }
}
