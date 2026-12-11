package com.codeagent.llm;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatMessageImagesTest {

    private static final String IMG = "data:image/png;base64,aGVsbG8=";

    @Test
    void imagesSurvivePersistenceRoundTrip() {
        ChatMessage m = ChatMessage.user("看图", List.of(IMG));
        ChatMessage back = ChatMessage.fromMap(m.toMap());
        assertEquals(List.of(IMG), back.images);
        assertEquals("看图", back.content);
        assertTrue(m.chars() >= IMG.length() + 2, "全口径字符数必须计入图片 dataURL");
    }

    @Test
    void plainMessagesKeepStringContent() throws Exception {
        Map<String, Object> body = baseBody(true, ChatMessage.user("普通消息"));
        Map<?, ?> msg = firstMessage(body);
        assertInstanceOf(String.class, msg.get("content"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void visionModelGetsImageUrlParts() throws Exception {
        Map<String, Object> body = baseBody(true, ChatMessage.user("这是什么", List.of(IMG)));
        Map<String, Object> msg = firstMessage(body);
        List<Map<String, Object>> parts = (List<Map<String, Object>>) msg.get("content");
        assertEquals(2, parts.size());
        assertEquals("text", parts.get(0).get("type"));
        assertEquals("image_url", parts.get(1).get("type"));
        assertEquals(IMG, ((Map<String, Object>) parts.get(1).get("image_url")).get("url"));
    }

    @Test
    void nonVisionModelDeclaresOmissionInsteadOfSilentDrop() throws Exception {
        Map<String, Object> body = baseBody(false, ChatMessage.user("这是什么", List.of(IMG)));
        Object content = firstMessage(body).get("content");
        assertInstanceOf(String.class, content);
        assertTrue(String.valueOf(content).contains("图片未送入"), content.toString());
    }

    private static Map<String, Object> baseBody(boolean vision, ChatMessage m) throws Exception {
        OpenAiCompatChatModel model = new OpenAiCompatChatModel("test", "http://127.0.0.1:1", "k", 8000, vision);
        Method method = OpenAiCompatChatModel.class.getDeclaredMethod("baseBody", List.class, List.class);
        method.setAccessible(true);
        return (Map<String, Object>) method.invoke(model, List.of(m), List.of());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstMessage(Map<String, Object> body) {
        List<Map<String, Object>> msgs = (List<Map<String, Object>>) body.get("messages");
        return msgs.get(0);
    }
}