package com.codeagent.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpecCardTriggerTest {

    @Test
    void triggersWhenThreePathsMentioned() {
        assertTrue(AgentLoop.needsSpecConfirmation(
                "把 A.java、B.java、C.java 里的日志调用都改成 logger.info",
                TurnPlan.Kind.EDIT));
    }

    @Test
    void triggersOnBroadChangeWording() {
        assertTrue(AgentLoop.needsSpecConfirmation(
                "统一所有调用点的错误处理，把 Router.java 和 Handler.java 的 catch 改成统一封装",
                TurnPlan.Kind.EDIT));
        assertTrue(AgentLoop.needsSpecConfirmation(
                "全仓把旧 API 的调用点迁移到新方法",
                TurnPlan.Kind.EDIT));
    }

    @Test
    void skipsAnalysisOnlyOrVagueWording() {
        assertFalse(AgentLoop.needsSpecConfirmation(
                "先分析一下 A.java、B.java、C.java 的日志方案，不要动工",
                TurnPlan.Kind.EDIT));
        assertFalse(AgentLoop.needsSpecConfirmation(
                "评估 A.java、B.java、C.java 的日志改造可行性",
                TurnPlan.Kind.EDIT));
        assertFalse(AgentLoop.needsSpecConfirmation(
                "统一所有调用点的错误处理，涉及 Router.java 和 Handler.java",
                TurnPlan.Kind.EDIT));
    }

    @Test
    void skipsSingleFileOrNonEditOrGivenAcceptance() {
        assertFalse(AgentLoop.needsSpecConfirmation(
                "给 Area.java 添加空值保护", TurnPlan.Kind.EDIT));
        assertFalse(AgentLoop.needsSpecConfirmation(
                "A.java B.java C.java 分别做了什么？", TurnPlan.Kind.QUESTION));
        assertFalse(AgentLoop.needsSpecConfirmation(
                "改 A.java B.java C.java，完成后跑 mvn test 验收", TurnPlan.Kind.EDIT));
        assertFalse(AgentLoop.needsSpecConfirmation(null, TurnPlan.Kind.EDIT));
    }

    @Test
    void extractsVerifyCommandFromSpecCardLabel() {
        assertEquals("./mvnw test", AgentLoop.extractVerifyCommand("./mvnw test（全量测试）"));
        assertEquals("npm test", AgentLoop.extractVerifyCommand("npm test (全量)"));
        assertEquals("go test ./...", AgentLoop.extractVerifyCommand("go test ./..."));
        assertNull(AgentLoop.extractVerifyCommand("先不验收，改完再说"));
        assertNull(AgentLoop.extractVerifyCommand(""));
        assertNull(AgentLoop.extractVerifyCommand(null));
    }
}
