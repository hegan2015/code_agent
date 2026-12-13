package com.codeagent.llm;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** reasoning_effort 线上参数：auto/off 一律不发送（跟随服务端默认），显式档位才发送。 */
class ReasoningEffortWireTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ChatModel model) throws Exception {
        Method m = OpenAiCompatChatModel.class.getDeclaredMethod("baseBody", List.class, List.class);
        m.setAccessible(true);
        return (Map<String, Object>) m.invoke(model, List.of(ChatMessage.user("hi")), null);
    }

    private static OpenAiCompatChatModel model(String effort) {
        return new OpenAiCompatChatModel("m", "http://localhost:9", "k", 8000, false, "auto", effort);
    }

    @Test
    void autoAndOffNeverSendReasoningEffort() throws Exception {
        OpenAiCompatChatModel base = model("high");
        assertEquals("high", body(base).get("reasoning_effort"), "模型默认档照常发送");

        assertFalse(body(base.withReasoningEffort("auto")).containsKey("reasoning_effort"),
                "auto=跟随模型/全局默认，不得产生请求参数");
        assertFalse(body(base.withReasoningEffort("off")).containsKey("reasoning_effort"),
                "off=显式关闭，不得产生请求参数");
        assertFalse(body(model("auto")).containsKey("reasoning_effort"));
    }

    @Test
    void lowSendsReasoningEffort() throws Exception {
        Map<String, Object> b = body(model("high").withReasoningEffort("low"));
        assertTrue(b.containsKey("reasoning_effort"));
        assertEquals("low", b.get("reasoning_effort"));
    }
}