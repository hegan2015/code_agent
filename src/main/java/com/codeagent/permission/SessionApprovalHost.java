package com.codeagent.permission;

import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionEventBus;
import com.codeagent.agent.SessionState;
import com.codeagent.config.AppProps;
import com.codeagent.hook.HookBus;
import com.codeagent.hook.HookEvent;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 审批宿主。超时转 deny，Headless 转 deny（红线 3）。
 * 与 Hook 超时转通过方向相反，是刻意设计。
 */
@Component
public class SessionApprovalHost implements ApprovalHost {

    private final AppProps props;
    private final SessionEventBus bus;
    private final HookBus hooks;

    public SessionApprovalHost(AppProps props, SessionEventBus bus, HookBus hooks) {
        this.props = props;
        this.bus = bus;
        this.hooks = hooks;
    }

    @Override
    public Outcome request(AgentSession session, String tool, Map<String, Object> args, String reason, String detail) {
        if (props.isHeadless()) {
            return new Outcome("deny", "headless", "once", "无审批宿主（Headless），按拒绝处理");
        }
        // 并行只读工具可能同时触发 ask；活跃时钟的进出必须串行，否则时长统计失真
        synchronized (session.fileLock("__approval__")) {
            return ask(session, tool, args, reason, detail);
        }
    }

    private Outcome ask(AgentSession session, String tool, Map<String, Object> args, String reason, String detail) {
        long timeoutMs = session.approvalTimeoutMs != null ? session.approvalTimeoutMs : props.getApprovalTimeoutMs();
        AgentSession.ApprovalRequest req = new AgentSession.ApprovalRequest();
        req.requestId = "ap_" + UUID.randomUUID().toString().substring(0, 8);
        req.tool = tool;
        req.requestedBy = session;
        req.args = args;
        req.reason = reason;
        req.detail = detail;
        req.expiresAt = req.requestedAt + timeoutMs;
        AgentSession owner = session.ownerSession();
        owner.approvals.put(req.requestId, req);
        session.extra.put("last_approval_id", req.requestId);
        owner.extra.put("last_approval_id", req.requestId);

        /* 命令触发的审批（如 /mode 升权）不在 AgentLoop 轮次内，批准后不能一律置 RUNNING，
         * 否则会话永远显示运行中。记下原状态，结束后还原。 */
        SessionState before = session.state;

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("request_id", req.requestId);
        payload.put("session_id", owner.id);
        payload.put("requester_session_id", session.id);
        payload.put("tool", tool);
        payload.put("args", args);
        payload.put("reason", reason);
        payload.put("detail", detail);
        Path allowDir = "Bash".equals(tool) ? null : PermissionChain.directoryFor(args, session.root());
        if (allowDir != null && PermissionChain.inside(session, allowDir)) {
            Path root = session.root().toAbsolutePath().normalize();
            String rel = root.relativize(allowDir).toString();
            payload.put("allow_directory", rel.isBlank() ? "." : rel);
        }
        payload.put("timeout_ms", timeoutMs);
        payload.put("expires_at", req.expiresAt);
        if (session != owner) {
            payload.put("task_id", session.id);
        }
        session.leaveRunning(SessionState.AWAITING_APPROVAL);
        bus.emit(session.id, "phase", Map.of("state", SessionState.AWAITING_APPROVAL.name()));
        bus.emit(owner.id, "permission_ask", payload);
        hooks.fire(HookEvent.PERMISSION_REQUEST, session, payload);

        try {
            long wait = Math.max(1, req.expiresAt - System.currentTimeMillis());
            boolean allowed = req.future.get(wait, TimeUnit.MILLISECONDS);
            restore(session, before);
            return new Outcome(allowed ? "allow" : "deny",
                    req.by == null ? "user" : req.by,
                    req.scope == null ? "once" : req.scope,
                    req.userReason);
        } catch (TimeoutException e) {
            req.status = "timeout";
            req.decision = "deny";
            req.by = "timeout";
            restore(session, before);
            return new Outcome("deny", "timeout", "once", "审批超时（" + timeoutMs + "ms）转拒绝");
        } catch (Exception e) {
            req.status = "error";
            restore(session, before);
            return new Outcome("deny", "headless", "once", "审批通道异常，按拒绝处理：" + e.getMessage());
        }
    }

    /** 回到审批前状态：轮次内审批继续 RUNNING；命令审批回到 IDLE（或原状态）。 */
    private void restore(AgentSession session, SessionState before) {
        if (before == SessionState.RUNNING) {
            session.enterRunning();
        } else {
            session.leaveRunning(before);
        }
        bus.emit(session.id, "phase", Map.of("state", session.state.name()));
    }
}