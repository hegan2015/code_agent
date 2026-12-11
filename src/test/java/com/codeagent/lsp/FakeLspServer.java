package com.codeagent.lsp;

import com.codeagent.util.Json;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 测试用最小 LSP 服务：固定回应定义/引用/重命名，并在 didOpen 后推一条诊断。 */
public final class FakeLspServer {

    public static void main(String[] args) throws Exception {
        InputStream in = new BufferedInputStream(System.in);
        OutputStream out = System.out;
        while (true) {
            String header = readLine(in);
            if (header == null) {
                return;
            }
            if (!header.toLowerCase().startsWith("content-length:")) {
                continue;
            }
            int len = Integer.parseInt(header.substring(header.indexOf(':') + 1).trim());
            while (true) {
                String h = readLine(in);
                if (h == null || h.isEmpty()) {
                    break;
                }
            }
            byte[] body = in.readNBytes(len);
            Map<String, Object> msg = Json.readMap(new String(body, StandardCharsets.UTF_8));
            Object id = msg.get("id");
            String method = msg.get("method") == null ? null : String.valueOf(msg.get("method"));
            if (method == null) {
                continue;
            }
            if (id == null) {
                if ("textDocument/didOpen".equals(method)) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> td = (Map<String, Object>) ((Map<String, Object>) msg.get("params"))
                            .get("textDocument");
                    send(out, Map.of("jsonrpc", "2.0", "method", "textDocument/publishDiagnostics",
                            "params", Map.of("uri", td.get("uri"), "diagnostics", List.of(Map.of(
                                    "range", Map.of("start", Map.of("line", 1, "character", 0),
                                            "end", Map.of("line", 1, "character", 5)),
                                    "severity", 1, "message", "fake error")))));
                } else if ("textDocument/didChange".equals(method)) {
                    Map<String, Object> params = asMap(msg.get("params"));
                    Map<String, Object> td = asMap(params.get("textDocument"));
                    String text = "";
                    if (params.get("contentChanges") instanceof List<?> cc && !cc.isEmpty()) {
                        text = String.valueOf(asMap(cc.get(0)).get("text"));
                    }
                    send(out, Map.of("jsonrpc", "2.0", "method", "textDocument/publishDiagnostics",
                            "params", Map.of("uri", td.get("uri"), "diagnostics", List.of(Map.of(
                                    "range", Map.of("start", Map.of("line", 0, "character", 0),
                                            "end", Map.of("line", 0, "character", 1)),
                                    "severity", 1,
                                    "message", "fake change v" + td.get("version") + " len" + text.length())))));
                } else if ("exit".equals(method)) {
                    return;
                }
                continue;
            }
            Map<String, Object> reply = new LinkedHashMap<>();
            reply.put("jsonrpc", "2.0");
            reply.put("id", id);
            switch (method) {
                case "initialize" -> reply.put("result", Map.of("capabilities", Map.of()));
                case "textDocument/definition" -> reply.put("result", List.of(location(msg, 2)));
                case "textDocument/references" -> reply.put("result", List.of(location(msg, 0), location(msg, 3)));
                case "textDocument/rename" -> {
                    Map<String, Object> params = asMap(msg.get("params"));
                    String uri = String.valueOf(asMap(params.get("textDocument")).get("uri"));
                    String newName = String.valueOf(params.get("newName"));
                    reply.put("result", Map.of("changes", Map.of(uri,
                            List.of(Map.of("range", Map.of("start", Map.of("line", 0, "character", 0),
                                            "end", Map.of("line", 0, "character", 4)),
                                    "newText", newName)))));
                }
                default -> reply.put("result", null);
            }
            send(out, reply);
        }
    }

    private static Map<String, Object> location(Map<String, Object> msg, int line) {
        Map<String, Object> params = asMap(msg.get("params"));
        String uri = String.valueOf(asMap(params.get("textDocument")).get("uri"));
        return Map.of("uri", uri, "range", Map.of(
                "start", Map.of("line", line, "character", 0),
                "end", Map.of("line", line, "character", 9)));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static void send(OutputStream out, Map<String, Object> msg) throws IOException {
        byte[] body = Json.write(msg).getBytes(StandardCharsets.UTF_8);
        out.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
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
}
