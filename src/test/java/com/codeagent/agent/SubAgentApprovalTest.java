package com.codeagent.agent;

import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.context.CostAccountant;
import com.codeagent.context.PricingTable;
import com.codeagent.context.ResourceGuard;
import com.codeagent.hook.HookBus;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.permission.PermissionChain;
import com.codeagent.permission.SessionApprovalHost;
import com.codeagent.store.SessionStore;
import com.codeagent.subagent.WorktreeManager;
import com.codeagent.tool.ToolRegistry;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SubAgentApprovalTest {

    @TempDir
    Path temp;

    @Test
    void childApprovalIsResolvedOnOwnerWithoutChangingOwnerPhase() throws Exception {
        AppProps props = new AppProps();
        props.setHome(temp.resolve("home").toString());
        props.setWorkspace(temp.toString());
        props.setHeadless(false);
        props.setApprovalTimeoutMs(5000);
        SessionEventBus bus = new SessionEventBus();
        SettingsStore settings = new SettingsStore(props);
        HookBus hooks = new HookBus(List.of(), settings);
        ModelCatalog models = mock(ModelCatalog.class);
        SessionStore store = new SessionStore(props);
        AgentLoop loop = mock(AgentLoop.class);
        SessionManager sessions = new SessionManager(props, provider(loop), store, bus, hooks, settings, models,
                new WorktreeManager(props, new ResourceGuard(props)));
        AgentSession owner = sessions.create(temp.toString(), "ASK", "local-stub");
        AgentSession child = new AgentSession("task_test", temp, "local-stub");
        child.ownerSession = owner;
        child.enterRunning();
        SessionApprovalHost host = new SessionApprovalHost(props, bus, hooks);
        CountDownLatch asked = new CountDownLatch(1);
        bus.subscribe(owner.id, (event, payload) -> {
            if ("permission_ask".equals(event)) {
                asked.countDown();
            }
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Map<String, Object> args = Map.of("command", "echo ok");
        Future<SessionApprovalHost.Outcome> response = executor.submit(
                () -> host.request(child, "Bash", args, "test", "test"));

        assertTrue(asked.await(2, TimeUnit.SECONDS));
        String requestId = owner.approvals.keySet().iterator().next();
        assertNotNull(owner.approvals.get(requestId));
        assertEquals("task_test", owner.approvals.get(requestId).requestedBy.id);
        assertEquals(SessionState.IDLE, owner.state);

        sessions.resolveApproval(owner.id, requestId, "allow", "session", "approved");

        assertEquals("allow", response.get(2, TimeUnit.SECONDS).decision());
        assertEquals(SessionState.RUNNING, child.state);
        assertEquals(SessionState.IDLE, owner.state);
        assertTrue(owner.sessionAllows.containsKey(PermissionChain.signature("Bash", args)));
        assertTrue(child.sessionAllows.containsKey(PermissionChain.signature("Bash", args)));
        executor.shutdownNow();
    }

    @Test
    void directoryScopeIsStoredForOwnerAndRequester() {
        SessionManager sessions = manager();
        AgentSession owner = sessions.create(temp.toString(), "ASK", "local-stub");
        AgentSession child = new AgentSession("task_test", temp, "local-stub");
        child.ownerSession = owner;
        AgentSession.ApprovalRequest req = pending(owner, child, "WriteFile",
                Map.of("path", "src/A.java", "content", "x"));

        Map<String, Object> out = sessions.resolveApproval(owner.id, req.requestId, "allow", "session_dir", null);

        String dir = temp.resolve("src").toAbsolutePath().normalize().toString();
        assertEquals("user_dir", out.get("by"));
        assertTrue(owner.sessionDirAllows.containsKey(dir));
        assertTrue(child.sessionDirAllows.containsKey(dir));
    }

    @Test
    void directoryScopeIsRejectedWhenApprovalHasNoPath() {
        SessionManager sessions = manager();
        AgentSession owner = sessions.create(temp.toString(), "ASK", "local-stub");
        AgentSession.ApprovalRequest req = pending(owner, owner, "Bash", Map.of("command", "echo ok"));

        Assertions.assertThrows(IllegalArgumentException.class,
                () -> sessions.resolveApproval(owner.id, req.requestId, "allow", "session_dir", null));
    }

    private SessionManager manager() {
        AppProps props = new AppProps();
        props.setHome(temp.resolve("home").toString());
        props.setWorkspace(temp.toString());
        props.setHeadless(false);
        props.setApprovalTimeoutMs(5000);
        return new SessionManager(props, provider(mock(AgentLoop.class)), new SessionStore(props),
                new SessionEventBus(), new HookBus(List.of(), new SettingsStore(props)),
                new SettingsStore(props), mock(ModelCatalog.class),
                new WorktreeManager(props, new ResourceGuard(props)));
    }

    private static AgentSession.ApprovalRequest pending(AgentSession owner, AgentSession requester,
                                                       String tool, Map<String, Object> args) {
        AgentSession.ApprovalRequest req = new AgentSession.ApprovalRequest();
        req.requestId = "ap_test";
        req.tool = tool;
        req.args = args;
        req.requestedBy = requester;
        req.expiresAt = System.currentTimeMillis() + 5000;
        owner.approvals.put(req.requestId, req);
        return req;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(value);
        return provider;
    }
}
