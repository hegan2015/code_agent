package com.codeagent.tool.builtin;

import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import com.codeagent.util.Json;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class TodoListTool implements Tool {

    @Override
    public String name() {
        return "TodoList";
    }

    @Override
    public Map<String, Object> spec() {
        Map<String, Object> item = Schemas.props(
                "content", Schemas.prop("string", "任务描述"),
                "status", Schemas.prop("string", "pending | in_progress | completed"),
                "activeForm", Schemas.prop("string", "进行时表述"));
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("type", "object");
        items.put("properties", item);
        items.put("required", List.of("content", "status"));
        Map<String, Object> todos = new LinkedHashMap<>();
        todos.put("type", "array");
        todos.put("description", "全量覆盖写入");
        todos.put("items", items);
        return Schemas.spec(name(), "维护本会话待办清单，全量覆盖。同时 in_progress 至多 1 条。"
                        + "状态逐项即时提交：开始一项前置 in_progress，完成一项立即置 completed，"
                        + "不要攒到最后统一更新。待办不受上下文压缩影响。",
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
            Files.createDirectories(file.getParent());
            Files.writeString(file, Json.write(todos));
        } catch (Exception e) {
            return ToolResult.fail("待办落盘失败：" + file + "，原因 " + e.getMessage());
        }
        return ToolResult.ok("已写入待办 " + todos.size() + " 条（in_progress " + inProgress + " 条）：" + file);
    }

    public static Path todoFile(ToolContext ctx) {
        return ctx.workspaceRoot.resolve(".codeagent/todos.json");
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> load(Path file) {
        try {
            if (!Files.exists(file)) {
                return List.of();
            }
            Object o = Json.read(Files.readString(file));
            return o instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 每轮以宿主尾消息注入，压缩不淘汰待办（§4.4 例外项）。 */
    public static String render(Path file) {
        List<Map<String, Object>> todos = load(file);
        if (todos.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("[当前待办]\n");
        for (Map<String, Object> t : todos) {
            sb.append("- [").append(t.get("status")).append("] ").append(t.get("content")).append('\n');
        }
        return sb.toString();
    }
}