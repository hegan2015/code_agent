package com.codeagent.tool.builtin;

import com.codeagent.tool.ToolContext;
import com.codeagent.util.Json;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任务验收证据。台账项标记 completed 前必须有一条「验收命令实际跑通」的记录，
 * 否则「说 3 做 2」无法被发现。
 * 落盘 <workspace>/.codeagent/evidence/<sessionId>.jsonl。
 */
public final class Evidence {

    private static final int MAX_TAIL = 600;

    private Evidence() {
    }

    public static Path dir(Path workspace) {
        return workspace.resolve(".codeagent/evidence");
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

    public static synchronized void record(ToolContext ctx, String itemId, String command,
                                          boolean ok, String output) {
        String tail = output == null ? "" : output;
        if (tail.length() > MAX_TAIL) {
            tail = tail.substring(0, MAX_TAIL) + "…";
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("ts", Instant.now().toString());
        line.put("round", ctx.session.rounds.get());
        line.put("item_id", itemId);
        line.put("command", command == null ? "" : command);
        line.put("ok", ok);
        line.put("output", tail);
        try {
            Path f = file(ctx.session.workspace, ctx.sessionId());
            Files.createDirectories(f.getParent());
            Files.writeString(f, Json.write(line) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // 写证据失败不阻断：台账侧会因查不到通过记录而拒绝 completed
        }
    }

    /** 该项最近一次验收是否通过，且验收命令与当前 acceptance 完全一致（改过验收命令即失效）。 */
    public static boolean passed(Path workspace, String sessionId, String itemId, String command) {
        if (command == null || command.isBlank()) {
            return true;
        }
        Map<String, Object> last = lastFor(workspace, sessionId, itemId);
        if (last == null) {
            return false;
        }
        return Boolean.TRUE.equals(last.get("ok")) && command.trim().equals(String.valueOf(last.get("command")).trim());
    }

    public static Map<String, Object> lastFor(Path workspace, String sessionId, String itemId) {
        Path f = file(workspace, sessionId);
        if (!Files.exists(f)) {
            return null;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(f, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
        for (int i = lines.size() - 1; i >= 0; i--) {
            String raw = lines.get(i);
            if (raw.isBlank()) {
                continue;
            }
            try {
                Object o = Json.read(raw);
                if (o instanceof Map<?, ?> m && itemId.equals(String.valueOf(m.get("item_id")))) {
                    Map<String, Object> e = new LinkedHashMap<>();
                    m.forEach((k, v) -> e.put(String.valueOf(k), v));
                    return e;
                }
            } catch (Exception ignored) {
                // 跳过损坏行
            }
        }
        return null;
    }
}
