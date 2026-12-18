package com.codeagent.agent;

import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.context.ResourceGuard;
import com.codeagent.hook.HookBus;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.store.SessionStore;
import com.codeagent.subagent.WorktreeManager;
import java.time.Duration;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 子代理/团队回执送达：空闲立即续跑一轮，运行中入队等轮次边界，不再永久停在「排队中」。 */
class ReceiptDeliveryTest {

    @TempDir
    Path temp;

    private record Event(String event, Map<String, Object> payload) {
    }

    @Test
    void idleSessionIsWokenByReceiptWithoutUserMessage() throws Exception {
        Fixture f = new Fixture();
        CountDownLatch ran = new CountDownLatch(1);
        when(f.loop.run(any(), anyString(), any(), anyBoolean())).thenAnswer(call -> {
            ran.countDown();
            return new AgentLoop.Turn(StopReason.completed, "ok", 1);
        });

        f.manager.deliverReceipt(f.session, "[子任务 task_1 回执]\n{\"status\":\"completed\"}");

        assertTrue(ran.await(5, TimeUnit.SECONDS), "回执应自动开一轮，而不是停在排队中");
        assertTrue(f.session.queue.isEmpty());
        Event delivery = f.events.stream()
                .filter(e -> "user_message".equals(e.event()))
                .filter(e -> Boolean.TRUE.equals(e.payload().get("internal")))
                .findFirst().orElseThrow();
        assertEquals(false, delivery.payload().get("queued"));
        assertTrue(f.waitIdle());
    }

    @Test
    void runningSessionKeepsReceiptQueuedAsHighPrioritySteering() {
        Fixture f = new Fixture();
        assertTrue(f.session.startLoop());
        try {
            f.manager.deliverReceipt(f.session, "[子任务 task_2 回执]\n{}");

            assertEquals(1, f.session.queue.size());
            AgentSession.UserInput queued = f.session.queue.peek();
            assertNotNull(queued);
            assertTrue(queued.highPriority());
            assertTrue(queued.internal());
            Map<String, Object> item = f.session.queuedMessages().getFirst();
            assertEquals(true, item.get("internal"));
            Event ev = f.events.stream()
                    .filter(e -> "user_message".equals(e.event()))
                    .reduce((a, b) -> b).orElseThrow();
            assertEquals(true, ev.payload().get("queued"));
            assertEquals(true, ev.payload().get("internal"));
        } finally {
            f.session.endLoop();
        }
    }

    @Test
    void cancelledSessionReceiptIsDropped() {
        Fixture f = new Fixture();
        f.session.cancelled.set(true);

        f.manager.deliverReceipt(f.session, "[子任务 task_3 回执]\n{}");

        assertTrue(f.session.queue.isEmpty());
        assertTrue(f.events.stream().noneMatch(e -> "user_message".equals(e.event())));
    }

    private final class Fixture {
        final AppProps props = new AppProps();
        final SessionEventBus bus = new SessionEventBus();
        final AgentLoop loop = mock(AgentLoop.class);
        final List<Event> events = new ArrayList<>();
        final SessionManager manager;
        final AgentSession session;

        Fixture() {
            props.setHome(temp.resolve("home").toString());
            props.setWorkspace(temp.toString());
            manager = new SessionManager(props, provider(loop), new SessionStore(props), bus,
                    new HookBus(List.of(), new SettingsStore(props)), new SettingsStore(props), mock(ModelCatalog.class),
                    new WorktreeManager(props, new ResourceGuard(props)));
            session = manager.create(temp.toString(), "ASK", "local-stub");
            bus.subscribe(session.id, (event, payload) -> events.add(new Event(event, new LinkedHashMap<>(payload))));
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
