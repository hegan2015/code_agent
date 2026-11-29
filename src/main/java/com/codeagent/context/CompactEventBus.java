package com.codeagent.context;

import com.codeagent.agent.SessionEventBus;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 事件总线装饰器：仅为 compressed 事件补 merged_previous_summary 标志，发射条件与其余事件契约不变。 */
@Component
@Primary
public class CompactEventBus extends SessionEventBus {

    private final Map<String, Boolean> mergedFlags = new ConcurrentHashMap<>();

    /** 记录本次压缩是否合并了上一轮摘要，由紧随的 compressed 事件一次性消费。 */
    public void markMerged(String sessionId, boolean merged) {
        mergedFlags.put(sessionId, merged);
    }

    @Override
    public void emit(String sessionId, String event, Map<String, Object> payload) {
        if ("compressed".equals(event) && payload != null) {
            Boolean merged = mergedFlags.remove(sessionId);
            try {
                payload.put("merged_previous_summary", merged != null && merged);
            } catch (UnsupportedOperationException ignored) {
                // 不可变 payload 时放弃补标志，不影响事件分发
            }
        }
        super.emit(sessionId, event, payload);
    }
}