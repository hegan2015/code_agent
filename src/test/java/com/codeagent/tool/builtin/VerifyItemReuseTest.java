package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentEventListener;
import com.codeagent.agent.AgentSession;
import com.codeagent.llm.ToolCall;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolExecutor;
import com.codeagent.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VerifyItemReuseTest {

    @TempDir
    Path tmp;

    private final AtomicInteger runs = new AtomicInteger();

    private VerifyItemTool tool() {
        ToolExecutor executor = new ToolExecutor(null, null, null, null, null) {
            @Override
            public ToolResult execute(AgentSession session, ToolContext ctx, ToolCall call, int round,
                                      AgentEventListener listener) {
                runs.incrementAndGet();
                return ToolResult.ok("BUILD SUCCESS");
            }
        };
        @SuppressWarnings("unchecked")
        ObjectProvider<ToolExecutor> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(executor);
        return new VerifyItemTool(provider);
    }

    private ToolContext ctx(String id) throws Exception {
        Path ws = Files.createDirectory(tmp.resolve(id));
        AgentSession s = new AgentSession("s_" + id, ws, "local-stub");
        ToolContext ctx = new ToolContext(s, ws, List.of());
        TaskLedger.apply(ctx, List.of(Map.of("op", "add", "content", "demo", "acceptance", "echo ok")));
        return ctx;
    }

    private String taskId(ToolContext ctx) {
        return String.valueOf(TaskLedger.load(ctx.session.workspace, ctx.sessionId()).tasks().get(0).get("id"));
    }

    @Test
    void sameCommandReusesEvidenceWhenWorkspaceUnchanged() throws Exception {
        ToolContext ctx = ctx("reuse1");
        String id = taskId(ctx);
        VerifyItemTool t = tool();

        ToolResult first = t.execute(ctx, Map.of("item_id", id, "command", "echo ok"));
        assertTrue(first.ok);
        assertEquals(1, runs.get());

        ToolResult second = t.execute(ctx, Map.of("item_id", id, "command", "echo ok"));
        assertTrue(second.ok);
        assertTrue(second.text.contains("验收复用"), second.text);
        assertEquals(1, runs.get(), "工作区未变更时不应重跑验收命令");
    }

    @Test
    void workspaceChangeInvalidatesReuse() throws Exception {
        ToolContext ctx = ctx("reuse2");
        String id = taskId(ctx);
        VerifyItemTool t = tool();
        assertTrue(t.execute(ctx, Map.of("item_id", id, "command", "echo ok")).ok);

        Files.writeString(ctx.session.workspace.resolve("src.txt"), "changed");
        ToolResult second = t.execute(ctx, Map.of("item_id", id, "command", "echo ok"));
        assertTrue(second.ok);
        assertFalse(second.text.contains("验收复用"), second.text);
        assertEquals(2, runs.get(), "工作区变更后必须重跑");
    }

    @Test
    void rerunFlagForcesExecution() throws Exception {
        ToolContext ctx = ctx("reuse3");
        String id = taskId(ctx);
        VerifyItemTool t = tool();
        assertTrue(t.execute(ctx, Map.of("item_id", id, "command", "echo ok")).ok);

        ToolResult second = t.execute(ctx, Map.of("item_id", id, "command", "echo ok", "rerun", true));
        assertTrue(second.ok);
        assertEquals(2, runs.get(), "rerun=true 时即使可复用也强制重跑");
    }

    @Test
    void legacyEvidenceWithoutFingerprintIsNotReused() throws Exception {
        ToolContext ctx = ctx("reuse4");
        String id = taskId(ctx);
        Path f = Evidence.file(ctx.session.workspace, ctx.sessionId());
        Files.createDirectories(f.getParent());
        Files.writeString(f, "{\"ts\":\"2026-01-01T00:00:00Z\",\"item_id\":\"" + id
                + "\",\"command\":\"echo ok\",\"ok\":true,\"output\":\"old\"}\n");

        assertNull(Evidence.reusable(ctx.session.workspace, ctx.sessionId(), id, "echo ok"),
                "旧证据没有工作区指纹，不能盲目复用");
        assertTrue(tool().execute(ctx, Map.of("item_id", id, "command", "echo ok")).ok);
        assertEquals(1, runs.get());
    }
}