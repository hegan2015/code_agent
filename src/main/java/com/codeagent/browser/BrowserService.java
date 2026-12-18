package com.codeagent.browser;

import com.codeagent.config.AppProps;
import com.codeagent.util.Json;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 极简 CDP 驱动：懒启动 headless Chrome，单页面会话，动作串行。
 * 仅依赖 JDK（HttpClient WebSocket），不引入 Playwright/Node。
 */
@Component
public class BrowserService {

    private static final Pattern DEVTOOLS = Pattern.compile("DevTools listening on ws://127\\.0\\.0\\.1:(\\d+)/");
    private static final long IDLE_CLOSE_MS = 10 * 60_000L;
    private static final int VIEWPORT_WIDTH = 1280;
    private static final int VIEWPORT_HEIGHT = 900;
    private static final long PAGE_DISCOVERY_TIMEOUT_MS = 10_000L;

    private final AppProps props;
    private final ReentrantLock actionLock = new ReentrantLock();
    private final Object launchLock = new Object();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final Map<Integer, CompletableFuture<String>> pending = new ConcurrentHashMap<>();

    private Process chrome;
    private int port;
    private WebSocket ws;
    private volatile long lastUsed;

    public BrowserService(AppProps props) {
        this.props = props;
    }

    public String availability() {
        String bin = findChrome();
        return bin == null ? "未找到 Chrome/Chromium（可用环境变量 CODEAGENT_CHROME 指定可执行文件）" : null;
    }

    public String open(String url, long timeoutMs) {
        actionLock.lock();
        try {
            ensureStarted(timeoutMs);
            call("Page.enable", null, timeoutMs);
            call("Page.navigate", Map.of("url", url), timeoutMs);
            long deadline = System.currentTimeMillis() + timeoutMs;
            String state = "";
            while (System.currentTimeMillis() < deadline) {
                state = String.valueOf(evalValue("document.readyState", timeoutMs));
                if ("complete".equals(state)) {
                    break;
                }
                sleep(120);
            }
            String title = String.valueOf(evalValue("document.title", timeoutMs));
            String href = String.valueOf(evalValue("location.href", timeoutMs));
            return "已打开：" + href + "\n标题：" + title + "\n加载状态：" + state;
        } finally {
            actionLock.unlock();
        }
    }

    public String eval(String expression, long timeoutMs) {
        actionLock.lock();
        try {
            ensureStarted(timeoutMs);
            Object v = evalValue(expression, timeoutMs);
            return v instanceof String s ? s : Json.write(v);
        } finally {
            actionLock.unlock();
        }
    }

    public String click(String selector, long timeoutMs) {
        String expr = "(() => { const el = document.querySelector(" + Json.write(selector)
                + "); if (!el) return 'not-found'; el.click(); return 'ok'; })()";
        return act(expr, timeoutMs);
    }

    public String type(String selector, String text, long timeoutMs) {
        String expr = "(() => { const el = document.querySelector(" + Json.write(selector)
                + "); if (!el) return 'not-found'; el.focus(); el.value = " + Json.write(text)
                + "; el.dispatchEvent(new Event('input', {bubbles:true}));"
                + " el.dispatchEvent(new Event('change', {bubbles:true})); return 'ok'; })()";
        return act(expr, timeoutMs);
    }

    public byte[] screenshot(boolean fullPage, long timeoutMs) {
        actionLock.lock();
        try {
            ensureStarted(timeoutMs);
            if (fullPage) {
                Map<String, Object> metrics = call("Page.getLayoutMetrics", null, timeoutMs);
                double height = 900;
                if (metrics.get("result") instanceof Map<?, ?> res
                        && res.get("cssContentSize") instanceof Map<?, ?> cs
                        && cs.get("height") instanceof Number n) {
                    height = Math.min(12_000, Math.max(300, n.doubleValue()));
                }
                call("Emulation.setDeviceMetricsOverride", Map.of(
                        "width", VIEWPORT_WIDTH, "height", Math.round(height),
                        "deviceScaleFactor", 1, "mobile", false), timeoutMs);
            }
            Map<String, Object> shot = call("Page.captureScreenshot", Map.of(
                    "format", "png", "fromSurface", true, "captureBeyondViewport", fullPage), timeoutMs);
            if (!(shot.get("result") instanceof Map<?, ?> r) || !(r.get("data") instanceof String b64)) {
                throw new IllegalStateException("截图失败：CDP 未返回 data");
            }
            return Base64.getDecoder().decode(b64);
        } finally {
            actionLock.unlock();
        }
    }

