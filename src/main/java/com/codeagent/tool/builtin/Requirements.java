package com.codeagent.tool.builtin;

import com.codeagent.util.Json;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户原始需求逐字存档。上下文压缩会物理删除早期历史，这里保证需求原文可逐字回填，
 * 避免模型把 5 个需求点摘要成 3 个。
 * 落盘 <workspace>/.codeagent/requirements/<sessionId>.jsonl。
 */
public final class Requirements {

    private static final int MAX_ENTRIES = 12;
    private static final int MAX_CHARS = 6000;
    private static final int MAX_ENTRY_CHARS = 4000;

    private Requirements() {
    }

    public static Path dir(Path workspace) {
        return workspace.resolve(".codeagent/requirements");
    }

    public static Path file(Path workspace, String sessionId) {
        return dir(workspace).resolve(safeId(sessionId) + ".jsonl");
    }

    private static String safeId(String sessionId) {
        if (sessionId == null || !sessionId.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("非法会话 id:" + sessionId);
        }
        return sessionId;
    }

    public static synchronized void record(Path workspace, String sessionId, int round, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        String body = text.length() > MAX_ENTRY_CHARS ? text.substring(0, MAX_ENTRY_CHARS) + "…[已截断]" : text;
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("round", round);
        line.put("ts", Instant.now().toString());
        line.put("text", body);
        try {
            Path f = file(workspace, sessionId);
            Files.createDirectories(f.getParent());
            Files.writeString(f, Json.write(line) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // 存档失败不阻断会话：下一次用户消息会再写
        }
    }

    /** 取本轮开始以来的用户原话（含当前这条），供宿主尾注入逐字回填。 */
    public static String since(Path workspace, String sessionId, int fromRound) {
        List<String> texts = new ArrayList<>();
        for (Map<String, Object> e : entries(workspace, sessionId)) {
            int round = e.get("round") instanceof Number n ? n.intValue() : 0;
            String t = String.valueOf(e.getOrDefault("text", "")).trim();
            if (round >= fromRound && !t.isEmpty()) {
                texts.add(t);
            }
        }
        if (texts.isEmpty()) {
            return "";
        }
        String joined = String.join("\n\n", texts);
        return joined.length() > MAX_CHARS ? joined.substring(joined.length() - MAX_CHARS) : joined;
    }

    private static final int ORIGIN_CHARS = 1500;

    /** 本会话第一条需求：跨轮压缩后仍靠它恢复「最初要做什么」。 */
    public static String origin(Path workspace, String sessionId) {
        List<Map<String, Object>> all = readAll(workspace, sessionId);
        if (all.isEmpty()) {
            return "";
        }
        String t = String.valueOf(all.get(0).getOrDefault("text", "")).trim();
        return t.length() > ORIGIN_CHARS ? t.substring(0, ORIGIN_CHARS) + "…[已截断]" : t;
    }

    /** 最近若干条用户消息（跨轮），供调试与恢复使用。 */
    public static List<Map<String, Object>> entries(Path workspace, String sessionId) {
        List<Map<String, Object>> out = readAll(workspace, sessionId);
        if (out.size() > MAX_ENTRIES) {
            return new ArrayList<>(out.subList(out.size() - MAX_ENTRIES, out.size()));
        }
        return out;
    }

    private static List<Map<String, Object>> readAll(Path workspace, String sessionId) {
        Path f = file(workspace, sessionId);
        List<Map<String, Object>> out = new ArrayList<>();
        if (!Files.exists(f)) {
            return out;
        }
        try {
            for (String raw : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                if (raw.isBlank()) {
                    continue;
                }
                Object o = Json.read(raw);
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> e = new LinkedHashMap<>();
                    m.forEach((k, v) -> e.put(String.valueOf(k), v));
                    out.add(e);
                }
            }
        } catch (Exception ignored) {
            // 文件损坏按空处理，不影响主流程
        }
        return out;
    }
}
