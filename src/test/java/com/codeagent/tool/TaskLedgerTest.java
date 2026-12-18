package com.codeagent.tool;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.builtin.Evidence;
import com.codeagent.tool.builtin.TaskLedger;
import com.codeagent.tool.builtin.TaskUpdateTool;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskLedgerTest {

    @TempDir
    Path temp;

    private ToolContext ctx(String sessionId) {
        Path ws = temp.resolve("ws");
        AgentSession s = new AgentSession(sessionId, ws, "local-stub");
        return new ToolContext(s, ws, s.additionalDirectories);
    }

    private static Map<String, Object> op(String kind, Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("op", kind);
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    @Test
    void addUpdateDropReopenKeepsHistory() {
        ToolContext ctx = ctx("s1");
        TaskLedger.Applied a1 = TaskLedger.apply(ctx, List.of(
                op("add", "content", "任务甲", "acceptance", "mvn -q test"),
                op("add", "content", "任务乙")));
        assertEquals(1, a1.rev());
        assertEquals(2, a1.tasks().size());
        String id1 = String.valueOf(a1.tasks().get(0).get("id"));
        String id2 = String.valueOf(a1.tasks().get(1).get("id"));

        TaskLedger.Applied a2 = TaskLedger.apply(ctx, List.of(
                op("update", "id", id1, "status", "in_progress")));
        assertEquals("in_progress", a2.tasks().get(0).get("status"));

        Evidence.record(ctx, id1, "mvn -q test", true, "exit_code=0");
        TaskLedger.Applied a3 = TaskLedger.apply(ctx, List.of(
                op("update", "id", id1, "status", "completed"),
                op("drop", "id", id2, "reason", "需求取消")));
        assertEquals("completed", a3.tasks().get(0).get("status"));
        assertEquals("dropped", a3.tasks().get(1).get("status"));
        assertEquals("需求取消", a3.tasks().get(1).get("drop_reason"));

        TaskLedger.Applied a4 = TaskLedger.apply(ctx, List.of(op("reopen", "id", id2)));
        assertEquals("pending", a4.tasks().get(1).get("status"));
        assertEquals("", a4.tasks().get(1).get("drop_reason"), "reopen 后离开 dropped 状态，放弃理由清空");

        TaskLedger.Ledger reloaded = TaskLedger.load(ctx.session.workspace, "s1");
        assertEquals(4, reloaded.rev(), "每次 apply 递增 rev 并落盘");
        assertEquals(2, reloaded.tasks().size(), "台账永不因整体覆盖而变少");
    }

    @Test
    void dropRequiresReason() {
        ToolContext ctx = ctx("s1");
        TaskLedger.Applied a = TaskLedger.apply(ctx, List.of(op("add", "content", "任务甲")));
        String id = String.valueOf(a.tasks().get(0).get("id"));
        TaskLedger.LedgerException e = assertThrows(TaskLedger.LedgerException.class,
                () -> TaskLedger.apply(ctx, List.of(op("drop", "id", id))));
        assertTrue(e.getMessage().contains("reason"));
        assertEquals(1, TaskLedger.load(ctx.session.workspace, "s1").rev(), "失败不落盘");
    }

    @Test
    void updateCannotTouchDropped() {
        ToolContext ctx = ctx("s1");
        TaskLedger.Applied a = TaskLedger.apply(ctx, List.of(op("add", "content", "任务甲")));
        String id = String.valueOf(a.tasks().get(0).get("id"));
        TaskLedger.apply(ctx, List.of(op("drop", "id", id, "reason", "不做")));
        assertThrows(TaskLedger.LedgerException.class,
                () -> TaskLedger.apply(ctx, List.of(op("update", "id", id, "status", "completed"))));
    }

    @Test
    void atMostOneInProgress() {
        ToolContext ctx = ctx("s1");
        TaskLedger.Applied a = TaskLedger.apply(ctx, List.of(
                op("add", "content", "甲"),
                op("add", "content", "乙")));
        String id1 = String.valueOf(a.tasks().get(0).get("id"));
        String id2 = String.valueOf(a.tasks().get(1).get("id"));
        assertThrows(TaskLedger.LedgerException.class, () -> TaskLedger.apply(ctx, List.of(
                op("update", "id", id1, "status", "in_progress"),
                op("update", "id", id2, "status", "in_progress"))));
    }

    @Test
    void addDeduplicates() {
        ToolContext ctx = ctx("s1");
        TaskLedger.Applied a = TaskLedger.apply(ctx, List.of(
                op("add", "content", "重复项"),
                op("add", "content", " 重复项 ")));
        assertEquals(1, a.tasks().size());
    }

    @Test
    void afterDependencyValidatedAndReportedForReplan() {
        ToolContext ctx = ctx("s1");
        TaskLedger.Applied a = TaskLedger.apply(ctx, List.of(
                op("add", "content", "先迁移数据库"),
                op("add", "content", "再改接口")));
        String dep = String.valueOf(a.tasks().get(0).get("id"));
        String dependent = String.valueOf(a.tasks().get(1).get("id"));

        TaskLedger.Applied b = TaskLedger.apply(ctx, List.of(
                op("update", "id", dependent, "after", List.of(dep))));
        assertEquals(List.of(dep), b.tasks().get(1).get("after"));

        TaskLedger.Ledger reloaded = TaskLedger.load(ctx.session.workspace, "s1");
        assertEquals(List.of(dep), reloaded.tasks().get(1).get("after"), "after 依赖落盘");

        List<String> notes = TaskLedger.dependents(reloaded.tasks(), Set.of(dep));
        assertEquals(1, notes.size());
        assertTrue(notes.get(0).contains(dependent));
        assertTrue(notes.get(0).contains("再改接口"));
    }

    @Test
    void afterRejectsUnknownAndSelfDependency() {
        ToolContext ctx = ctx("s1");
        TaskLedger.Applied a = TaskLedger.apply(ctx, List.of(op("add", "content", "甲")));
        String id = String.valueOf(a.tasks().get(0).get("id"));
        TaskLedger.LedgerException unknown = assertThrows(TaskLedger.LedgerException.class,
                () -> TaskLedger.apply(ctx, List.of(op("update", "id", id, "after", List.of("t99")))));
        assertTrue(unknown.getMessage().contains("after"));
        TaskLedger.LedgerException self = assertThrows(TaskLedger.LedgerException.class,
                () -> TaskLedger.apply(ctx, List.of(op("update", "id", id, "after", List.of(id)))));
        assertTrue(self.getMessage().contains("依赖自己"));
        assertEquals(1, TaskLedger.load(ctx.session.workspace, "s1").rev(), "失败不落盘");
    }

    @Test
    void seedOnlyWhenLedgerMissing() {
        ToolContext ctx = ctx("s1");
        List<Map<String, Object>> steps = List.of(Map.of("content", "步骤甲", "status", "in_progress"));
        assertNotNull(TaskLedger.seedIfEmpty(ctx, steps));
        assertEquals(1, TaskLedger.load(ctx.session.workspace, "s1").tasks().size());
        assertEquals(null, TaskLedger.seedIfEmpty(ctx, steps), "台账已存在时不再接受 TodoList 覆盖");
    }

    @Test
    void corruptFileQuarantined() throws Exception {
        ToolContext ctx = ctx("s1");
        Path f = TaskLedger.file(ctx.session.workspace, "s1");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "{not json");
        TaskLedger.Ledger led = TaskLedger.load(ctx.session.workspace, "s1");
        assertNotNull(led.warning());
        assertTrue(led.tasks().isEmpty());
        try (var files = Files.list(f.getParent())) {
            assertTrue(files.anyMatch(p -> p.getFileName().toString().contains(".corrupt-")));
        }
    }

    @Test
    void ledgerIsolatedPerSession() {
        TaskLedger.apply(ctx("s1"), List.of(op("add", "content", "甲")));
        assertTrue(TaskLedger.load(temp.resolve("ws"), "s2").tasks().isEmpty());
    }

    @Test
    void legacyTodosMigratedOnce() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        Files.createDirectories(ws.resolve(".codeagent"));
        Files.writeString(ws.resolve(".codeagent/todos.json"), "[{\"content\":\"旧步骤\",\"status\":\"pending\"}]");
        TaskLedger.Ledger led = TaskLedger.load(ws, "s1");
        assertEquals(1, led.tasks().size());
        assertEquals("旧步骤", led.tasks().get(0).get("content"));
        assertTrue(Files.exists(ws.resolve(".codeagent/todos.json")), "迁移不删原文件");
        Files.delete(TaskLedger.file(ws, "s1"));
        assertTrue(TaskLedger.load(ws, "s1").tasks().isEmpty(), "标记后不再重复迁移");
    }

    @Test
    void completionRequiresPassingEvidenceWhenAcceptanceDeclared() {
        ToolContext ctx = ctx("s1");
        TaskLedger.Applied a = TaskLedger.apply(ctx, List.of(
                op("add", "content", "跑测试", "acceptance", "mvn -q test")));
        String id = String.valueOf(a.tasks().get(0).get("id"));

        TaskLedger.LedgerException e = assertThrows(TaskLedger.LedgerException.class,
                () -> TaskLedger.apply(ctx, List.of(op("update", "id", id, "status", "completed"))));
        assertTrue(e.getMessage().contains("VerifyItem"), "没有证据的 completed 必须指路 VerifyItem");

        Evidence.record(ctx, id, "mvn -q test", false, "exit_code=1");
        assertThrows(TaskLedger.LedgerException.class,
                () -> TaskLedger.apply(ctx, List.of(op("update", "id", id, "status", "completed"))),
                "失败证据不算通过");

        Evidence.record(ctx, id, "mvn -q test", true, "exit_code=0");
        TaskLedger.Applied done = TaskLedger.apply(ctx, List.of(op("update", "id", id, "status", "completed")));
        assertEquals("completed", done.tasks().get(0).get("status"));
        assertFalse(String.valueOf(done.tasks().get(0).get("verified_at")).isBlank());
    }

    @Test
    void completionWithoutAcceptanceIsRejected() {
        ToolContext ctx = ctx("s1");
        TaskLedger.Applied a = TaskLedger.apply(ctx, List.of(op("add", "content", "无验收任务")));
        String id = String.valueOf(a.tasks().get(0).get("id"));
        TaskLedger.LedgerException e = assertThrows(TaskLedger.LedgerException.class,
                () -> TaskLedger.apply(ctx, List.of(op("update", "id", id, "status", "completed"))));
        assertTrue(e.getMessage().contains("acceptance"), "空验收不能绕过证据门禁，须指路先声明验收");
        TaskLedger.apply(ctx, List.of(op("update", "id", id, "acceptance", "test -f out.txt")));
        Evidence.record(ctx, id, "test -f out.txt", true, "exit_code=0");
        TaskLedger.Applied done = TaskLedger.apply(ctx, List.of(op("update", "id", id, "status", "completed")));
        assertEquals("completed", done.tasks().get(0).get("status"));
    }

    @Test
    void changingAcceptanceInvalidatesOldEvidence() {
        ToolContext ctx = ctx("s1");
        TaskLedger.Applied a = TaskLedger.apply(ctx, List.of(
                op("add", "content", "跑测试", "acceptance", "mvn -q test")));
        String id = String.valueOf(a.tasks().get(0).get("id"));
        Evidence.record(ctx, id, "mvn -q test", true, "exit_code=0");
        TaskLedger.apply(ctx, List.of(op("update", "id", id, "acceptance", "mvn -q -Dtest=X test")));

        assertThrows(TaskLedger.LedgerException.class,
                () -> TaskLedger.apply(ctx, List.of(op("update", "id", id, "status", "completed"))),
                "换了验收命令，旧证据失效，必须重新验收");
    }

    @Test
    void clearRemovesLedger() {
        ToolContext ctx = ctx("s1");
        TaskLedger.apply(ctx, List.of(op("add", "content", "甲")));
        assertFalse(TaskLedger.load(ctx.session.workspace, "s1").tasks().isEmpty());
        try {
            TaskLedger.clear(ctx.session.workspace, "s1");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        assertTrue(TaskLedger.load(ctx.session.workspace, "s1").tasks().isEmpty());
    }

    @Test
    void addWithoutAcceptanceSuggestsMappedVerifyCommand() throws Exception {
        Path ws = temp.resolve("ws");
        Files.createDirectories(ws.resolve("src/test/java/com/x"));
        Files.writeString(ws.resolve("pom.xml"), "<project/>");
        Files.writeString(ws.resolve("src/test/java/com/x/RouterTest.java"), "class RouterTest {}");
        AgentSession s = new AgentSession("s1", ws, "local-stub");
        s.turnFiles = List.of(Map.of("path", "src/main/java/com/x/Router.java"));
        ToolContext ctx = new ToolContext(s, ws, s.additionalDirectories);

        ToolResult r = new TaskUpdateTool().execute(ctx,
                Map.of("operations", List.of(op("add", "content", "改 Router"))));
        assertTrue(r.ok);
        assertTrue(r.text.contains("建议验收命令"));
        assertTrue(r.text.contains("-Dtest=RouterTest"));
    }
}