    @PreDestroy
    public void shutdown() {
        close();
    }

    public synchronized void close() {
        try {
            if (ws != null) {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").orTimeout(2, TimeUnit.SECONDS);
            }
        } catch (Exception ignored) {
        }
        ws = null;
        if (chrome != null) {
            chrome.descendants().forEach(ProcessHandle::destroyForcibly);
            chrome.destroyForcibly();
            chrome = null;
        }
        port = 0;
        pending.forEach((id, f) -> f.completeExceptionally(new IllegalStateException("浏览器已关闭")));
        pending.clear();
    }

    private String act(String expr, long timeoutMs) {
        actionLock.lock();
        try {
            ensureStarted(timeoutMs);
            Object v = evalValue(expr, timeoutMs);
            if ("not-found".equals(v)) {
                throw new IllegalArgumentException("选择器未命中任何元素：" + expr);
            }
            return String.valueOf(v);
        } finally {
            actionLock.unlock();
        }
    }

    private void ensureStarted(long timeoutMs) {
        if (chrome != null && chrome.isAlive() && ws != null
                && System.currentTimeMillis() - lastUsed < IDLE_CLOSE_MS) {
            lastUsed = System.currentTimeMillis();
            return;
        }
        synchronized (launchLock) {
            if (chrome != null && chrome.isAlive() && ws != null) {
                lastUsed = System.currentTimeMillis();
                return;
            }
            close();
            String bin = findChrome();
            if (bin == null) {
                throw new IllegalStateException(availability());
            }
            try {
                Path profile = Path.of(props.getHome(), "browser", "profile");
                Files.createDirectories(profile);
                ProcessBuilder pb = new ProcessBuilder(bin,
                        "--headless=new",
                        "--remote-debugging-port=0",
                        "--user-data-dir=" + profile,
                        "--no-first-run",
                        "--no-default-browser-check",
                        "--disable-gpu",
                        "--disable-dev-shm-usage",
                        "--hide-scrollbars",
                        "--window-size=" + VIEWPORT_WIDTH + "," + VIEWPORT_HEIGHT,
                        "about:blank");
                pb.redirectErrorStream(true);
                chrome = pb.start();
                String wsUrl = readDevToolsUrl(chrome, 20_000);
                Matcher m = DEVTOOLS.matcher(wsUrl);
                if (!m.find()) {
                    throw new IllegalStateException("无法解析 DevTools 端口：" + wsUrl);
                }
                port = Integer.parseInt(m.group(1));
                String pageWs = findPageWebSocket(port, PAGE_DISCOVERY_TIMEOUT_MS);
                if (pageWs == null) {
                    throw new IllegalStateException("Chrome 未暴露可调试页面");
                }
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
                ws = http.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .buildAsync(URI.create(pageWs), new Listener())
                        .get(15, TimeUnit.SECONDS);
                call("Page.enable", null, timeoutMs);
                call("Runtime.enable", null, timeoutMs);
                call("Emulation.setDeviceMetricsOverride", Map.of(
                        "width", VIEWPORT_WIDTH, "height", VIEWPORT_HEIGHT,
                        "deviceScaleFactor", 1, "mobile", false), timeoutMs);
                lastUsed = System.currentTimeMillis();
            } catch (Exception e) {
                close();
                throw new IllegalStateException("启动浏览器失败：" + e.getMessage(), e);
            }
        }
    }

