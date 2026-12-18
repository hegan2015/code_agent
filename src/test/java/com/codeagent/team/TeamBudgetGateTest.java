package com.codeagent.team;

import com.codeagent.agent.AgentLoop;
import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionEventBus;
import com.codeagent.agent.SessionManager;
import com.codeagent.config.AppProps;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 团队金额闸默认正值；token/金额闸每轮查，超闸不等成员整轮结束即停并回执说明。 */
class TeamBudgetGateTest {

    @TempDir
    Path temp;

    @Test
    void loaderDefaultsCostBudgetToPositiveValue() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("ws"));
        Files.createDirectories(ws.resolve(".codeagent/teams"));
        Files.writeString(ws.resolve(".codeagent/teams/demo.json"), """
                {"name":"demo","lead":"lead","members":[
                  {"name":"lead","role_prompt":"统筹","tools":["ReadFile"],"owns":["*"]},
                  {"name":"dev","role_prompt":"实现","tools":["ReadFile"],"owns":["src"]}]}
                """);
        ToolRegistry registry = mock(ToolRegistry.class);
        Tool read = mock(Tool.class);
        when(read.name()).thenReturn("ReadFile");
        when(registry.visible(any())).thenReturn(List.of(read));
        ModelCatalog models = mock(ModelCatalog.class);
        when(models.names()).thenReturn(List.of());
        TeamLoader loader = new TeamLoader(new AppProps(), registry, models);
        AgentSession s = new AgentSession("s_team", ws, "local-stub");

        TeamLoader.Loaded l = loader.load(s, "demo", new ToolContext(s, ws, List.of()));
        assertNull(l.error());
        assertEquals(0, new java.math.BigDecimal("5.0").compareTo(l.team().limits().totalCostBudget()),
                "金额预算缺省必须是正值闸，不能是 -1 无闸");

        Files.writeString(ws.resolve(".codeagent/teams/demo.json"), """
                {"name":"demo","lead":"lead","limits":{"total_cost_budget":9},
                 "members":[{"name":"lead","role_prompt":"统筹","tools":["ReadFile"]}]}
                """);
        TeamLoader.Loaded explicit = loader.load(s, "demo", new ToolContext(s, ws, List.of()));
        assertNull(explicit.error());
        assertEquals(0, new java.math.BigDecimal("9.0").compareTo(explicit.team().limits().totalCostBudget()),
                "显式配置优先于默认值");
    }

    @Test
    void perRoundBudgetEventStopsMemberBeforeTurnEnds() throws Exception {
        TeamLoader loader = mock(TeamLoader.class);
        TeamOwnership ownership = mock(TeamOwnership.class);
        SessionManager sessions = mock(SessionManager.class);
        SessionEventBus bus = new SessionEventBus();
        AgentLoop loop = mock(AgentLoop.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // 成员整轮一直不结束：闸若只在轮末查，这里永远不会触发
        when(loop.run(any(), anyString())).thenAnswer(inv -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return null;
        });
        TeamRunner runner = new TeamRunner(loader, ownership, sessions, bus, mock(ModelCatalog.class), provider(loop));
        AgentSession parent = new AgentSession("p_team", temp, "local-stub");
        when(sessions.context(parent)).thenReturn(new ToolContext(parent, temp, List.of()));
        when(sessions.all()).thenReturn(List.of(parent));
        TeamLoader.Team def = new TeamLoader.Team("demo", "lead",
                List.of(new TeamLoader.Member("lead", "统筹", List.of("ReadFile"), List.of(), "default")),
                new TeamLoader.Limits(5, 50, 100L, new java.math.BigDecimal("-1"), -1), List.of());
        when(loader.load(eq(parent), eq("demo"), any())).thenReturn(new TeamLoader.Loaded(def, null));

        TeamRunner.Started st = runner.start(parent, "demo", "目标");
        assertNull(st.error());
        assertTrue(entered.await(5, TimeUnit.SECONDS), "lead 的长轮应已在跑");
        AgentSession lead = runner.roster(st.teamId()).get("lead");
        lead.promptTokens = 500;

        // 轮次边界事件（整轮尚未结束）即触发查闸
        bus.emit(lead.id, "budget", Map.of("turn_rounds", 1));

        assertTrue(lead.interruptRequested.get(), "超闸应立即停该成员，不等整轮结束");
        verify(sessions, timeout(2000)).deliverReceipt(eq(parent), contains("触硬闸"));
        assertTrue(runner.status().stream().anyMatch(m -> st.teamId().equals(m.get("team_id"))
                && Boolean.TRUE.equals(m.get("terminated"))));
        release.countDown();
    }

    @Test
    void defaultMemberUnderAutoParentResolvesToConcreteModel() throws Exception {
        TeamLoader loader = mock(TeamLoader.class);
        TeamOwnership ownership = mock(TeamOwnership.class);
        SessionManager sessions = mock(SessionManager.class);
        SessionEventBus bus = new SessionEventBus();
        AgentLoop loop = mock(AgentLoop.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(loop.run(any(), anyString())).thenAnswer(inv -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return null;
        });
        ModelCatalog models = mock(ModelCatalog.class);
        when(models.strongDefault()).thenReturn("m-strong");
        TeamRunner runner = new TeamRunner(loader, ownership, sessions, bus, models, provider(loop));
        AgentSession parent = new AgentSession("p_team", temp, ModelCatalog.AUTO);
        when(sessions.context(parent)).thenReturn(new ToolContext(parent, temp, List.of()));
        when(sessions.all()).thenReturn(List.of(parent));
        TeamLoader.Team def = new TeamLoader.Team("demo", "lead",
                List.of(new TeamLoader.Member("lead", "统筹", List.of("ReadFile"), List.of(), "default")),
                new TeamLoader.Limits(5, 50, 100L, new java.math.BigDecimal("-1"), -1), List.of());
        when(loader.load(eq(parent), eq("demo"), any())).thenReturn(new TeamLoader.Loaded(def, null));

        TeamRunner.Started st = runner.start(parent, "demo", "目标");
        assertNull(st.error());
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        AgentSession lead = runner.roster(st.teamId()).get("lead");
        assertNotEquals(ModelCatalog.AUTO, lead.modelName, "default 成员不能继承虚拟模型名 AUTO");
        assertEquals("m-strong", lead.modelName);
        release.countDown();
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(value);
        return provider;
    }
}