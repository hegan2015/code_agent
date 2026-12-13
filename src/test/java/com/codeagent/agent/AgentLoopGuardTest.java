package com.codeagent.agent;

import com.codeagent.tool.builtin.TaskLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentLoopGuardTest {

    @TempDir
    Path temp;

    private AgentSession session() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        return new AgentSession("s_guard", ws, "local-stub");
    }

    private TurnState turn(AgentSession s) {
        return new TurnState(s, "改一下", List.of(), (e, p) -> { }, 10);
    }

    @Test
    void longConstraintIsTruncatedNotDropped() throws Exception {
        AgentSession s = session();
        String longLine = "不要动配置文件" + "补充说明".repeat(80);
        AgentLoop.captureConstraints(s, longLine);
        assertEquals(1, s.pinnedConstraints.size(), "超长硬约束必须保留（截断），不能整条丢弃");
        String kept = s.pinnedConstraints.get(0);
        assertTrue(kept.startsWith("不要动配置文件"));
        assertTrue(kept.length() <= AgentLoop.CONSTRAINT_MAX_CHARS + 1);
        assertTrue(kept.endsWith("…"));
    }

    @Test
    void constraintCapKeepsMostRecentTwelve() throws Exception {
        AgentSession s = session();
        StringBuilder text = new StringBuilder();
        for (int i = 1; i <= 20; i++) {
            text.append("必须保留第 ").append(i).append(" 条\n");
        }
        AgentLoop.captureConstraints(s, text.toString());
        assertEquals(AgentLoop.CONSTRAINT_MAX_ITEMS, s.pinnedConstraints.size());
        assertTrue(s.pinnedConstraints.contains("必须保留第 20 条"));
        assertFalse(s.pinnedConstraints.contains("必须保留第 1 条"), "超出上限淘汰最旧");
    }

    @Test
    void keywordOnlyCommandIsNotVerification() throws Exception {
        AgentSession s = session();
        TurnState t = turn(s);
        assertFalse(AgentLoop.isVerificationRun(s, t, Map.of("command", "cat verify.md"), "verify"),
                "命令里出现 verify 字样不等于跑过验证");
        assertFalse(AgentLoop.isVerificationRun(s, t, Map.of("command", "grep -r lint src"), "lint"),
                "检索 lint 字样不等于跑过 lint");
    }

    @Test
    void testRunnerNeedsRunEvidenceInOutput() throws Exception {
        AgentSession s = session();
        TurnState t = turn(s);
        Map<String, Object> args = Map.of("command", "./mvnw -o -q test");
        assertFalse(AgentLoop.isVerificationRun(s, t, args, "已提交"),
                "没有运行证据的 exit 0 不能洗白「写后未验证」");
        assertTrue(AgentLoop.isVerificationRun(s, t, args, "Tests run: 271, Failures: 0"));
        assertTrue(AgentLoop.isVerificationRun(s, t, Map.of("command", "npm test"), "12 passed"));
    }

    @Test
    void ledgerAcceptanceCommandCountsAsVerification() throws Exception {
        AgentSession s = session();
        TurnState t = turn(s);
        Path ledger = TaskLedger.file(s.workspace, s.id);
        Files.createDirectories(ledger.getParent());
        Files.writeString(ledger, """
                {"rev":1,"tasks":[{"id":"t1","content":"构建","status":"in_progress","acceptance":"./build.sh --check"}]}
                """);
        assertTrue(AgentLoop.isVerificationRun(s, t, Map.of("command", "./build.sh --check"), "ok"),
                "台账验收命令跑通即算验证，不依赖输出关键词");
    }

    @Test
    void autoEffortEscalatesRepairAndDowngradesReport() throws Exception {
        AgentSession s = session();
        TurnState t = turn(s);
        assertNull(AgentLoop.autoEffort(t), "普通施工轮不覆盖模型默认档");
        s.extra.put("verify_failed_turn", true);
        assertEquals("high", AgentLoop.autoEffort(t));
        s.extra.remove("verify_failed_turn");
        s.extra.put(TurnPlan.KIND, "REPORT");
        assertEquals("low", AgentLoop.autoEffort(t));
    }
}