    private String readDevToolsUrl(Process p, long timeoutMs) throws Exception {
        CompletableFuture<String> found = new CompletableFuture<>();
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.contains("DevTools listening on")) {
                        found.complete(line);
                    }
                }
            } catch (Exception ignored) {
            }
            found.completeExceptionally(new IllegalStateException("Chrome 退出且未输出 DevTools 地址"));
        }, "chrome-stderr");
        t.setDaemon(true);
        t.start();
        return found.get(timeoutMs, TimeUnit.MILLISECONDS);
    }

    @SuppressWarnings("unchecked")
    private String findPageWebSocket(int p, long timeoutMs) throws Exception {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + p + "/json/list"))
                        .timeout(Duration.ofSeconds(3)).GET().build();
                HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
                Object parsed = Json.read(res.body());
                if (parsed instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> row && "page".equals(row.get("type"))
                                && row.get("webSocketDebuggerUrl") instanceof String u) {
                            return u;
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            sleep(150);
        }
        return null;
    }

    private Object evalValue(String expression, long timeoutMs) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("expression", expression);
        params.put("returnByValue", true);
        params.put("awaitPromise", true);
        params.put("userGesture", true);
        Map<String, Object> res = call("Runtime.evaluate", params, timeoutMs);
        if (res.get("result") instanceof Map<?, ?> result) {
            if (result.get("exceptionDetails") instanceof Map<?, ?> ex) {
                throw new IllegalArgumentException("页面脚本异常：" + ex.get("text"));
            }
            if (result.get("result") instanceof Map<?, ?> inner) {
                Object desc = inner.get("description");
                Object value = inner.get("value");
                if (value != null) {
                    return value;
                }
                if (desc != null) {
                    return String.valueOf(desc);
                }
                return "";
            }
        }
        return "";
    }

    private Map<String, Object> call(String method, Map<String, Object> params, long timeoutMs) {
        WebSocket socket = ws;
        if (socket == null) {
            throw new IllegalStateException("浏览器未启动");
        }
        int id = nextId.getAndIncrement();
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("id", id);
        frame.put("method", method);
        if (params != null) {
            frame.put("params", params);
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            socket.sendText(Json.write(frame), true).get(5, TimeUnit.SECONDS);
            String raw = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            Map<String, Object> res = Json.readMap(raw);
            if (res.get("error") instanceof Map<?, ?> err) {
                throw new IllegalStateException(method + " 失败：" + err.get("message"));
            }
            return res;
        } catch (TimeoutException e) {
            throw new IllegalStateException("CDP 调用超时（" + timeoutMs + "ms）：" + method);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("CDP 调用被中断：" + method);
        } catch (Exception e) {
            throw e instanceof IllegalStateException ise ? ise
                    : new IllegalStateException(method + " 调用失败：" + e.getMessage(), e);
        } finally {
            pending.remove(id);
            lastUsed = System.currentTimeMillis();
        }
    }

    private final class Listener implements WebSocket.Listener {
        private final StringBuilder buf = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String raw = buf.toString();
                buf.setLength(0);
                try {
                    Map<String, Object> msg = Json.readMap(raw);
                    Object idv = msg.get("id");
                    if (idv instanceof Number n) {
                        CompletableFuture<String> f = pending.get(n.intValue());
                        if (f != null) {
                            f.complete(raw);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            pending.forEach((id, f) -> f.completeExceptionally(error));
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            pending.forEach((id, f) -> f.completeExceptionally(new IllegalStateException("浏览器连接关闭")));
            return null;
        }
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String findChrome() {
        String env = System.getenv("CODEAGENT_CHROME");
        if (env != null && !env.isBlank() && Files.isExecutable(Path.of(env))) {
            return env;
        }
        for (String p : List.of(
                "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
                "/Applications/Chromium.app/Contents/MacOS/Chromium",
                "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge")) {
            if (Files.isExecutable(Path.of(p))) {
                return p;
            }
        }
        String path = System.getenv("PATH");
        if (path != null) {
            List<String> names = new ArrayList<>(List.of(
                    "google-chrome", "google-chrome-stable", "chromium", "chromium-browser", "chrome"));
            for (String dir : path.split(":")) {
                for (String name : names) {
                    Path candidate = Path.of(dir, name);
                    if (Files.isExecutable(candidate)) {
                        return candidate.toString();
                    }
                }
            }
        }
        return null;
    }
}
