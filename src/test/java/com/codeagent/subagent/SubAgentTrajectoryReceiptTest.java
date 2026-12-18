package com.codeagent.subagent;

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
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 回执以子会话真实轨迹为基底：轨迹外的声明标未核实；explore/verify 重试后仍失败降 partial；父无闸时子有独立金额闸。 */
class SubAgentTrajectoryReceiptTest {

    @TempDir
    Path temp;

    @SuppressWarnings("unchecked")
    private static List<String> issues(Map<String, Object> summary) {
        return (List<String>) ((Map<String, Object>) summary.get("receipt_check")).get("issues");
    }

    private SubAgentRunner runner(SessionManager sessions, AgentLoop loop) {
        AppProps props = new AppProps();
        props.setHome(temp.resolve("home").toString());
        props.setWorkspace(temp.toString());
        HookBus hooks = new HookBus(List.of(), new SettingsStore(props));
        return new SubAgentRunner(props, provider(loop), sessions, new SessionEventBus(),
                new CostAccountant(new PricingTable(props)), mock(ModelCatalog.class),
                provider(mock(ToolRegistry.class)), mock(AgentTypeLoader.class),
                mock(WorktreeManager.class), hooks);
    }

    @Test
    void declaredFileOutsideTrajectoryIsFlaggedUnverified() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("ws1"));
        Files.writeString(ws.resolve("real.txt"), "x");
        Files.writeString(ws.resolve("ghost.txt"), "x");
        AgentSession child = new AgentSession("task_t1", ws, "local-stub");
        child.turnFiles = List.of(Map.of("path", "real.txt"));
        SubAgentRunner runner = runner(mock(SessionManager.class), mock(AgentLoop.class));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("changed_files", List.of(
                Map.of("path", "real.txt", "change", "modified"),
                Map.of("path", "ghost.txt", "change", "modified")));
        summary.put("citations", List.of(Map.of("file", "real.txt", "line", 1)));
        runner.attachReceipt(summary, child);

        Map<String, Object> check = (Map<String, Object>) summary.get("receipt_check");
        assertFalse((Boolean) check.get("ok"));
        assertTrue(issues(summary).stream().anyMatch(s -> s.contains("未核实") && s.contains("ghost.txt")),
                "轨迹中不存在的声明文件必须进 issues 并标未核实：" + issues(summary));
        assertTrue(issues(summary).stream().noneMatch(s -> s.contains("真实轨迹中：real.txt")),
                "真实动过的文件不应被误标");
    }

    @Test
    void citationOutsideTrajectoryIsFlaggedUnverified() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("ws2"));
        Files.writeString(ws.resolve("seen.txt"), "alpha\n");
        Files.writeString(ws.resolve("never.txt"), "beta\n");
        AgentSession child = new AgentSession("task_t2", ws, "local-stub");
        child.recordReadLedger("seen.txt", "hash", 1, true);
        SubAgentRunner runner = runner(mock(SessionManager.class), mock(AgentLoop.class));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("changed_files", List.of());
        summary.put("citations", List.of(
                Map.of("file", "seen.txt", "line", 1),
                Map.of("file", "never.txt", "line", 1)));
        runner.attachReceipt(summary, child);

        assertTrue(issues(summary).stream().anyMatch(s -> s.contains("未核实") && s.contains("never.txt")));
        assertTrue(issues(summary).stream().noneMatch(s -> s.contains("真实轨迹中：seen.txt")));
    }

    @Test
    void exploreAndVerifyRetryThenDowngradeToPartial() {
        Map<String, Object> failed = Map.of("receipt_check",
                Map.of("ok", false, "issues", List.of("引用文件不存在：Ghost.java")));
        assertTrue(SubAgentRunner.shouldRetryReceipt("explore", failed));
        assertTrue(SubAgentRunner.shouldRetryReceipt("verify", failed));
        assertTrue(SubAgentRunner.shouldRetryReceipt("general-purpose", failed));
        assertFalse(SubAgentRunner.shouldRetryReceipt("plan", failed));

        AgentSession child = new AgentSession("task_t3", temp, "local-stub");
        AgentSession.SubAgentTask task = new AgentSession.SubAgentTask("task_t3", "explore", "d", child);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("status", "completed");
        summary.put("receipt_check", Map.of("ok", false,
                "issues", List.of("未核实：引用文件不在子会话真实轨迹中：Ghost.java")));
        SubAgentRunner.applyReceiptCheck(task, summary);

        assertEquals("partial", summary.get("status"), "只读子任务重试后仍失败应降 partial 而非保持 completed");
        assertTrue(((List<?>) summary.get("open_questions")).stream()
                .anyMatch(o -> String.valueOf(o).contains("未核实")));
    }

    @Test
    void childGetsIndependentHardCostWhenParentUngated() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("ws4"));
        SessionManager sessions = mock(SessionManager.class);
        AgentSession parent = new AgentSession("p_sub", ws, "local-stub");
        when(sessions.context(parent)).thenReturn(new ToolContext(parent, ws, List.of()));
        AgentLoop loop = mock(AgentLoop.class);
        java.math.BigDecimal[] captured = new java.math.BigDecimal[1];
        when(loop.run(any(), anyString())).thenAnswer(call -> {
            AgentSession c = call.getArgument(0);
            if (c.depth > 0) {
                captured[0] = c.hardCost;
            }
            return new AgentLoop.Turn(StopReason.completed, "ok", 1);
        });
        SubAgentRunner runner = runner(sessions, loop);

        parent.hardCost = java.math.BigDecimal.ZERO;
        runner.dispatch(parent, "d", "prompt", "general-purpose", "default", false, null);
        assertEquals(0, new java.math.BigDecimal("2.0").compareTo(captured[0]), "父无闸（0）时子会话须有独立默认上限");

        parent.hardCost = java.math.BigDecimal.ONE.negate();
        runner.dispatch(parent, "d", "prompt", "general-purpose", "default", false, null);
        assertEquals(0, new java.math.BigDecimal("2.0").compareTo(captured[0]), "父无闸（-1）同样兜底");

        parent.hardCost = java.math.BigDecimal.valueOf(8);
        runner.dispatch(parent, "d", "prompt", "general-purpose", "default", false, null);
        assertEquals(0, java.math.BigDecimal.valueOf(8).compareTo(captured[0]), "父有闸时随父");
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(value);
        return provider;
    }
}