package com.codeagent.llm;

import com.codeagent.util.Json;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiCompatChatModelCacheTest {

    private static List<Map<String, Object>> sampleTools() {
        return List.of(Map.of("name", "ReadFile", "description", "read file",
                "parameters", Map.of("type", "object")));
    }

    private static int countBreakpoints(Object body) {
        String s = Json.write(body);
        int count = 0;
        for (int i = s.indexOf("cache_control"); i >= 0; i = s.indexOf("cache_control", i + 1)) {
            count++;
        }
        return count;
    }

    @Test
    void anthropicInjectsAtMostFourBreakpoints() {
        OpenAiCompatChatModel model = new OpenAiCompatChatModel("claude", "http://localhost:1", "k",
                200_000, false, "anthropic");
        List<ChatMessage> msgs = List.of(
                ChatMessage.system("sys prompt"),
                ChatMessage.user("u1"),
                ChatMessage.assistant("a1"),
                ChatMessage.user("u2"),
                ChatMessage.assistant("a2"),
                ChatMessage.user("u3"));
        Map<String, Object> body = model.baseBody(msgs, sampleTools());
        assertEquals(4, countBreakpoints(body), "system + 末工具 + 最近 2 条消息，且不超过 Anthropic 上限 4");
        assertEquals(4, model.lastRequestDiagnostics().get("cache_breakpoints"));
        String wire = Json.write(body);
        assertTrue(wire.contains("\"cache_control\":{\"type\":\"ephemeral\"}"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tools = (List<Map<String, Object>>) body.get("tools");
        assertTrue(tools.get(tools.size() - 1).containsKey("cache_control"), "末工具应带断点");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> out = (List<Map<String, Object>>) body.get("messages");
        assertTrue(out.get(0).get("content") instanceof List<?>, "system 应转块数组");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> lastContent = (List<Map<String, Object>>) out.get(out.size() - 1).get("content");
        assertTrue(lastContent.get(lastContent.size() - 1).containsKey("cache_control"), "最近消息应带断点");
        assertFalse(Json.write(out.get(1).get("content")).contains("cache_control"), "较早消息不应超上限再标断点");
    }

    @Test
    void anthropicWithoutToolsStillCapsAtFour() {
        OpenAiCompatChatModel model = new OpenAiCompatChatModel("claude", "http://localhost:1", "k",
                200_000, false, "anthropic");
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(ChatMessage.system("sys"));
        for (int i = 0; i < 6; i++) {
            msgs.add(ChatMessage.user("u" + i));
        }
        Map<String, Object> body = model.baseBody(msgs, null);
        assertEquals(4, countBreakpoints(body));
    }

    @Test
    void geminiCreatesReusesAndReferencesExplicitCache() throws Exception {
        AtomicInteger creates = new AtomicInteger();
        List<String> createBodies = new CopyOnWriteArrayList<>();
        List<String> keys = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta/cachedContents", ex -> {
            creates.incrementAndGet();
            createBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            keys.add(ex.getRequestHeaders().getFirst("x-goog-api-key"));
            byte[] resp = ("{\"name\":\"cachedContents/c" + creates.get() + "\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OpenAiCompatChatModel model = new OpenAiCompatChatModel("gemini-2.5-flash",
                    "http://127.0.0.1:" + port + "/v1beta/openai", "secret-key",
                    1_000_000, false, "gemini");
            assertTrue(GeminiExplicitCache.deriveNativeBase("http://127.0.0.1:" + port + "/v1beta/openai")
                    .endsWith("/v1beta"));

            Map<String, Object> first = model.baseBody(
                    List.of(ChatMessage.system("SYS-PROMPT"), ChatMessage.user("hi")), sampleTools());
            assertEquals(1, creates.get());
            assertEquals("secret-key", keys.get(0));
            Map<String, Object> createReq = Json.readMap(createBodies.get(0));
            assertEquals("models/gemini-2.5-flash", createReq.get("model"));
            assertTrue(createBodies.get(0).contains("SYS-PROMPT"));
            assertTrue(createBodies.get(0).contains("ReadFile"));
            assertEquals("created", model.lastRequestDiagnostics().get("gemini_cache"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> msgs = (List<Map<String, Object>>) first.get("messages");
            assertTrue(msgs.stream().noneMatch(m -> "system".equals(m.get("role"))), "引用缓存后请求不再重复带 system");
            assertNull(first.get("tools"), "引用缓存后请求不再重复带 tools");
            String wire = Json.write(first);
            assertTrue(wire.contains("cachedContents/c1"), "应引用显式缓存资源名：" + wire);
            assertTrue(wire.contains("cached_content"));
            assertTrue(wire.contains("\"extra_body\":{\"google\""));

            model.baseBody(List.of(ChatMessage.system("SYS-PROMPT"), ChatMessage.user("again")), sampleTools());
            assertEquals(1, creates.get(), "同签名请求应复用已有缓存");
            assertEquals("hit", model.lastRequestDiagnostics().get("gemini_cache"));

            model.baseBody(List.of(ChatMessage.system("SYS-PROMPT-CHANGED"), ChatMessage.user("x")), sampleTools());
            assertEquals(2, creates.get(), "system 变化应重建缓存");
            assertEquals("created", model.lastRequestDiagnostics().get("gemini_cache"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void geminiFallsBackWhenCacheCreateFails() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta/cachedContents", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] resp = "{\"error\":{\"message\":\"content too small\"}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(400, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OpenAiCompatChatModel model = new OpenAiCompatChatModel("gemini-2.5-flash",
                    "http://127.0.0.1:" + port + "/v1beta/openai", "k", 1_000_000, false, "gemini");
            Map<String, Object> body = model.baseBody(
                    List.of(ChatMessage.system("SYS"), ChatMessage.user("hi")), sampleTools());
            assertEquals("failed", model.lastRequestDiagnostics().get("gemini_cache"));
            assertTrue(Json.write(body).contains("SYS"), "缓存创建失败应保留完整 system 请求");
            assertTrue(Json.write(body).contains("\"tools\""), "缓存创建失败应保留 tools");
            assertFalse(Json.write(body).contains("cached_content"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void geminiSkippedWhenNativeBaseUnderivable() {
        OpenAiCompatChatModel model = new OpenAiCompatChatModel("gemini-2.5-flash",
                "http://localhost:1/custom/chat", "k", 1_000_000, false, "gemini");
        Map<String, Object> body = model.baseBody(
                List.of(ChatMessage.system("SYS"), ChatMessage.user("hi")), sampleTools());
        assertEquals("skipped", model.lastRequestDiagnostics().get("gemini_cache"));
        assertTrue(Json.write(body).contains("SYS"));
        assertNull(GeminiExplicitCache.deriveNativeBase("http://localhost:1/custom/chat"));
    }
}
