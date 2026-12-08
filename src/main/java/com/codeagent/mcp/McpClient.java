package com.codeagent.mcp;

import com.codeagent.util.Json;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * MCP 客户端：stdio 与 Streamable HTTP。
 * 每请求独立 POST，不假设协议级会话粘性（2026-07-28 修订）。
 */
public class McpClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(McpClient.class);
    private static final int STDERR_TAIL = 20;
    private final Deque<String> stderrTail = new ArrayDeque<>();
    private volatile boolean closing;

    private final McpServerConfig config;
    private final AtomicLong ids = new AtomicLong();
    private final Map<Long, CompletableFuture<Map<String, Object>>> pending = new ConcurrentHashMap<>();
    private Process process;
    private BufferedWriter stdin;
    private Thread reader;
    private HttpClient http;
    private volatile String protocolVersion;
    private volatile String sessionId;
    private volatile String lastError;

    public McpClient(McpServerConfig config) {
        this.config = config;
    }

    public String name() {
        return config.name();
    }

    public String protocolVersion() {
        return protocolVersion;
    }

    public String lastError() {
        return lastError;
    }

    public boolean alive() {
        return "stdio".equals(config.transport()) ? process != null && process.isAlive() : http != null;
    }

    public void connect() throws Exception {
        if ("stdio".equals(config.transport())) {
            List<String> argv = new ArrayList<>();
            argv.add(config.command());
            argv.addAll(config.args());
            ProcessBuilder pb = new ProcessBuilder(argv);
            if (config.cwd() != null) {
                pb.directory(Path.of(config.cwd()).toFile());
            }
            pb.environment().putAll(config.env());
            pb.redirectErrorStream(false);
            process = pb.start();
            stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            reader = new Thread(this::readLoop, "mcp-" + config.name());
            reader.setDaemon(true);
            reader.start();
            // stderr 必须持续读走：不读会填满管道把 server 卡死；顺带留尾部供退出时定位
            Thread err = new Thread(this::drainStderr, "mcp-" + config.name() + "-err");
            err.setDaemon(true);
            err.start();
        } else {
            http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        }
        Map<String, Object> init = request("initialize", Map.of(
                "protocolVersion", "2025-06-18",
                "capabilities", Map.of(),
                "clientInfo", Map.of("name", "code-agent", "version", "1.0.0")));
        Object pv = init.get("protocolVersion");
        protocolVersion = pv == null ? null : String.valueOf(pv);
        if (protocolVersion == null) {
            throw new IllegalStateException("initialize 未返回 protocolVersion，无法完成版本协商");
        }
        notifyServer("notifications/initialized", Map.of());
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> listTools() throws Exception {
        Map<String, Object> r = request("tools/list", Map.of());
        Object tools = r.get("tools");
        return tools instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
    }

    public Map<String, Object> callTool(String tool, Map<String, Object> args) throws Exception {
        return request("tools/call", Map.of("name", tool, "arguments", args == null ? Map.of() : args));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> request(String method, Map<String, Object> params) throws Exception {
        long id = ids.incrementAndGet();
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("id", id);
        msg.put("method", method);
        msg.put("params", params);
        if ("stdio".equals(config.transport())) {
            CompletableFuture<Map<String, Object>> f = new CompletableFuture<>();
            pending.put(id, f);
            synchronized (this) {
                stdin.write(Json.write(msg));
                stdin.write("\n");
                stdin.flush();
            }
            try {
                Map<String, Object> resp = f.get(config.timeoutMs(), TimeUnit.MILLISECONDS);
                return unwrap(resp);
            } catch (Exception e) {
                pending.remove(id);
                lastError = method + " 超时或失败：" + e.getMessage();
                throw e;
            }
        }
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(config.url()))
                .timeout(Duration.ofMillis(config.timeoutMs()))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(msg), StandardCharsets.UTF_8));
        if (sessionId != null) {
            rb.header("Mcp-Session-Id", sessionId);
        }
        HttpResponse<Stream<String>> resp = http.send(rb.build(), HttpResponse.BodyHandlers.ofLines());
        resp.headers().firstValue("Mcp-Session-Id").ifPresent(v -> sessionId = v);
        if (resp.statusCode() >= 400) {
            lastError = method + " HTTP " + resp.statusCode();
            throw new IllegalStateException(lastError);
        }
        String contentType = resp.headers().firstValue("Content-Type").orElse("");
        Map<String, Object> found = null;
        try (Stream<String> lines = resp.body()) {
            for (String line : (Iterable<String>) lines::iterator) {
                String payload = line.startsWith("data:") ? line.substring(5).trim() : line.trim();
                if (payload.isBlank() || payload.startsWith("event:") || payload.startsWith(":")) {
                    continue;
                }
                Map<String, Object> parsed;
                try {
                    parsed = Json.readMap(payload);
                } catch (RuntimeException e) {
                    continue;
                }
                if (parsed.get("id") instanceof Number n && n.longValue() == id) {
                    found = parsed;
                    break;
                }
            }
        }
        if (found == null) {
            lastError = method + " 未收到匹配 id 的响应（Content-Type=" + contentType + "）";
            throw new IllegalStateException(lastError);
        }
        return unwrap(found);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> unwrap(Map<String, Object> resp) {
        if (resp.get("error") instanceof Map<?, ?> err) {
            lastError = String.valueOf(((Map<String, Object>) err).get("message"));
            throw new IllegalStateException("MCP 错误：" + lastError);
        }
        Object result = resp.get("result");
        return result instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private void notifyServer(String method, Map<String, Object> params) throws Exception {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("method", method);
        msg.put("params", params);
        if ("stdio".equals(config.transport())) {
            synchronized (this) {
                stdin.write(Json.write(msg));
                stdin.write("\n");
                stdin.flush();
            }
            return;
        }
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(config.url()))
                .timeout(Duration.ofMillis(config.timeoutMs()))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(msg), StandardCharsets.UTF_8));
        if (sessionId != null) {
            rb.header("Mcp-Session-Id", sessionId);
        }
        http.send(rb.build(), HttpResponse.BodyHandlers.discarding());
    }

    @SuppressWarnings("unchecked")
    private void readLoop() {
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                Map<String, Object> msg;
                try {
                    msg = Json.readMap(line.trim());
                } catch (RuntimeException e) {
                    continue;
                }
                if (msg.get("id") instanceof Number n) {
                    CompletableFuture<Map<String, Object>> f = pending.remove(n.longValue());
                    if (f != null) {
                        f.complete(msg);
                    }
                }
            }
        } catch (Exception e) {
            lastError = "stdio 读取中断：" + e.getMessage();
            log.warn("mcp read interrupt name={} msg={}", config.name(), e.getMessage());
        } finally {
            if (!closing && process != null) {
                log.warn("mcp server exited name={} code={} stderr_tail={}",
                        config.name(), process.isAlive() ? "alive" : process.exitValue(), stderrTailText());
            }
            for (CompletableFuture<Map<String, Object>> f : pending.values()) {
                f.completeExceptionally(new IllegalStateException("MCP server 已退出：" + config.name()));
            }
            pending.clear();
        }
    }

    private void drainStderr() {
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                log.debug("mcp stderr name={} line={}", config.name(), line);
                synchronized (stderrTail) {
                    stderrTail.addLast(line);
                    if (stderrTail.size() > STDERR_TAIL) {
                        stderrTail.removeFirst();
                    }
                }
            }
        } catch (Exception e) {
            if (!closing) {
                log.debug("mcp stderr closed name={} msg={}", config.name(), e.getMessage());
            }
        }
    }

    private String stderrTailText() {
        synchronized (stderrTail) {
            return stderrTail.isEmpty() ? "-" : String.join(" | ", stderrTail);
        }
    }

    @Override
    public void close() {
        closing = true;
        if (process != null && process.isAlive()) {
            process.destroy();
            try {
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
        if (reader != null) {
            reader.interrupt();
        }
    }
}