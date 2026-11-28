package com.codeagent.agent;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** 会话事件分发。内核只认 AgentEventListener，传输层在此挂载。 */
@Component
public class SessionEventBus {

    private final Map<String, List<AgentEventListener>> listeners = new ConcurrentHashMap<>();

    public void subscribe(String sessionId, AgentEventListener listener) {
        listeners.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>()).add(listener);
    }

    public void unsubscribe(String sessionId, AgentEventListener listener) {
        List<AgentEventListener> l = listeners.get(sessionId);
        if (l != null) {
            l.remove(listener);
        }
    }

    public AgentEventListener listener(String sessionId) {
        return (event, payload) -> emit(sessionId, event, payload);
    }

    public void emit(String sessionId, String event, Map<String, Object> payload) {
        List<AgentEventListener> l = listeners.get(sessionId);
        if (l == null) {
            return;
        }
        for (AgentEventListener al : l) {
            try {
                al.onEvent(event, payload);
            } catch (RuntimeException ignored) {
                // 单个订阅者故障不影响其他订阅者与主循环
            }
        }
    }
}