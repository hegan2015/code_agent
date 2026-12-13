package com.codeagent.llm;

import com.codeagent.error.ErrorCode;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * OpenAI 兼容协议客户端。只做协议，不做工具自动执行——循环仍由 AgentLoop 自持。
 * 默认不启用；配置了 base_url 与仓库外密钥才可用。
 */
public class OpenAiCompatChatModel implements ChatModel {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatChatModel.class);

    private final String name;
    private final String baseUrl;
    private final String apiKey;
    private final int window;
    private final boolean vision;
    private final String cacheStyle;
    /** 思考强度（auto/off/low/medium/high）；空或 auto 时不发该参数，完全交给服务端默认。 */
    private final String reasoningEffort;
    /** 429/5xx/408/网络抖动的有界重试次数；CA_LLM_RETRIES=0 关闭。 */
    private static final int MAX_RETRIES = envInt("CA_LLM_RETRIES", 2);
    private volatile Map<String, Object> lastDiagnostics;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15)).build();

    public OpenAiCompatChatModel(String name, String baseUrl, String apiKey, int window, boolean vision) {
        this(name, baseUrl, apiKey, window, vision, "auto");
    }

    public OpenAiCompatChatModel(String name, String baseUrl, String apiKey, int window, boolean vision,
                                 String cacheStyle) {
        this(name, baseUrl, apiKey, window, vision, cacheStyle, null);
    }

    public OpenAiCompatChatModel(String name, String baseUrl, String apiKey, int window, boolean vision,
                                 String cacheStyle, String reasoningEffort) {
        this.name = name;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.window = window;
        this.vision = vision;
        this.cacheStyle = cacheStyle == null || cacheStyle.isBlank() ? "auto" : cacheStyle;
        this.reasoningEffort = reasoningEffort == null ? "" : reasoningEffort.trim();
        this.lastDiagnostics = Map.of("cache_style", this.cacheStyle, "cache_breakpoints", 0);
    }

    @Override
    public ChatModel withReasoningEffort(String effort) {
        String e = effort == null ? "" : effort.trim();
        if (e.equalsIgnoreCase(reasoningEffort)) {
            return this;
        }
        return new OpenAiCompatChatModel(name, baseUrl, apiKey, window, vision, cacheStyle, e);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public boolean supportsVision() {
        return vision;
    }

    @Override
    public int contextWindow() {
        return window;
    }

    /** 最近一次请求的缓存诊断快照（cache_style 与注入断点数）。volatile 不可变 Map，线程安全。 */
    @Override
    public Map<String, Object> lastRequestDiagnostics() {
        return lastDiagnostics;
    }

    @Override
    public ChatResponse call(List<ChatMessage> messages, List<Map<String, Object>> toolSchemas, DeltaSink sink)
            throws ModelException {
        long start = System.nanoTime();
        Map<String, Object> body = baseBody(messages, toolSchemas);
        body.put("stream", true);
        body.put("stream_options", Map.of("include_usage", true));
        HttpResponse<Stream<String>> resp = null;
        for (int attempt = 1; ; attempt++) {
            try {
                resp = http.send(request(body), HttpResponse.BodyHandlers.ofLines());
            } catch (Exception e) {
                if (attempt <= MAX_RETRIES) {
                    long wait = backoffMs(attempt);
                    log.warn("llm transport retry model={} attempt={} wait_ms={} msg={}",
                            name, attempt, wait, e.getMessage());
                    sleepQuietly(wait);
                    continue;
                }
                log.warn("llm transport fail model={} attempts={} duration_ms={} msg={}",
                        name, attempt, (System.nanoTime() - start) / 1_000_000L, e.getMessage());
                throw new ModelException(ErrorCode.E_MODEL_TIMEOUT, "模型请求失败：" + e.getMessage());
            }
            if (retryable(resp.statusCode()) && attempt <= MAX_RETRIES) {
                long wait = Math.max(backoffMs(attempt), retryAfterMs(resp));
                log.warn("llm http retry model={} status={} attempt={} wait_ms={}",
                        name, resp.statusCode(), attempt, wait);
                resp.body().close();
                sleepQuietly(wait);
                continue;
            }
            break;
        }
        if (resp.statusCode() == 401 || resp.statusCode() == 403) {
            throw new ModelException(ErrorCode.E_MODEL_AUTH,
                    "模型鉴权失败（HTTP " + resp.statusCode() + "）。请检查仓库外密钥文件，日志不回显密钥。");
        }
        if (resp.statusCode() == 429) {
            throw new ModelException(ErrorCode.E_MODEL_RATE_LIMIT, "模型限流（HTTP 429），请退避后重试");
        }
        if (resp.statusCode() >= 400) {
            String err = resp.body().reduce("", (a, b) -> a + b);
            log.warn("llm http fail model={} status={} duration_ms={} body={}",
                    name, resp.statusCode(), (System.nanoTime() - start) / 1_000_000L, cap(err));
            /* 4xx 除 408 外均为确定性拒绝（欠费、模型名错、参数不合法），重试只会刷同一张错误卡。 */
            if (resp.statusCode() == 408) {
                throw new ModelException(ErrorCode.E_MODEL_TIMEOUT,
                        "模型请求超时（HTTP 408）：" + cap(err));
            }
            if (resp.statusCode() < 500) {
                String hint = err.contains("Arrearage") || err.contains("overdue-payment")
                        ? "账户欠费或处于欠费冻结状态，请先结清后重试" : "请检查模型名、参数与账户状态";
                throw new ModelException(ErrorCode.E_MODEL_REJECTED,
                        "模型拒绝请求（HTTP " + resp.statusCode() + "）——" + hint + "：" + cap(err));
            }
            throw new ModelException(ErrorCode.E_MODEL_TIMEOUT,
                    "模型服务异常（HTTP " + resp.statusCode() + "）：" + cap(err));
        }
        ChatResponse out = new ChatResponse();
        Map<Integer, ToolCall> partial = new TreeMap<>();
        Map<Integer, StringBuilder> argBuf = new LinkedHashMap<>();
        try (Stream<String> lines = resp.body()) {
            for (String line : (Iterable<String>) lines::iterator) {
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if ("[DONE]".equals(data)) {
                    break;
                }
                Map<String, Object> chunk;
                try {
                    chunk = Json.readMap(data);
                } catch (RuntimeException e) {
                    continue;
                }
                readUsage(chunk, out.usage);
                Object choices = chunk.get("choices");
                if (!(choices instanceof List<?> cs) || cs.isEmpty()) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> choice = (Map<String, Object>) cs.get(0);
                Object delta = choice.get("delta");
                if (!(delta instanceof Map<?, ?> dm)) {
                    continue;
                }
                if (dm.get("content") instanceof String text && !text.isEmpty()) {
                    out.text += text;
                    if (sink != null) {
                        sink.onToken(text);
                    }
                }
                if (dm.get("reasoning_content") instanceof String think && !think.isEmpty()) {
                    out.thinking += think;
                    if (sink != null) {
                        sink.onThinking(think);
                    }
                }
                if (dm.get("tool_calls") instanceof List<?> tcs) {
                    for (Object o : tcs) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> tc = (Map<String, Object>) o;
                        int idx = tc.get("index") instanceof Number n ? n.intValue() : 0;
                        ToolCall cur = partial.computeIfAbsent(idx, k -> new ToolCall());
                        if (tc.get("id") instanceof String id) {
                            cur.id = id;
                        }
                        if (tc.get("function") instanceof Map<?, ?> fm) {
                            if (fm.get("name") instanceof String fn) {
                                cur.name = (cur.name == null ? "" : cur.name) + fn;
                            }
                            if (fm.get("arguments") instanceof String fa) {
                                argBuf.computeIfAbsent(idx, k -> new StringBuilder()).append(fa);
                            }
                        }
                    }
                }
            }
        }
        for (Map.Entry<Integer, ToolCall> e : partial.entrySet()) {
            ToolCall tc = e.getValue();
            String raw = argBuf.getOrDefault(e.getKey(), new StringBuilder()).toString();
            if (tc.name != null && !tc.name.isBlank()) {
                tc.arguments = parseArgs(raw);
                if (tc.id == null) {
                    tc.id = "tu_" + e.getKey();
                }
                out.toolCalls.add(tc);
            }
        }
        out.usage.measured = out.usage.promptTokens > 0 || out.usage.completionTokens > 0;
        if (!out.usage.measured) {
            log.warn("llm no usage model={} duration_ms={}", name, (System.nanoTime() - start) / 1_000_000L);
            throw new ModelException(ErrorCode.E_MODEL_TIMEOUT,
                    "模型未返回 usage，无法计费与校准；请确认服务端支持 stream_options.include_usage");
        }
        log.debug("llm ok model={} prompt_tokens={} completion_tokens={} cache_hit={} cache_miss={}"
                        + " tool_calls={} text_len={} duration_ms={}",
                name, out.usage.promptTokens, out.usage.completionTokens,
                out.usage.cacheHitTokens, out.usage.cacheMissTokens,
                out.toolCalls.size(), out.text.length(), (System.nanoTime() - start) / 1_000_000L);
        return out;
    }

    @Override
    public ChatResponse complete(String systemPrompt, String bodyText, int maxTokens) throws ModelException {
        List<ChatMessage> msgs = List.of(ChatMessage.system(systemPrompt), ChatMessage.user(bodyText));
        Map<String, Object> body = baseBody(msgs, null);
        body.put("max_tokens", maxTokens);
        HttpResponse<String> resp = null;
        for (int attempt = 1; ; attempt++) {
            try {
                resp = http.send(request(body), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (Exception e) {
                if (attempt <= MAX_RETRIES) {
                    sleepQuietly(backoffMs(attempt));
                    continue;
                }
                log.warn("llm summarize fail model={} attempts={} msg={}", name, attempt, e.getMessage());
                throw new ModelException(ErrorCode.E_MODEL_TIMEOUT, "摘要请求失败：" + e.getMessage());
            }
            if (retryable(resp.statusCode()) && attempt <= MAX_RETRIES) {
                long wait = Math.max(backoffMs(attempt), retryAfterMs(resp));
                log.warn("llm summarize retry model={} status={} attempt={} wait_ms={}",
                        name, resp.statusCode(), attempt, wait);
                sleepQuietly(wait);
                continue;
            }
            break;
        }
        if (resp.statusCode() >= 400) {
            log.warn("llm summarize http fail model={} status={} body={}", name, resp.statusCode(), cap(resp.body()));
            throw new ModelException(ErrorCode.E_MODEL_TIMEOUT,
                    "摘要请求 HTTP " + resp.statusCode() + "：" + cap(resp.body()));
        }
        Map<String, Object> root = Json.readMap(resp.body());
        ChatResponse out = new ChatResponse();
        readUsage(root, out.usage);
        out.usage.measured = true;
        if (root.get("choices") instanceof List<?> cs && !cs.isEmpty()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> c = (Map<String, Object>) cs.get(0);
            if (c.get("message") instanceof Map<?, ?> mm && mm.get("content") instanceof String s) {
                out.text = s;
            }
        }
        return out;
    }

    private HttpRequest request(Map<String, Object> body) {
        return HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                .timeout(Duration.ofSeconds(180))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8))
                .build();
    }

    private Map<String, Object> baseBody(List<ChatMessage> messages, List<Map<String, Object>> toolSchemas) {
        List<Map<String, Object>> msgs = new ArrayList<>();
        for (ChatMessage m : repairToolPairing(messages)) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("role", m.role);
            o.put("content", wireContent(m));
            if ("tool".equals(m.role)) {
                o.put("tool_call_id", m.toolUseId);
            }
            if (m.hasToolCalls()) {
                List<Map<String, Object>> calls = new ArrayList<>();
                for (ToolCall tc : m.toolCalls) {
                    calls.add(Map.of("id", tc.id, "type", "function",
                            "function", Map.of("name", tc.name, "arguments", Json.write(tc.arguments))));
                }
                o.put("tool_calls", calls);
            }
            msgs.add(o);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", name);
        body.put("messages", msgs);
        // auto/off 一律不发送 reasoning_effort：auto 跟随模型/全局默认档，off 显式关闭，都不该覆盖服务端默认
        if (!reasoningEffort.isBlank() && !"auto".equalsIgnoreCase(reasoningEffort)
                && !"off".equalsIgnoreCase(reasoningEffort)) {
            body.put("reasoning_effort", reasoningEffort.toLowerCase());
        }
        if (toolSchemas != null && !toolSchemas.isEmpty()) {
            List<Map<String, Object>> tools = new ArrayList<>();
            for (Map<String, Object> s : toolSchemas) {
                tools.add(Map.of("type", "function", "function", s));
            }
            body.put("tools", tools);
        }
        int breakpoints = 0;
        if ("anthropic".equals(cacheStyle)) {
            breakpoints = injectAnthropicBreakpoints(msgs, body);
        }
        lastDiagnostics = Map.of("cache_style", cacheStyle, "cache_breakpoints", breakpoints);
        return body;
    }

    /**
     * 发请求前修复配对：中断/异常可能在历史里留下没有 tool 应答的 assistant(tool_calls)，
     * 原样发出会被服务端 400 拒绝（"must be followed by tool messages"），且该错误会毒化
     * 整轮会话。这里为该请求补齐占位应答、丢掉孤立 tool 消息；只修报文，不动历史。
     */
    static List<ChatMessage> repairToolPairing(List<ChatMessage> messages) {
        List<ChatMessage> out = new ArrayList<>(messages.size() + 4);
        LinkedHashSet<String> pending = new LinkedHashSet<>();
        for (ChatMessage m : messages) {
            if ("tool".equals(m.role)) {
                if (m.toolUseId != null && pending.remove(m.toolUseId)) {
                    out.add(m);
                }
                continue;
            }
            flushMissingToolResults(out, pending);
            out.add(m);
            if (m.hasToolCalls()) {
                for (ToolCall tc : m.toolCalls) {
                    if (tc.id != null) {
                        pending.add(tc.id);
                    }
                }
            }
        }
        flushMissingToolResults(out, pending);
        return out;
    }

    private static void flushMissingToolResults(List<ChatMessage> out, LinkedHashSet<String> pending) {
        for (String id : pending) {
            out.add(ChatMessage.tool(id,
                    "工具调用未返回结果（执行被中断或异常），成败未知；需要时先核实当前状态。"));
        }
        pending.clear();
    }

    /** 多模态 wire：user 消息带图时转 content parts（text + image_url）；无视觉能力的模型显式声明省略，不静默丢。 */
    private Object wireContent(ChatMessage m) {
        String text = m.content == null ? "" : m.content;
        if (m.images.isEmpty() || !"user".equals(m.role)) {
            return text;
        }
        if (!vision) {
            return text + "\n[宿主] 本条消息附 " + m.images.size()
                    + " 张图片，但当前模型无视觉能力，图片未送入；请改用文字描述或 /model 切视觉模型。";
        }
        List<Map<String, Object>> parts = new ArrayList<>();
        if (!text.isEmpty()) {
            parts.add(Map.of("type", "text", "text", text));
        }
        for (String img : m.images) {
            parts.add(Map.of("type", "image_url", "image_url", Map.of("url", img)));
        }
        return parts;
    }

    /** anthropic 风格缓存断点：system 消息改块数组、末工具加 cache_control（经兼容网关透传）；auto 路径不进此方法。 */
    @SuppressWarnings("unchecked")
    private int injectAnthropicBreakpoints(List<Map<String, Object>> msgs, Map<String, Object> body) {
        int breakpoints = 0;
        Map<String, Object> ephemeral = Map.of("type", "ephemeral");
        for (Map<String, Object> o : msgs) {
            if ("system".equals(o.get("role"))) {
                Object text = o.get("content");
                Map<String, Object> block = new LinkedHashMap<>();
                block.put("type", "text");
                block.put("text", text == null ? "" : text);
                block.put("cache_control", ephemeral);
                o.put("content", List.of(block));
                breakpoints++;
            }
        }
        if (body.get("tools") instanceof List<?> ts && !ts.isEmpty()) {
            List<Map<String, Object>> tools = (List<Map<String, Object>>) ts;
            Map<String, Object> last = new LinkedHashMap<>(tools.get(tools.size() - 1));
            last.put("cache_control", ephemeral);
            tools.set(tools.size() - 1, last);
            breakpoints++;
        }
        return breakpoints;
    }

    @SuppressWarnings("unchecked")
    private void readUsage(Map<String, Object> chunk, Usage usage) {
        if (!(chunk.get("usage") instanceof Map<?, ?> um)) {
            return;
        }
        Map<String, Object> u = (Map<String, Object>) um;
        usage.promptTokens = intOf(u.get("prompt_tokens"));
        usage.completionTokens = intOf(u.get("completion_tokens"));
        if (u.get("prompt_tokens_details") instanceof Map<?, ?> dm) {
            usage.cacheHitTokens = intOf(((Map<String, Object>) dm).get("cached_tokens"));
        }
        usage.cacheMissTokens = Math.max(0, usage.promptTokens - usage.cacheHitTokens);
    }

    private int intOf(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseArgs(String raw) {
        if (raw == null || raw.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return Json.readMap(raw);
        } catch (RuntimeException e) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("__unparsed_arguments__", raw);
            return m;
        }
    }

    private String cap(String s) {
        return s == null ? "" : s.length() <= 800 ? s : s.substring(0, 800) + "…";
    }

    /** 429/408/5xx 与网络抖动可重试；鉴权与确定性 4xx 不重试。 */
    private static boolean retryable(int status) {
        return status == 408 || status == 429 || status >= 500;
    }

    /** 指数退避 + 抖动，单次上限 8 秒。 */
    private static long backoffMs(int attempt) {
        long base = Math.min(8000L, 500L << Math.max(0, attempt - 1));
        return base + java.util.concurrent.ThreadLocalRandom.current().nextLong(250);
    }

    /** 服务端 Retry-After（秒）优先于本地退避；解析失败返回 0。 */
    private static long retryAfterMs(HttpResponse<?> resp) {
        try {
            var h = resp.headers().firstValue("Retry-After");
            if (h.isEmpty()) {
                return 0;
            }
            long sec = Long.parseLong(h.get().trim());
            return Math.min(30_000L, Math.max(0L, sec * 1000L));
        } catch (Exception e) {
            return 0;
        }
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int envInt(String key, int def) {
        try {
            String v = System.getenv(key);
            return v == null || v.isBlank() ? def : Math.max(0, Math.min(5, Integer.parseInt(v.trim())));
        } catch (Exception e) {
            return def;
        }
    }
}