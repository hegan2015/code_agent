package com.codeagent.tool.builtin;

import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import com.codeagent.util.Json;
import java.io.IOException;
import java.time.Instant;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** TodoList 工具：维护当前工作区的待办事项清单。 */
@Component
public class TodoListTool implements Tool {

    private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();

    @Override
    public String name() {
        return "TodoList";
    }

    @Override
    public Map<String, Object> spec() {
        Map<String, Object> item = Schemas.props(
                "content", Schemas.prop("string", "步骤描述"),
                "status", Schemas.prop("string", "pending | in_progress | completed"),
                "activeForm", Schemas.prop("string", "进行时表述"));
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("type", "object");
        items.put("properties", item);
        items.put("required", List.of("content", "status"));
        Map<String, Object> todos = new LinkedHashMap<>();
        todos.put("type", "array");
        todos.put("description", "本轮执行步骤，全量覆盖写入");
        todos.put("items", items);
        return Schemas.spec(name(), "维护本轮执行步骤，全量覆盖。同时 in_progress 至多 1 条。"
                        + "状态逐项即时提交：开始一项前置 in_progress，完成一项立即置 completed，"
                        + "不要攒到最后统一更新。待办不受上下文压缩影响。"
                        + "注意：这是本轮执行步骤，不是任务台账；不得用它记录、删除或改写需求项，"
                        + "需求任务请用 TaskUpdate 维护。",
                Schemas.props("todos", todos), List.of("todos"));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    @SuppressWarnings("unchecked")
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object t = args.get("todos");
        if (!(t instanceof List<?> list)) {
            return ToolResult.fail("缺少参数 todos（array）。每项需 content 与 status。");
        }
        List<Map<String, Object>> todos = new ArrayList<>();
        int inProgress = 0;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                return ToolResult.fail("todos 每项必须是对象，含 content 与 status。");
            }
            Map<String, Object> todo = (Map<String, Object>) m;
            String status = String.valueOf(todo.get("status"));
            if (!List.of("pending", "in_progress", "completed").contains(status)) {
                return ToolResult.fail("status 取值非法：" + status + "。只能是 pending / in_progress / completed。");
            }
            if (!(todo.get("content") instanceof String c) || c.isBlank()) {
                return ToolResult.fail("每项必须有非空 content。");
            }
            if ("in_progress".equals(status)) {
                inProgress++;
            }
            todos.add(todo);
        }
        if (inProgress > 1) {
            return ToolResult.fail("同时 in_progress 有 " + inProgress + " 条，至多 1 条。请先收尾当前任务再开新的。");
        }
        Path file = todoFile(ctx);
        try {
            synchronized (lock(file)) {
                Files.createDirectories(file.getParent());
                invalidateList(file);
                Files.writeString(file, Json.write(todos),
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            }
        } catch (Exception e) {
            return ToolResult.fail("待办落盘失败：" + file + "，原因 " + e.getMessage());
        }
        String seeded = TaskLedger.seedIfEmpty(ctx, todos);
        String text = "已写入本轮步骤 " + todos.size() + " 条（in_progress " + inProgress + " 条）：" + file;
        if (seeded != null) {
            text += "\n" + seeded;
        }
        return ToolResult.ok(text);
    }

    public static Path stepsDir(Path workspace) {
        return workspace.resolve(".codeagent/todos");
    }

    public static Path stepsFile(Path workspace, String sessionId) {
        if (sessionId == null || !sessionId.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("非法会话 id:" + sessionId);
        }
        return stepsDir(workspace).resolve(sessionId + ".json");
    }

    public static Path todoFile(ToolContext ctx) {
        return stepsFile(ctx.session.workspace, ctx.sessionId());
    }

    private static Object lock(Path file) {
        return LOCKS.computeIfAbsent(file.toAbsolutePath().normalize().toString(), k -> new Object());
    }

    public static List<Map<String, Object>> load(Path file) {
        synchronized (lock(file)) {
            migrateLegacy(file);
            return loadList(file);
        }
    }

    /** 旧工作区级 todos.json 一次性复制到本会话步骤文件；只迁一次，不删原文件。 */
    private static void migrateLegacy(Path file) {
        Path dir = file.getParent();
        Path codeagent = dir == null ? null : dir.getParent();
        if (codeagent == null) {
            return;
        }
        Path marker = dir.resolve(".legacy-migrated");
        Path legacy = codeagent.resolve("todos.json");
        synchronized (lock(marker)) {
            if (Files.exists(marker) || !Files.exists(legacy) || Files.exists(file)) {
                return;
            }
            try {
                Files.createDirectories(dir);
                Files.copy(legacy, file);
                Files.writeString(marker, Instant.now().toString(),
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (Exception ignored) {
                // 迁移失败不阻断：下次访问重试
            }
        }
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> loadList(Path file) {
        try {
            if (!Files.exists(file)) {
                return List.of();
            }
            // 步骤文件每轮尾注入都会读：mtime+size 未变复用解析结果
            long mtime = Files.getLastModifiedTime(file).toMillis();
            long size = Files.size(file);
            String key = file.toAbsolutePath().normalize().toString();
            CachedList c = LIST_CACHE.get(key);
            if (c != null && c.mtime() == mtime && c.size() == size) {
                return c.list();
            }
            Object o = Json.read(Files.readString(file));
            List<Map<String, Object>> out = o instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
            LIST_CACHE.put(key, new CachedList(mtime, size, out));
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private record CachedList(long mtime, long size, List<Map<String, Object>> list) {
    }

    private static final Map<String, CachedList> LIST_CACHE = new ConcurrentHashMap<>();

    private static void invalidateList(Path file) {
        LIST_CACHE.remove(file.toAbsolutePath().normalize().toString());
    }

    /** 每轮以宿主尾消息注入，压缩不淘汰待办（§4.4 例外项）。 */
    public static String render(Path file) {
        List<Map<String, Object>> todos = load(file);
        if (todos.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("[本轮执行步骤]\n");
        for (Map<String, Object> t : todos) {
            sb.append("- [").append(t.get("status")).append("] ").append(t.get("content")).append('\n');
        }
        return sb.toString();
    }

    /** /clear 与永久删除会话时清理本会话步骤文件（旧工作区级文件保留）。 */
    public static void clear(Path workspace, String sessionId) throws IOException {
        Path f = stepsFile(workspace, sessionId);
        invalidateList(f);
        Files.deleteIfExists(f);
    }
}
