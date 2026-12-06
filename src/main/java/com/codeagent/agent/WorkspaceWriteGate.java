package com.codeagent.agent;

import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 同一工作区的工具执行段跨会话串行（公平锁），模型调用等非落盘阶段不占锁，
 * 因此同工作区多个可写会话可以并行推进，只在真正执行工具时互斥。
 * 只闸顶层可写会话：子代理跟随父会话、团队成员由团队构建锁约束，不重复加锁。
 * 等待不计活跃时长，可用中断/取消唤醒；等待与获得都通过 workspace_lock 事件对 UI 可见。
 */
@Component
public class WorkspaceWriteGate {

    private static final long POLL_MS = 500;

    private final Map<String, Gate> gates = new ConcurrentHashMap<>();

    private static final class Gate {
        final ReentrantLock lock = new ReentrantLock(true);
        volatile AgentSession holder;
    }

    /** 只读/PLAN 不写文件；子代理与团队成员由上层串行，不重复参与。隔离会话写自己的工作树，不参与主工作区闸门。 */
    public static boolean needsGate(AgentSession s) {
        return s.mode != null && s.mode.writesAllowed() && s.worktreePath == null
                && s.depth == 0 && s.subagentType == null && s.teamId == null;
    }

    /** 阻塞获取写锁；返回 false 表示等待期间被取消或中断，调用方不得执行本轮。 */
    public boolean acquire(AgentSession s, SessionEventBus bus) {
        Gate gate = gates.computeIfAbsent(key(s.workspace), k -> new Gate());
        long start = System.currentTimeMillis();
        boolean waited = false;
        while (true) {
            if (s.cancelled.get() || s.interruptRequested.get()) {
                s.waitingWorkspaceLock = false;
                return false;
            }
            try {
                if (gate.lock.tryLock(POLL_MS, TimeUnit.MILLISECONDS)) {
                    break;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                s.waitingWorkspaceLock = false;
                return false;
            }
            if (!waited) {
                waited = true;
                s.waitingWorkspaceLock = true;
                AgentSession holder = gate.holder;
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("state", "waiting");
                if (holder != null) {
                    p.put("holder_session", holder.id);
                    p.put("holder_title", holder.title);
                }
                bus.emit(s.id, "workspace_lock", p);
            }
        }
        s.waitingWorkspaceLock = false;
        gate.holder = s;
        if (waited) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("state", "acquired");
            p.put("waited_ms", System.currentTimeMillis() - start);
            bus.emit(s.id, "workspace_lock", p);
        }
        return true;
    }

    public void release(AgentSession s) {
        Gate gate = gates.get(key(s.workspace));
        if (gate == null || gate.holder != s || !gate.lock.isHeldByCurrentThread()) {
            return;
        }
        gate.holder = null;
        gate.lock.unlock();
    }

    private static String key(Path ws) {
        try {
            return ws.toRealPath().toString();
        } catch (Exception e) {
            return ws.toAbsolutePath().normalize().toString();
        }
    }
}
