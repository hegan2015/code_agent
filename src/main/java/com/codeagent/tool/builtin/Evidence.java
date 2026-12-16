package com.codeagent.tool.builtin;

import com.codeagent.tool.ToolContext;
import com.codeagent.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 任务验收证据。台账项标记 completed 前必须有一条「验收命令实际跑通」的记录，
 * 否则「说 3 做 2」无法被发现。
 * 落盘 <workspace>/.codeagent/evidence/<sessionId>.jsonl。
 */
public final class Evidence {

    private static final Logger log = LoggerFactory.getLogger(Evidence.class);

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
        line.put("ws_fp", workspaceFingerprint(ctx.session.workspace));
        try {
            Path f = file(ctx.session.workspace, ctx.sessionId());
            Files.createDirectories(f.getParent());
            Files.writeString(f, Json.write(line) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            log.debug("evidence append fail session={} item={} msg={}", ctx.sessionId(), itemId, e.getMessage());
            // 写证据失败不阻断：台账侧会因查不到通过记录而拒绝 completed
        }
    }

    /**
     * 该项最近一次验收是否通过：验收命令与当前 acceptance 完全一致（改过验收命令即失效），
     * 且工作区指纹与验收时一致——验收后改过代码，旧证据不再保证当前正确性，与 reusable 同一判定口径。
     */
    public static boolean passed(Path workspace, String sessionId, String itemId, String command) {
        if (command == null || command.isBlank()) {
            return true;
        }
        return reusable(workspace, sessionId, itemId, command) != null;
    }

    /** 证据复用：同一验收命令上次已跑通、且工作区内容此后未变更 → 返回该条证据；否则 null（须重跑）。 */
    public static Map<String, Object> reusable(Path workspace, String sessionId, String itemId, String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        Map<String, Object> last = lastFor(workspace, sessionId, itemId);
        if (last == null || !Boolean.TRUE.equals(last.get("ok"))
                || !command.trim().equals(String.valueOf(last.get("command")).trim())) {
            return null;
        }
        String fp = String.valueOf(last.getOrDefault("ws_fp", ""));
        if (fp.isBlank() || "null".equals(fp)) {
            return null;
        }
        return fp.equals(workspaceFingerprint(workspace)) ? last : null;
    }

    private static final Set<String> FP_IGNORED = Set.of(
            ".git", ".codeagent", "node_modules", "target", "build", "dist");

    /** 工作区内容指纹：源文件相对路径+大小+mtime（跳过构建/版本库/运行时目录）。失败返回空串=不可复用。 */
    public static String workspaceFingerprint(Path workspace) {
        List<String> entries = new ArrayList<>();
        try {
            Files.walkFileTree(workspace, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return FP_IGNORED.contains(dir.getFileName().toString())
                            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    entries.add(workspace.relativize(file) + "|" + attrs.size()
                            + "|" + attrs.lastModifiedTime().toMillis());
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception e) {
            log.debug("evidence fingerprint walk fail workspace={} msg={}", workspace, e.getMessage());
            return "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String e : entries) {
                md.update(e.getBytes(StandardCharsets.UTF_8));
                md.update((byte) '\n');
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            log.debug("evidence fingerprint digest fail workspace={} msg={}", workspace, e.getMessage());
            return "";
        }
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
            log.debug("evidence read fail file={} msg={}", f, e.getMessage());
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
            } catch (Exception e) {
                log.debug("evidence line parse skip file={} msg={}", f, e.getMessage());
                // 跳过损坏行
            }
        }
        return null;
    }
}
