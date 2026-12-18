package com.codeagent.tool.builtin;

import com.codeagent.tool.ToolContext;
import com.codeagent.util.Json;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 假设台账：模型自行拍板的默认值逐条落盘，跨轮可见、压缩不丢。
 * 目的不是限制自主，而是把「我已假设 X」显式化，用户可随时纠正。
 * 落盘 <workspace>/.codeagent/assumptions/<sessionId>.jsonl。
 */
public final class Assumptions {

    private static final int MAX_ENTRIES = 40;
    private static final int MAX_RENDER = 12;
    private static final int MAX_TEXT = 400;

    private Assumptions() {
    }

    public static Path dir(Path workspace) {
        return workspace.resolve(".codeagent/assumptions");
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

    public static synchronized void record(ToolContext ctx, String text, String basis) {
        String body = trim(text);
        if (body.isBlank()) {
            return;
        }
        if (body.length() > MAX_TEXT) {
            body = body.substring(0, MAX_TEXT) + "…";
        }
        List<Map<String, Object>> all = entries(ctx.session.workspace, ctx.sessionId());
        String norm = normalize(body);
        for (Map<String, Object> e : all) {
            if (norm.equals(normalize(String.valueOf(e.get("text"))))) {
                return;
            }
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("round", ctx.session.rounds.get());
        line.put("ts", Instant.now().toString());
        line.put("text", body);
        line.put("basis", trim(basis));
        try {
            Path f = file(ctx.session.workspace, ctx.sessionId());
            Files.createDirectories(f.getParent());
            Files.writeString(f, Json.write(line) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // 落盘失败不阻断：本轮返回文本仍包含该假设
        }
    }

    public static List<Map<String, Object>> entries(Path workspace, String sessionId) {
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
            // 文件损坏按空处理
        }
        if (out.size() > MAX_ENTRIES) {
            return new ArrayList<>(out.subList(out.size() - MAX_ENTRIES, out.size()));
        }
        return out;
    }

    /** 宿主尾注入正文（不含 [宿主注入] 头）；无假设返回空串。 */
    public static String render(Path workspace, String sessionId) {
        List<Map<String, Object>> all = entries(workspace, sessionId);
        if (all.isEmpty()) {
            return "";
        }
        int from = Math.max(0, all.size() - MAX_RENDER);
        StringBuilder sb = new StringBuilder("已声明的假设（如与用户意图不符，请立即纠正并说明）：\n");
        for (int i = from; i < all.size(); i++) {
            Map<String, Object> e = all.get(i);
            sb.append("- ").append(e.get("text"));
            String basis = trim(String.valueOf(e.getOrDefault("basis", "")));
            if (!basis.isBlank()) {
                sb.append("（依据：").append(basis).append("）");
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String normalize(String s) {
        return trim(s).replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
}
