package com.codeagent.lsp;

import com.codeagent.util.Json;
import java.util.LinkedHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 最小 LSP over stdio 客户端：Content-Length 分帧、请求/响应配对、服务端通知收集。
 * 只实现 CodeIntel 需要的四类能力，不做语法树缓存。
 */
public class LspClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LspClient.class);

    private final String name;
    private final Path root;
    private final Process proc;
    private final OutputStream out;
    private final InputStream in;
    private final AtomicLong ids = new AtomicLong();
    private final Map<Long, CompletableFuture<Map<String, Object>>> pending = new ConcurrentHashMap<>();
    private final Map<String, List<Map<String, Object>>> diagnosticsByUri = new ConcurrentHashMap<>();
    /** 已打开文档的版本与上次同步全文：didChange 全量增量同步的依据。 */
    private final Map<String, Doc> docs = new ConcurrentHashMap<>();
    private final Thread reader;
    private volatile boolean closed;
    private volatile String lastError;

    private record Doc(int version, String text) {
    }

    public LspClient(String name, List<String> command, Path root) throws IOException {
        this.name = name;
        this.root = root.toAbsolutePath().normalize();
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(root.toFile());
        pb.redirectErrorStream(false);
        this.proc = pb.start();
        this.out = proc.getOutputStream();
        this.in = new BufferedInputStream(proc.getInputStream());
        this.reader = new Thread(this::readLoop, "lsp-" + name);
        this.reader.setDaemon(true);
        this.reader.start();
    }

    public String name() {
        return name;
    }

    public boolean alive() {
        return !closed && proc.isAlive() && lastError == null;
    }

    /** initialize + initialized。超时或服务端拒绝都会抛异常，由管理器负责回收进程。 */
    public synchronized void start(long timeoutMs) throws Exception {
        Map<String, Object> params = Map.of(
                "processId", ProcessHandle.current().pid(),
                "rootUri", root.toUri().toString(),
                "capabilities", Map.of(
                        "textDocument", Map.of(
                                "definition", Map.of(),
                                "references", Map.of(),
                                "rename", Map.of(),
                                "publishDiagnostics", Map.of(),
                                "synchronization", Map.of("didOpen", true, "didChange", true))));
        Map<String, Object> resp = request("initialize", params, timeoutMs);
        if (resp.get("error") != null) {
            throw new IOException("initialize 被拒绝：" + Json.write(resp.get("error")));
        }
        notify("initialized", Map.of());
    }

    public Map<String, Object> request(String method, Map<String, Object> params, long timeoutMs) throws Exception {
        long id = ids.incrementAndGet();
        CompletableFuture<Map<String, Object>> f = new CompletableFuture<>();
        pending.put(id, f);
        try {
            write(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params));
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            write(Map.of("jsonrpc", "2.0", "method", "$/cancelRequest", "params", Map.of("id", id)));
            throw new TimeoutException("LSP " + name + " 响应超时：" + method + "（" + timeoutMs + "ms）");
        } catch (ExecutionException e) {
            throw new IOException("LSP " + name + " 读取失败：" + e.getCause(), e.getCause());
        } finally {
            pending.remove(id);
        }
    }

    public synchronized void notify(String method, Map<String, Object> params) throws IOException {
        write(Map.of("jsonrpc", "2.0", "method", method, "params", params));
    }

    /** 首次打开文件发送 didOpen（全文快照）；已打开则走 didChange 同步最新内容。 */
    public void open(Path file) throws IOException {
        String uri = file.toUri().toString();
        if (docs.containsKey(uri)) {
            sync(file);
            return;
        }
        String text = Files.readString(file, StandardCharsets.UTF_8);
        notify("textDocument/didOpen", Map.of("textDocument", Map.of(
                "uri", uri, "languageId", languageId(file), "version", 1, "text", text)));
        docs.put(uri, new Doc(1, text));
    }

    /** 已打开文档内容变化时发 textDocument/didChange（全量文本增量），并清旧诊断等新推送。 */
    public void sync(Path file) throws IOException {
        String uri = file.toUri().toString();
        Doc doc = docs.get(uri);
        if (doc == null) {
            return;
        }
        String text = Files.readString(file, StandardCharsets.UTF_8);
        if (text.equals(doc.text())) {
            return;
        }
        int version = doc.version() + 1;
        // 先清旧诊断再发通知：避免服务端新推送抢在清理之前到达又被抹掉
        diagnosticsByUri.remove(uri);
        notify("textDocument/didChange", Map.of(
                "textDocument", Map.of("uri", uri, "version", version),
                "contentChanges", List.of(Map.of("text", text))));
        docs.put(uri, new Doc(version, text));
    }

    /** 文件被写后同步：已打开的推 didChange；读不到（被删/移动）则忘掉文档，下次重新 didOpen。 */
    public void changed(Path file) {
        String uri = file.toUri().toString();
        if (!docs.containsKey(uri)) {
            return;
        }
        try {
            sync(file);
        } catch (IOException e) {
            docs.remove(uri);
            diagnosticsByUri.remove(uri);
        }
    }

    /** 等该文件第一次 publishDiagnostics；服务端主动推空列表也算已诊断。 */
    public List<Map<String, Object>> awaitDiagnostics(Path file, long waitMs) throws InterruptedException {
        String uri = file.toUri().toString();
        long deadline = System.currentTimeMillis() + waitMs;
        while (System.currentTimeMillis() < deadline) {
            List<Map<String, Object>> d = diagnosticsByUri.get(uri);
            if (d != null) {
                return d;
            }
            Thread.sleep(50);
        }
        return diagnosticsByUri.get(uri);
    }

    static String languageId(Path file) {
        String n = file.getFileName().toString().toLowerCase();
        int dot = n.lastIndexOf('.');
        String ext = dot < 0 ? "" : n.substring(dot + 1);
        return switch (ext) {
            case "java" -> "java";
            case "kt" -> "kotlin";
            case "py" -> "python";
            case "ts" -> "typescript";
            case "tsx" -> "typescriptreact";
            case "js", "mjs", "cjs" -> "javascript";
            case "jsx" -> "javascriptreact";
            case "go" -> "go";
            case "rs" -> "rust";
            case "c", "h" -> "c";
            case "cc", "cpp", "hpp", "hxx" -> "cpp";
            default -> ext.isEmpty() ? "plaintext" : ext;
        };
    }

    private synchronized void write(Map<String, Object> message) throws IOException {
        byte[] body = Json.write(message).getBytes(StandardCharsets.UTF_8);
        out.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private void readLoop() {
        try {
            while (!closed) {
                String line = readHeaderLine();
                if (line == null) {
                    break;
                }
                if (!line.toLowerCase().startsWith("content-length:")) {
                    continue;
                }
                int len;
                try {
                    len = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
                } catch (NumberFormatException e) {
                    continue;
                }
                while (true) {
                    String h = readHeaderLine();
                    if (h == null || h.isEmpty()) {
                        break;
                    }
                }
                byte[] body = in.readNBytes(len);
                if (body.length < len) {
                    break;
                }
                Map<String, Object> msg = Json.readMap(new String(body, StandardCharsets.UTF_8));
                dispatch(msg);
            }
        } catch (Exception e) {
            if (!closed) {
                lastError = e.getMessage();
                log.warn("lsp reader exit name={} msg={}", name, e.getMessage());
            }
        } finally {
            closed = true;
            for (CompletableFuture<Map<String, Object>> f : pending.values()) {
                f.completeExceptionally(new IOException("LSP " + name + " 已退出"));
            }
            pending.clear();
        }
    }

    @SuppressWarnings("unchecked")
    private void dispatch(Map<String, Object> msg) {
        Object id = msg.get("id");
        if (id instanceof Number n && msg.get("method") == null) {
            CompletableFuture<Map<String, Object>> f = pending.get(n.longValue());
            if (f != null) {
                f.complete(msg);
            }
            return;
        }
        if (msg.get("method") == null) {
            return;
        }
        String method = String.valueOf(msg.get("method"));
        if (id != null) {
            /* 服务端反向请求：workspace/configuration 等一律回 null，否则部分语言服务器会卡住等答复。 */
            try {
                Map<String, Object> reply = new LinkedHashMap<>();
                reply.put("jsonrpc", "2.0");
                reply.put("id", id);
                reply.put("result", null);
                write(reply);
            } catch (IOException e) {
                lastError = e.getMessage();
            }
            return;
        }
        if ("textDocument/publishDiagnostics".equals(method) && msg.get("params") instanceof Map<?, ?> p) {
            Object uri = p.get("uri");
            Object diags = p.get("diagnostics");
            if (uri instanceof String u && diags instanceof List<?> list) {
                List<Map<String, Object>> copy = new ArrayList<>();
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) {
                        copy.add((Map<String, Object>) m);
                    }
                }
                diagnosticsByUri.put(u, copy);
            }
        }
    }

    private String readHeaderLine() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                return buf.toString(StandardCharsets.US_ASCII);
            }
            if (c != '\r') {
                buf.write(c);
            }
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.US_ASCII);
    }

    @Override
    public void close() {
        closed = true;
        try {
            notify("exit", Map.of());
        } catch (Exception ignored) {
            // 进程可能已退出
        }
        proc.destroy();
        try {
            if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
        }
        try {
            reader.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
