package com.codeagent.subagent;

import com.codeagent.agent.AgentEventListener;
import com.codeagent.agent.AgentLoop;
import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionEventBus;
import com.codeagent.agent.SessionManager;
import com.codeagent.agent.StopReason;
import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.context.CostAccountant;
import com.codeagent.context.PricingTable;
import com.codeagent.hook.HookBus;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.store.SessionStore;
import com.codeagent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SubAgentRunnerTest {

    @TempDir
    Path temp;

    @Test
    void childRunsWithoutBecomingAVisibleSessionOrWritingItsOwnTrajectory() {
        Fixture f = new Fixture();
        when(f.loop.run(any(), anyString())).thenAnswer(call -> {
            AgentSession child = call.getArgument(0);
            f.bus.emit(child.id, "message", Map.of("role", "assistant", "content", "child-only"));
            f.bus.emit(child.id, "tool_call", Map.of("round", 1, "name", "ReadFile", "args", Map.of()));
            return new AgentLoop.Turn(StopReason.completed, "child result", 1);
        });

        SubAgentRunner.Dispatch dispatch = f.runner.dispatch(f.parent, "inspect", "prompt", "explore", "default", false, null);

        assertNull(dispatch.error());
        assertFalse(f.sessions.all().stream().anyMatch(s -> dispatch.taskId().equals(s.id)));
        assertFalse(f.store.list().stream().anyMatch(row -> dispatch.taskId().equals(row.get("session_id"))));
        assertTrue(f.events.stream().anyMatch(e -> "subagent_progress".equals(e.event())));
    }

    @Test
    void childInheritsParentTurnModelWhenNoExplicitModel() {
        Fixture f = new Fixture();
        f.parent.modelName = ModelCatalog.AUTO;
        f.parent.lastModelUsed = "deepseek-flash";
        String[] childModel = new String[1];
        when(f.loop.run(any(), anyString())).thenAnswer(call -> {
            AgentSession s = call.getArgument(0);
            if (s.depth > 0) childModel[0] = s.modelName;
            return new AgentLoop.Turn(StopReason.completed, "ok", 0);
        });

        SubAgentRunner.Dispatch dispatch = f.runner.dispatch(f.parent, "inspect", "prompt", "explore", "default", false, null);

        assertNull(dispatch.error());
        assertEquals("deepseek-flash", childModel[0]);
    }

    @Test
    void childProgressIsVisibleOnParentWithToolAndRoundDetails() {
        Fixture f = new Fixture();
        // explore 回执核对不过会重试一次：只在首次运行发进度，断言才只针对「进度转发」本身
        java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
        when(f.loop.run(any(), anyString())).thenAnswer(call -> {
            AgentSession child = call.getArgument(0);
            if (runs.getAndIncrement() == 0) {
                f.bus.emit(child.id, "budget", Map.of("turn_rounds", 2, "max_rounds", 30));
                f.bus.emit(child.id, "tool_call", Map.of("round", 2, "name", "ReadFile", "args", Map.of()));
                f.bus.emit(child.id, "tool_result", Map.of("tool_use_id", "t1", "ok", true));
            }
            return new AgentLoop.Turn(StopReason.completed, "done", 2);
        });

        SubAgentRunner.Dispatch dispatch = f.runner.dispatch(f.parent, "inspect", "prompt", "explore", "default", false, null);

        Map<String, Object> progress = f.events.stream()
                .filter(e -> "subagent_progress".equals(e.event()))
                .map(Event::payload)
                .filter(p -> dispatch.taskId().equals(p.get("task_id")))
                .reduce((first, second) -> second).orElseThrow();
        assertEquals("explore", progress.get("type"));
        assertEquals(2, ((Number) progress.get("round")).intValue());
        assertEquals("ReadFile", progress.get("last_tool"));
        assertEquals(1, ((Number) progress.get("completed_tools")).intValue());
    }

    @Test
    void childExceptionProducesFailedReceiptWithoutLeavingSession() {
        Fixture f = new Fixture();
        when(f.loop.run(any(), anyString())).thenThrow(new IllegalStateException("boom"));

        SubAgentRunner.Dispatch dispatch = f.runner.dispatch(f.parent, "inspect", "prompt", "general-purpose", "default", false, null);

        assertNull(dispatch.error());
        assertNotNull(f.runner.summary(dispatch.taskId()));
        assertEquals("failed", f.runner.summary(dispatch.taskId()).get("status"));
        assertTrue(f.events.stream().anyMatch(e -> "subagent_done".equals(e.event())
                && dispatch.taskId().equals(e.payload().get("task_id"))));
        assertFalse(f.sessions.all().stream().anyMatch(s -> dispatch.taskId().equals(s.id)));
    }

    @Test
    void cancellingParentCancelsRunningChildAndEmitsTerminalReceipt() throws Exception {
        Fixture f = new Fixture();
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CompletableFuture<Event> done = new java.util.concurrent.CompletableFuture<>();
        f.bus.subscribe(f.parent.id, (event, payload) -> {
            if ("subagent_done".equals(event)) {
                done.complete(new Event(event, payload));
            }
        });
        when(f.loop.run(any(), anyString())).thenAnswer(call -> {
            entered.countDown();
            release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return new AgentLoop.Turn(StopReason.completed, "late result", 1);
        });

        SubAgentRunner.Dispatch dispatch = f.runner.dispatch(f.parent, "inspect", "prompt", "explore", "default", true, null);
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        AgentSession.SubAgentTask task = f.parent.subagentTasks.get(dispatch.taskId());
        assertTrue(f.sessions.cancel(f.parent.id));

        assertTrue(task.execution.cancelled.get());
        assertEquals("cancelled", task.snapshot().get("status"));
        release.countDown();
        Event receipt = done.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals("cancelled", ((Map<?, ?>) receipt.payload().get("summary")).get("status"));
    }

    @Test
    void receiptRetryCoversWritableAndReadOnlyTypesWithIssues() {
        Map<String, Object> failed = new LinkedHashMap<>();
        failed.put("receipt_check", Map.of("ok", false,
                "issues", List.of("声明改动但文件不存在：A.java")));
        assertTrue(SubAgentRunner.shouldRetryReceipt("general-purpose", failed));
        assertTrue(SubAgentRunner.shouldRetryReceipt("explore", failed), "只读探索的结论/引用不实也要重述一次");
        assertTrue(SubAgentRunner.shouldRetryReceipt("verify", failed));
        assertFalse(SubAgentRunner.shouldRetryReceipt("plan", failed), "未列入的类型不重试");
        assertFalse(SubAgentRunner.shouldRetryReceipt("general-purpose",
                Map.of("receipt_check", Map.of("ok", true, "issues", List.of()))));
        assertFalse(SubAgentRunner.shouldRetryReceipt("general-purpose", Map.of()));
    }

    private record Event(String event, Map<String, Object> payload) {
    }

    private final class Fixture {
        final AppProps props = new AppProps();
        final SessionEventBus bus = new SessionEventBus();
        final AgentLoop loop = mock(AgentLoop.class);
        final ObjectProvider<AgentLoop> loopProvider = provider(loop);
        final ModelCatalog models = mock(ModelCatalog.class);
        final AgentTypeLoader types = mock(AgentTypeLoader.class);
        final WorktreeManager worktrees = mock(WorktreeManager.class);
        final List<Event> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        final SessionStore store;
        final SessionManager sessions;
        final SubAgentRunner runner;
        final AgentSession parent;

        Fixture() {
            props.setHome(temp.resolve("home").toString());
            props.setWorkspace(temp.toString());
            props.setMaxSubagents(2);
            store = new SessionStore(props);
            HookBus hooks = new HookBus(List.of(), new SettingsStore(props));
            sessions = new SessionManager(props, loopProvider, store, bus, hooks, new SettingsStore(props), models,
                    new WorktreeManager(props, new com.codeagent.context.ResourceGuard(props)));
            CostAccountant cost = new CostAccountant(new PricingTable(props));
            runner = new SubAgentRunner(props, loopProvider, sessions, bus, cost, models, provider(mock(ToolRegistry.class)),
                    types, worktrees, hooks);
            when(types.scan(any())).thenReturn(Map.of());
            parent = sessions.create(temp.toString(), "ASK", "local-stub");
            bus.subscribe(parent.id, (event, payload) -> events.add(new Event(event, new LinkedHashMap<>(payload))));
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(value);
        return provider;
    }
}
