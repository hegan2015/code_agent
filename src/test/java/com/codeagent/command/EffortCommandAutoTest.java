package com.codeagent.command;

import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionManager;
import com.codeagent.config.AppProps;
import com.codeagent.context.ContextManager;
import com.codeagent.context.CostAccountant;
import com.codeagent.context.PricingTable;
import com.codeagent.context.ResourceGuard;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.llm.ModelRouter;
import com.codeagent.mcp.McpManager;
import com.codeagent.memory.MemoryService;
import com.codeagent.permission.ApprovalHost;
import com.codeagent.skill.SkillsLoader;
import com.codeagent.store.SessionStore;
import com.codeagent.subagent.WorktreeManager;
import com.codeagent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** /effort auto：撤掉覆盖而不是把 auto 当显式值写入，避免压掉模型/全局默认档。 */
class EffortCommandAutoTest {

    @TempDir
    Path temp;

    private Command.Handler effortHandler() {
        AppProps props = new AppProps();
        props.setHome(temp.toString());
        props.setWorkspace(temp.toString());
        BuiltinCommands commands = new BuiltinCommands(props, mock(SessionManager.class), mock(ContextManager.class),
                mock(CostAccountant.class), mock(ResourceGuard.class), mock(PricingTable.class),
                mock(SkillsLoader.class), mock(MemoryService.class), mock(SessionStore.class),
                mock(ToolRegistry.class), mock(ModelCatalog.class), mock(ModelRouter.class),
                mock(ApprovalHost.class), provider(mock(McpManager.class)),
                provider(mock(WorktreeManager.class)));
        return commands.list().stream().filter(c -> "effort".equals(c.name()))
                .findFirst().orElseThrow().handler();
    }

    @Test
    void autoRemovesOverrideInsteadOfWritingIt() {
        AgentSession s = new AgentSession("s_eff", temp, "local-stub");
        Command.Handler h = effortHandler();

        assertTrue(h.handle(s, "low", false).ok());
        assertEquals("low", s.extra.get("reasoning_effort"));

        Command.Result r = h.handle(s, "auto", false);
        assertTrue(r.ok());
        assertFalse(s.extra.containsKey("reasoning_effort"), "auto 不得作为显式覆盖值留在会话里");
        assertTrue(r.text().contains("跟随模型/全局"), "回复须说明 auto=跟随模型/全局");
    }

    @Test
    void offIsStoredAsExplicitValueAndExplained() {
        AgentSession s = new AgentSession("s_eff2", temp, "local-stub");
        Command.Result r = effortHandler().handle(s, "off", false);

        assertTrue(r.ok());
        assertEquals("off", s.extra.get("reasoning_effort"));
        assertTrue(r.text().contains("不发送该参数"));
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(value);
        return provider;
    }
}