package com.codeagent.llm;

import com.codeagent.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Gemini 显式上下文缓存：通过原生 REST 创建 cachedContents（system 指令 + 工具声明），
 * 兼容端点请求经 extra_body.google.cached_content 引用，避免每轮重复计费大段前缀。
 * 缓存按签名（system+tools）复用，到期前重建；创建失败按无缓存降级，不影响主请求。
 */
final class GeminiExplicitCache {

    private static final Logger log = LoggerFactory.getLogger(GeminiExplicitCache.class);
    private static final String DEFAULT_TTL = "300s";
    private static final long MIN_REMAIN_MS = 30_000;

    private record Entry(String name, String signature, long expiresAtMs) {
    }

    private final String model;
    private final String nativeBase;
    private final String apiKey;
    private final HttpClient http;
    private volatile Entry entry;
    private volatile String lastState = "none";

    GeminiExplicitCache(String model, String baseUrl, String apiKey) {
        this.model = model.startsWith("models/") ? model.substring("models/".length()) : model;
        this.nativeBase = deriveNativeBase(baseUrl);
        this.apiKey = apiKey;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** 从 OpenAI 兼容 baseUrl 推导原生 v1beta 根：…/v1beta/openai → …/v1beta；推导不出返回 null（降级）。 */
    static String deriveNativeBase(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return null;
        }
        String u = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        if (u.endsWith("/openai")) {
            u = u.substring(0, u.length() - "/openai".length());
        }
        if (u.endsWith("/v1beta") || u.endsWith("/v1")) {
            return u;
        }
        return null;
    }

    /** 最近一次缓存状态：hit（复用已有）/created（新建）/skipped（无法推导原生根）/failed（创建失败）。 */
    String lastState() {
        return lastState;
    }

    /** 确保有匹配签名的缓存，返回缓存资源名；不可用返回 null（调用方按无缓存发请求）。 */
    synchronized String ensure(String signature, String systemPrompt, List<Map<String, Object>> toolSchemas) {
        if (nativeBase == null) {
            lastState = "skipped";
            return null;
        }
        long now = System.currentTimeMillis();
        Entry cur = entry;
        if (cur != null && cur.signature().equals(signature) && now < cur.expiresAtMs() - MIN_REMAIN_MS) {
            lastState = "hit";
            return cur.name();
        }
        String created = create(systemPrompt, toolSchemas);
        if (created == null) {
            entry = null;
            lastState = "failed";
            return null;
        }
        entry = new Entry(created, signature, now + ttlMs(DEFAULT_TTL));
        lastState = "created";
        return created;
    }

    void invalidate() {
        entry = null;
    }

    private String create(String systemPrompt, List<Map<String, Object>> toolSchemas) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", "models/" + model);
        body.put("displayName", "codeagent-" + (model.length() > 24 ? model.substring(0, 24) : model));
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            body.put("systemInstruction", Map.of("parts", List.of(Map.of("text", systemPrompt))));
        }
        List<Map<String, Object>> decls = declarations(toolSchemas);
        if (!decls.isEmpty()) {
            body.put("tools", List.of(Map.of("functionDeclarations", decls)));
        }
        body.put("ttl", DEFAULT_TTL);
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(nativeBase + "/cachedContents"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() / 100 != 2) {
                log.warn("gemini cache create fail model={} status={} body={}", model, resp.statusCode(),
                        cap(resp.body()));
                return null;
            }
            Map<String, Object> root = Json.readMap(resp.body());
            Object name = root.get("name");
            return name instanceof String s && !s.isBlank() ? s : null;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("gemini cache create error model={} msg={}", model, e.getMessage());
            return null;
        }
    }

    /** OpenAI function schema 列表 → Gemini functionDeclarations 列表（只保留协议字段）。 */
    static List<Map<String, Object>> declarations(List<Map<String, Object>> toolSchemas) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (toolSchemas == null) {
            return out;
        }
        for (Map<String, Object> schema : toolSchemas) {
            if (schema == null || !(schema.get("name") instanceof String name) || name.isBlank()) {
                continue;
            }
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("name", name);
            if (schema.get("description") instanceof String desc && !desc.isBlank()) {
                d.put("description", desc);
            }
            if (schema.get("parameters") instanceof Map<?, ?> params) {
                d.put("parameters", params);
            }
            out.add(d);
        }
        return out;
    }

    private static long ttlMs(String ttl) {
        if (ttl != null && ttl.endsWith("s")) {
            try {
                return Long.parseLong(ttl.substring(0, ttl.length() - 1)) * 1000L;
            } catch (NumberFormatException ignored) {
                // 落到默认
            }
        }
        return 300_000L;
    }

    private static String cap(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }
}
