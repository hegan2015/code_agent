package com.codeagent.llm;

import java.util.List;
import java.util.Map;

/**
 * 模型接入层。刻意只做协议，不含工具自动执行——循环由 AgentLoop 自持（架构 §7）。
 */
public interface ChatModel {

    String name();

    boolean supportsVision();

    int contextWindow();

    /** 最近一次请求的缓存诊断快照（cache_style 与断点数）；不支持的实现返回空 Map。 */
    default Map<String, Object> lastRequestDiagnostics() {
        return Map.of();
    }

    /** 流式对话。sink 收增量；返回聚合结果与实测 usage。 */
    ChatResponse call(List<ChatMessage> messages, List<Map<String, Object>> toolSchemas, DeltaSink sink)
            throws ModelException;

    /** 思考强度覆盖（auto/off/low/medium/high）；不支持的实现原样返回自身。 */
    default ChatModel withReasoningEffort(String effort) {
        return this;
    }

    /** 非流式补全，供压缩摘要使用。这次调用同样计费（§4.5）。 */
    ChatResponse complete(String systemPrompt, String body, int maxTokens) throws ModelException;

    interface DeltaSink {
        void onToken(String delta);

        void onThinking(String delta);
    }
}