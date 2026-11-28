package com.codeagent.agent;

import java.util.Map;

/** 内核唯一的输出通道。内核不认识 HTTP/SSE（红线 5）。 */
public interface AgentEventListener {

    void onEvent(String event, Map<String, Object> payload);
}