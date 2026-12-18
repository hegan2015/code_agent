package com.codeagent.agent;

import com.codeagent.permission.PermissionMode;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceWriteGateTest {

    @TempDir
    Path temp;

    private static AgentSession writable(String id, Path ws) {
        AgentSession s = new AgentSession(id, ws, "local-stub");
        s.mode = PermissionMode.AUTO;
        s.title = "会话-" + id;
        return s;
    }

    @Test
    void sameWorkspaceSerializesAcrossSessions() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        AgentSession a = writable("s_a", ws);
        AgentSession b = writable("s_b", ws);
        assertTrue(WorkspaceWriteGate.needsGate(a));

        SessionEventBus bus = new SessionEventBus();
        List<Map<String, Object>> events = new CopyOnWriteArrayList<>();
        bus.subscribe(b.id, (event, payload) -> {
            if ("workspace_lock".equals(event)) {
                events.add(payload);
            }
        });
        WorkspaceWriteGate gate = new WorkspaceWriteGate();

        CountDownLatch aIn = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        AtomicBoolean bAcquired = new AtomicBoolean();
        Thread ta = Thread.ofVirtual().start(() -> {
            assertTrue(gate.acquire(a, bus));
            aIn.countDown();
            try {
                releaseA.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            gate.release(a);
        });
        aIn.await();

        Thread tb = Thread.ofVirtual().start(() -> {
            if (gate.acquire(b, bus)) {
                bAcquired.set(true);
                gate.release(b);
            }
        });

        Awaitility.await().atMost(Duration.ofSeconds(3))
                .pollInterval(Duration.ofMillis(20))
                .until(() -> !events.isEmpty());
        assertFalse(events.isEmpty(), "第二个会话拿不到写锁时必须发出等待事件");
        assertEquals("waiting", events.get(0).get("state"));
        assertEquals(a.id, events.get(0).get("holder_session"), "等待事件要指明持锁会话");
        assertFalse(bAcquired.get(), "持锁期间第二个会话不得进入写入轮");
        assertTrue(b.waitingWorkspaceLock, "等待期间会话应标记 waitingWorkspaceLock");

        releaseA.countDown();
        tb.join(3000);
        assertTrue(bAcquired.get(), "持锁会话释放后等待方必须被唤醒");
        assertTrue(events.stream().anyMatch(m -> "acquired".equals(m.get("state"))));
        assertFalse(b.waitingWorkspaceLock, "拿到锁后等待标记必须清除");
        ta.join(1000);
    }

    @Test
    void differentWorkspacesDoNotBlockEachOther() throws Exception {
        AgentSession a = writable("s_a", Files.createDirectories(temp.resolve("ws_a")));
        AgentSession b = writable("s_b", Files.createDirectories(temp.resolve("ws_b")));
        SessionEventBus bus = new SessionEventBus();
        WorkspaceWriteGate gate = new WorkspaceWriteGate();

        assertTrue(gate.acquire(a, bus));
        CountDownLatch bIn = new CountDownLatch(1);
        Thread tb = Thread.ofVirtual().start(() -> {
            if (gate.acquire(b, bus)) {
                bIn.countDown();
                gate.release(b);
            }
        });
        assertTrue(bIn.await(2, TimeUnit.SECONDS), "不同工作区不应互相排队");
        gate.release(a);
        tb.join(1000);
    }

    @Test
    void readOnlyChildAndTeamSessionsBypassGate() {
        Path ws = Path.of(".").toAbsolutePath();
        AgentSession ro = writable("s_ro", ws);
        ro.mode = PermissionMode.READ_ONLY;
        assertFalse(WorkspaceWriteGate.needsGate(ro), "只读会话不参与写锁");

        AgentSession plan = writable("s_plan", ws);
        plan.mode = PermissionMode.PLAN;
        assertFalse(WorkspaceWriteGate.needsGate(plan), "PLAN 会话不参与写锁");

        AgentSession child = writable("task_x", ws);
        child.depth = 1;
        child.subagentType = "tester";
        assertFalse(WorkspaceWriteGate.needsGate(child), "子代理由父会话统一串行，不重复加锁");

        AgentSession member = writable("team_x_m1", ws);
        member.teamId = "team_x";
        assertFalse(WorkspaceWriteGate.needsGate(member), "团队成员由团队构建锁负责，不重复加锁");
    }

    @Test
    void isolatedSessionBypassesGateAndRootIsWorktree() {
        Path ws = Path.of(".").toAbsolutePath();
        AgentSession s = writable("s_iso", ws);
        Path wt = temp.resolve("wt");
        s.worktreePath = wt;
        assertFalse(WorkspaceWriteGate.needsGate(s), "隔离会话写自己的工作树，不参与主工作区闸门");
        assertEquals(wt, s.root());
        assertTrue(s.isolated());

        AgentSession plain = writable("s_plain", ws);
        assertEquals(ws, plain.root());
        assertFalse(plain.isolated());
    }

    @Test
    void turnLoopGateAllowsOnlyOneStarter() {
        AgentSession s = writable("s_loop", Path.of(".").toAbsolutePath());
        assertTrue(s.startLoop(), "首个提交开启轮次循环");
        assertFalse(s.startLoop(), "循环未结束时再次提交只能排队");
        s.endLoop();
        assertTrue(s.startLoop(), "循环结束后可再次开启");
        s.endLoop();
    }
}
