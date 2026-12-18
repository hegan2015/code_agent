package com.codeagent.mcp;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** MCP server 配置（详细设计 §9.1）。command 与 url 恰好其一。 */
public record McpServerConfig(String name, String command, List<String> args, Map<String, String> env,
                              String cwd, String url, String transport, boolean disabled, long timeoutMs) {

    @SuppressWarnings("unchecked")
    public static McpServerConfig parse(String name, Map<String, Object> raw) {
        String command = raw.get("command") instanceof String s ? s : null;
        String url = raw.get("url") instanceof String s ? s : null;
        if ((command == null) == (url == null)) {
            throw new IllegalArgumentException("MCP server " + name + " 必须恰好配置 command 或 url 之一");
        }
        List<String> args = raw.get("args") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of();
        Map<String, String> env = new LinkedHashMap<>();
        if (raw.get("env") instanceof Map<?, ?> em) {
            for (Map.Entry<String, Object> e : ((Map<String, Object>) em).entrySet()) {
                env.put(e.getKey(), resolveEnv(String.valueOf(e.getValue())));
            }
        }
        String cwd = raw.get("cwd") instanceof String s ? s : null;
        if (cwd != null && !Path.of(cwd).isAbsolute()) {
            throw new IllegalArgumentException("MCP server " + name + " 的 cwd 必须是绝对路径：" + cwd);
        }
        String transport;
        if (command != null) {
            if (raw.containsKey("transport")) {
                throw new IllegalArgumentException("MCP server " + name + " 是 stdio，不接受 transport 字段");
            }
            transport = "stdio";
        } else {
            transport = raw.get("transport") instanceof String s ? s : "streamable-http";
            if (!List.of("streamable-http", "sse").contains(transport)) {
                throw new IllegalArgumentException("MCP server " + name + " 的 transport 非法：" + transport);
            }
            if ("sse".equals(transport)) {
                throw new IllegalArgumentException("MCP server " + name
                        + "：旧 HTTP+SSE 双端点传输已于 2025-03-26 弃用，本实现未支持。请改 transport=streamable-http。");
            }
        }
        boolean disabled = Boolean.TRUE.equals(raw.get("disabled"));
        long timeout = raw.get("timeout_ms") instanceof Number n ? n.longValue() : 60_000;
        if (timeout < 1000) {
            timeout = 60_000;
        }
        return new McpServerConfig(name, command, args, env, cwd, url, transport, disabled, timeout);
    }

    /** ${env:VAR} 引用，密钥不写死在配置里。 */
    private static String resolveEnv(String value) {
        if (value == null) {
            return "";
        }
        Matcher m = Pattern.compile("\\$\\{env:([A-Za-z_][A-Za-z0-9_]*)}")
                .matcher(value);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String v = System.getenv(m.group(1));
            m.appendReplacement(out, Matcher.quoteReplacement(v == null ? "" : v));
        }
        m.appendTail(out);
        return out.toString();
    }
}