package com.codeagent.agent;

import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.context.ResourceGuard;
import com.codeagent.hook.HookBus;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.store.SessionStore;
import com.codeagent.subagent.WorktreeManager;
import com.codeagent.tool.builtin.Requirements;
import java.time.Duration;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 空闲投递回执必须以 internal 开轮：回执不是用户原话，不能进 Requirements 逐字档案。 */
class ReceiptInternalArchiveTest {

    @TempDir
    Path temp;

    @Test
    void idleReceiptDoesNotEnterRequirementsArchive() throws Exception {
        Fixture f = new Fixture();
        CountDownLatch ran = new CountDownLatch(1);
        // 模拟 AgentLoop 契约：仅 !internal 时逐字存档
        when(f.loop.run(any(), anyString(), any(), anyBoolean())).thenAnswer(call -> {
            AgentSession s = call.getArgument(0);
            if (!Boolean.TRUE.equals(call.getArgument(3))) {
                Requirements.record(s.workspace, s.id, s.turnStartRound, call.getArgument(1));
            }
            ran.countDown();
            return new AgentLoop.Turn(StopReason.completed, "ok", 1);
        });
        // 若误走非 internal 的三参开轮，这里会存档——用于抓住错误路径
        when(f.loop.run(any(), anyString(), any())).thenAnswer(call -> {
            AgentSession s = call.getArgument(0);
            Requirements.record(s.workspace, s.id, s.turnStartRound, call.getArgument(1));
            return new AgentLoop.Turn(StopReason.completed, "ok", 1);
        });

        f.manager.deliverReceipt(f.session, "[子任务 task_9 回执]\n{\"status\":\"completed\"}");

        assertTrue(ran.await(5, TimeUnit.SECONDS), "回执应自动开一轮");
        assertTrue(f.waitIdle());
        assertTrue(Requirements.entries(f.session.workspace, f.session.id).isEmpty(),
                "回执文本不得进入需求原文档案");
        assertFalse(Requirements.since(f.session.workspace, f.session.id, 0).contains("task_9"));
    }

    @Test
    void realUserSubmitStillArchivedVerbatim() throws Exception {
        Fixture f = new Fixture();
        when(f.loop.run(any(), anyString(), any())).thenAnswer(call -> {
            AgentSession s = call.getArgument(0);
            Requirements.record(s.workspace, s.id, s.turnStartRound, call.getArgument(1));
            return new AgentLoop.Turn(StopReason.completed, "ok", 1);
        });

        f.manager.submit(f.session.id, "用户真实需求：修好登录流程", false, null);

        assertTrue(f.waitIdle());
        assertTrue(Requirements.since(f.session.workspace, f.session.id, 0).contains("修好登录流程"),
                "用户原话仍须逐字存档");
    }

    private final class Fixture {
        final AppProps props = new AppProps();
        final SessionEventBus bus = new SessionEventBus();
        final AgentLoop loop = mock(AgentLoop.class);
        final SessionManager manager;
        final AgentSession session;

        Fixture() {
            props.setHome(temp.resolve("home").toString());
            props.setWorkspace(temp.toString());
            manager = new SessionManager(props, provider(loop), new SessionStore(props), bus,
                    new HookBus(List.of(), new SettingsStore(props)), new SettingsStore(props), mock(ModelCatalog.class),
                    new WorktreeManager(props, new ResourceGuard(props)));
            session = manager.create(temp.toString(), "ASK", "local-stub");
        }

        boolean waitIdle() {
            try {
                Awaitility.await().atMost(Duration.ofSeconds(5))
                        .pollInterval(Duration.ofMillis(20))
                        .until(() -> !session.loopActive());
                return true;
            } catch (ConditionTimeoutException e) {
                return false;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(value);
        return provider;
    }
}