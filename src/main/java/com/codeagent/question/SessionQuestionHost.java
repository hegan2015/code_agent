package com.codeagent.question;

import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionEventBus;
import com.codeagent.agent.SessionState;
import com.codeagent.config.AppProps;
import java.util.ArrayList;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 提问宿主：发出 question_ask 后阻塞工具线程，客户端作答经 resolveQuestion 唤醒。
 * 超时按各题首选项（推荐项）作答，status 仍记 timeout，模型据此知道「这是默认而非用户确认」。
 */
@Component
public class SessionQuestionHost implements QuestionHost {

    private final AppProps props;
    private final SessionEventBus bus;

    public SessionQuestionHost(AppProps props, SessionEventBus bus) {
        this.props = props;
        this.bus = bus;
    }

    @Override
    public Outcome ask(AgentSession session, List<Map<String, Object>> questions) {
        if (props.isHeadless() || session.cancelled.get()) {
            return new Outcome("headless", "headless", List.of(),
                    "当前无交互宿主（Headless）或会话已关闭，无法向用户提问");
        }
        // 提问会切换会话状态：进出必须串行，避免与子 Agent/并行工具的状态还原互相覆盖
        synchronized (session.fileLock("__question__")) {
            return doAsk(session, questions);
        }
    }

    private Outcome doAsk(AgentSession session, List<Map<String, Object>> questions) {
        long timeoutMs = envLong("CA_QUESTION_TIMEOUT_MS", props.getQuestionTimeoutMs());
        AgentSession.QuestionRequest req = new AgentSession.QuestionRequest();
        req.requestId = "q_" + UUID.randomUUID().toString().substring(0, 8);
        req.requestedBy = session;
        req.questions = questions;
        req.expiresAt = req.requestedAt + timeoutMs;
        AgentSession owner = session.ownerSession();
        owner.questions.put(req.requestId, req);
        session.extra.put("last_question_id", req.requestId);
        owner.extra.put("last_question_id", req.requestId);

        /* 提问可能发生在轮次内（RUNNING）也可能由命令触发；记下原状态，结束后还原。 */
        SessionState before = session.state;

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("request_id", req.requestId);
        payload.put("session_id", owner.id);
        payload.put("requester_session_id", session.id);
        payload.put("tool", "AskUserQuestion");
        payload.put("questions", questions);
        payload.put("timeout_ms", timeoutMs);
        payload.put("expires_at", req.expiresAt);
        if (session != owner) {
            payload.put("task_id", session.id);
        }
        session.leaveRunning(SessionState.AWAITING_APPROVAL);
        bus.emit(session.id, "phase", Map.of("state", SessionState.AWAITING_APPROVAL.name()));
        bus.emit(owner.id, "question_ask", payload);

        try {
            long wait = Math.max(1, req.expiresAt - System.currentTimeMillis());
            List<Map<String, Object>> answers = req.future.get(wait, TimeUnit.MILLISECONDS);
            if (answers == null) {
                req.status = "interrupted";
                req.note = "用户中断或会话关闭，提问按未作答处理";
            } else {
                req.status = "answered";
                req.answers = answers;
            }
            req.by = "answered".equals(req.status) ? (req.by == null ? "user" : req.by) : "interrupt";
        } catch (TimeoutException e) {
            req.status = "timeout";
            req.by = "timeout";
            req.answers = firstOptions(questions);
            req.note = "等待作答超时（" + Math.max(1, timeoutMs / 1000) + "s），已按首选项继续";
        } catch (Exception e) {
            req.status = "error";
            req.by = "system";
            req.note = "提问通道异常：" + e.getMessage();
        } finally {
            emitResult(session, owner, req);
            restore(session, before);
        }
        return new Outcome(req.status, req.by,
                req.answers == null ? List.of() : req.answers, req.note);
    }

    /** 超时默认：每题取首选项（协议约定首选项=推荐项），形状与客户端作答一致。 */
    private static List<Map<String, Object>> firstOptions(List<Map<String, Object>> questions) {
        List<Map<String, Object>> answers = new ArrayList<>();
        for (Map<String, Object> q : questions) {
            List<String> selected = List.of();
            if (q.get("options") instanceof List<?> options && !options.isEmpty()
                    && options.get(0) instanceof Map<?, ?> first
                    && first.get("label") instanceof String label) {
                selected = List.of(label);
            }
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("selected", selected);
            a.put("other", "");
            a.put("auto_default", true);
            answers.add(a);
        }
        return answers;
    }

    private void emitResult(AgentSession session, AgentSession owner, AgentSession.QuestionRequest req) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("request_id", req.requestId);
        result.put("session_id", owner.id);
        result.put("requester_session_id", session.id);
        result.put("status", req.status);
        result.put("by", req.by);
        result.put("answers", req.answers == null ? List.of() : req.answers);
        if (req.note != null && !req.note.isBlank()) {
            result.put("note", req.note);
        }
        if (session != owner) {
            result.put("task_id", session.id);
        }
        bus.emit(owner.id, "question_result", result);
    }

    /** 回到提问前状态：轮次内继续 RUNNING，命令触发的回到原状态。 */
    private void restore(AgentSession session, SessionState before) {
        if (before == SessionState.RUNNING) {
            session.enterRunning();
        } else {
            session.leaveRunning(before);
        }
        bus.emit(session.id, "phase", Map.of("state", session.state.name()));
    }

    private static long envLong(String key, long fallback) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
