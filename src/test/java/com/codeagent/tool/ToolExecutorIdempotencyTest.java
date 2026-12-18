package com.codeagent.tool;

import com.codeagent.agent.AgentEventListener;
import com.codeagent.agent.AgentSession;
import com.codeagent.hook.HookBus;
import com.codeagent.llm.ChatMessage;
import com.codeagent.llm.ToolCall;
import com.codeagent.permission.PermissionChain;
import com.codeagent.permission.PermissionDecision;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ToolExecutorIdempotencyTest {

    @TempDir
    Path tmp;

    private final AtomicInteger runs = new AtomicInteger();
    private final CountDownLatch release = new CountDownLatch(1);

    private Tool tool(long timeoutMs) {
        return new Tool() {
            @Override
            public String name() {
                return "Echo";
            }

            @Override
            public Map<String, Object> spec() {
                return Map.of("name", "Echo", "description", "echo",
                        "parameters", Map.of("type", "object"));
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public long timeoutMs() {
                return timeoutMs;
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                int n = runs.incrementAndGet();
                if (timeoutMs > 0) {
                    try {
                        release.await(500, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return ToolResult.ok("ran-" + n);
            }
        };
    }

    private ToolExecutor executor(Tool tool) {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.find(any(), any())).thenReturn(tool);
        PermissionChain chain = mock(PermissionChain.class);
        when(chain.evaluate(any(), any(), any())).thenReturn(PermissionDecision.allow(0, "ok"));
        HookBus hooks = mock(HookBus.class);
        when(hooks.fire(any(), any(), any()))
                .thenReturn(new HookBus.Result(false, "", "test", List.of(), List.of()));
        return new ToolExecutor(registry, chain, null, hooks, null);
    }

    private static ToolCall call(String id) {
        ToolCall c = new ToolCall();
        c.id = id;
        c.name = "Echo";
        c.arguments = Map.of("x", 1);
        return c;
    }

    @Test
    void sameToolCallIdReplaysWithoutReExecuting() {
        ToolExecutor ex = executor(tool(0));
        AgentSession s = new AgentSession("s_idem1", tmp, "local-stub");
        ToolContext ctx = new ToolContext(s, tmp, List.of());
        List<Map<String, Object>> events = new ArrayList<>();
        AgentEventListener listener = (event, payload) -> {
            if ("tool_result".equals(event)) {
                events.add(payload);
            }
        };

        ToolResult first = ex.execute(s, ctx, call("call_1"), 1, listener);
        assertTrue(first.ok);
        assertEquals("ran-1", first.text);
        assertEquals(1, runs.get());

        ToolResult again = ex.execute(s, ctx, call("call_1"), 2, listener);
        assertTrue(again.ok);
        assertEquals(1, runs.get(), "同 tool_call_id 重放不得再次执行工具");
        assertTrue(again.text.startsWith("[幂等重放]"), again.text);
        assertTrue(again.text.contains("ran-1"), again.text);
        assertEquals(Boolean.TRUE, events.get(events.size() - 1).get("replayed"));
    }

    @Test
    void restoredHistoryReplaysKnownAndMarksUnknown() {
        ToolExecutor ex = executor(tool(0));
        AgentSession s = new AgentSession("s_idem2", tmp, "local-stub");
        ChatMessage assistant = ChatMessage.assistant("");
        ToolCall answered = call("hist_ok");
        ToolCall missing = call("hist_unknown");
        assistant.toolCalls.add(answered);
        assistant.toolCalls.add(missing);
        s.history.add(assistant);
        s.history.add(ChatMessage.tool("hist_ok", "历史结果正文"));
        s.rebuildReplayedFromHistory();
        s.markUnknownToolCalls();

        assertTrue(s.unknownToolCalls.contains("hist_unknown"));
        assertFalse(s.unknownToolCalls.contains("hist_ok"));

        ToolContext ctx = new ToolContext(s, tmp, List.of());
        ToolResult replay = ex.execute(s, ctx, call("hist_ok"), 1, null);
        assertEquals(0, runs.get(), "恢复历史里已有结果的调用重放时不得再执行");
        assertTrue(replay.text.contains("[幂等重放]"));
        assertTrue(replay.text.contains("历史结果正文"));
    }

    @Test
    void timeoutMarksResultUnknown() {
        ToolExecutor ex = executor(tool(40));
        AgentSession s = new AgentSession("s_idem3", tmp, "local-stub");
        ToolContext ctx = new ToolContext(s, tmp, List.of());
        ToolResult r = ex.execute(s, ctx, call("slow_1"), 1, null);
        release.countDown();
        assertFalse(r.ok);
        assertTrue(r.text.contains("结果未知"), r.text);
        assertTrue(s.unknownToolCalls.contains("slow_1"));
    }
}
