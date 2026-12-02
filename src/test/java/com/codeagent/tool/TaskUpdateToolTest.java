package com.codeagent.tool;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.builtin.TaskLedger;
import com.codeagent.tool.builtin.TaskUpdateTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskUpdateToolTest {

    @TempDir
    Path temp;

    private ToolContext ctx() {
        Path ws = temp.resolve("ws");
        AgentSession s = new AgentSession("s1", ws, "local-stub");
        return new ToolContext(s, ws, s.additionalDirectories);
    }

    @Test
    void okSummaryListsAllTasks() {
        ToolContext ctx = ctx();
        TaskUpdateTool tool = new TaskUpdateTool();
        ToolResult r = tool.execute(ctx, Map.of("operations", List.of(
                Map.of("op", "add", "content", "任务甲"),
                Map.of("op", "add", "content", "任务乙"))));
        assertTrue(r.ok, r.text);
        assertTrue(r.text.contains("任务台账 rev 1"));
        assertTrue(r.text.contains("任务甲"));
        assertTrue(r.text.contains("pending 2"));
    }

    @Test
    void validationFailureIsToolFailureAndDoesNotPersist() {
        ToolContext ctx = ctx();
        TaskUpdateTool tool = new TaskUpdateTool();
        ToolResult r = tool.execute(ctx, Map.of("operations", List.of(
                Map.of("op", "drop", "id", "t_missing", "reason", "x"))));
        assertFalse(r.ok);
        assertTrue(TaskLedger.load(ctx.session.workspace, "s1").tasks().isEmpty());
    }

    @Test
    void missingOperationsRejected() {
        ToolResult r = new TaskUpdateTool().execute(ctx(), Map.of());
        assertFalse(r.ok);
        assertTrue(r.text.contains("operations"));
    }
}
