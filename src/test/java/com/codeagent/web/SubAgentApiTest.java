package com.codeagent.web;

import com.codeagent.agent.AgentLoop;
import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionEventBus;
import com.codeagent.agent.SessionManager;
import com.codeagent.command.CommandRegistry;
import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.index.FileIndex;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.mcp.McpManager;
import com.codeagent.skill.SkillsLoader;
import com.codeagent.store.SessionStore;
import com.codeagent.team.TeamRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SubAgentApiTest {

    @TempDir
    Path temp;

    @Test
    void tasksEndpointIncludesSubAgentProgressAlongsideBashTasks() {
        Fixture f = new Fixture();
        AgentSession child = new AgentSession("task_live", temp, "local-stub");
        AgentSession.SubAgentTask task = new AgentSession.SubAgentTask("task_live", "explore", "inspect", child);
        task.markRunning();
        task.currentTool = "ReadFile";
        task.round = 2;
        f.parent.subagentTasks.put(task.taskId, task);
        AgentSession.BackgroundTask bash = new AgentSession.BackgroundTask();
        bash.taskId = "bash_live";
        bash.command = "pwd";
        f.parent.tasks.put(bash.taskId, bash);

        List<Map<String, Object>> tasks = f.controller.tasks(f.parent.id);

        assertEquals(2, tasks.size());
        Map<String, Object> subagent = tasks.stream().filter(t -> "subagent".equals(t.get("kind"))).findFirst().orElseThrow();
        assertEquals("running", subagent.get("status"));
        assertEquals("ReadFile", subagent.get("current_tool"));
        assertEquals(2, ((Number) subagent.get("round")).intValue());
        assertFalse(subagent.containsKey("execution"));
        assertTrue(tasks.stream().anyMatch(t -> "bash".equals(t.get("kind"))));
    }

    @Test
    void sessionListHidesLegacySubAgentTrajectoriesWithoutDeletingThem() {
        Fixture f = new Fixture();
        AgentSession legacy = new AgentSession("task_legacy", temp, "local-stub");
        f.store.append(legacy, "session_start", Map.of("session_id", legacy.id));
        f.store.archive(legacy.id);

        Map<String, Object> listed = f.controller.list();

        assertFalse(((List<?>) listed.get("persisted")).stream()
                .anyMatch(row -> legacy.id.equals(((Map<?, ?>) row).get("session_id"))));
        assertFalse(((List<?>) listed.get("archived")).stream()
                .anyMatch(row -> legacy.id.equals(((Map<?, ?>) row).get("session_id"))));
        assertFalse(f.store.listArchived().isEmpty());
    }

    private final class Fixture {
        final SessionManager sessions = mock(SessionManager.class);
        final SessionStore store;
        final AgentSession parent = new AgentSession("s_parent", temp, "local-stub");
        final ApiController controller;

        Fixture() {
            AppProps props = new AppProps();
            props.setHome(temp.resolve("home").toString());
            props.setWorkspace(temp.toString());
            store = new SessionStore(props);
            when(sessions.all()).thenReturn(List.of(parent));
            when(sessions.get(parent.id)).thenReturn(parent);
            controller = new ApiController(sessions, mock(AgentLoop.class), mock(SseHub.class), mock(SessionEventBus.class),
                    mock(CommandRegistry.class), store, mock(SkillsLoader.class), mock(McpManager.class),
                    mock(ModelCatalog.class), mock(TeamRunner.class), props, mock(FileIndex.class), mock(SettingsStore.class),
                    mock(com.codeagent.checkpoint.CheckpointService.class), mock(com.codeagent.git.GitService.class),
                    mock(com.codeagent.subagent.WorktreeManager.class),
                    new com.codeagent.context.CostAccountant(new com.codeagent.context.PricingTable(props)),
                    mock(com.codeagent.index.VectorIndex.class), mock(com.codeagent.lsp.LspManager.class),
                    mock(com.codeagent.llm.ModelRouter.class));
        }
    }
}
