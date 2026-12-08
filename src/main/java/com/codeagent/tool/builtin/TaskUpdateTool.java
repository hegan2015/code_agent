package com.codeagent.tool.builtin;

import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话任务台账唯一写入口：只支持逐项 add / update / drop / reopen，没有整体覆盖删除。
 * 删除只能是 drop + reason，从数据模型上杜绝任务静默消失。
 */
@Component
public class TaskUpdateTool implements Tool {

    @Override
    public String name() {
        return "TaskUpdate";
    }

    @Override
    public Map<String, Object> spec() {
        Map<String, Object> op = Schemas.props(
                "op", Schemas.prop("string", "add | update | drop | reopen"),
                "id", Schemas.prop("string", "任务 id，update/drop/reopen 必填"),
                "content", Schemas.prop("string", "任务描述；add 必填，update 可改"),
                "status", Schemas.prop("string", "pending | in_progress | completed；update 用"),
                "acceptance", Schemas.prop("string", "验收命令（可复现的判定方式）；add/update 用。"
                        + "声明后必须先 VerifyItem 跑通才能 completed"),
                "note", Schemas.prop("string", "备注，可选"),
                "reason", Schemas.prop("string", "放弃原因，drop 必填"));
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("type", "object");
        items.put("properties", op);
        Map<String, Object> operations = new LinkedHashMap<>();
        operations.put("type", "array");
        operations.put("description", "一次提交的台账操作，全部通过才落盘");
        operations.put("items", items);
        return Schemas.spec(name(), "维护会话任务台账（跨轮稳定）。多步任务开始前先 add 建立台账，"
                        + "每项尽量给 acceptance（可复现的验收命令）；"
                        + "开始一项 update 为 in_progress；完成一项先 VerifyItem 跑通验收命令，再 update 为 completed；"
                        + "确定不做必须 drop 并提供 reason（只标记放弃，不会物理删除）；"
                        + "需要恢复已放弃任务用 reopen。"
                        + "本轮临时执行步骤用 TodoList，不要用本工具表达步骤；本工具不支持整体覆盖清单。",
                Schemas.props("operations", operations), List.of("operations"));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    @SuppressWarnings("unchecked")
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object raw = args.get("operations");
        if (!(raw instanceof List<?> list)) {
            return ToolResult.fail("缺少参数 operations（array）。每项需 op 与对应字段。");
        }
        List<Map<String, Object>> ops = new java.util.ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                return ToolResult.fail("operations 每项必须是对象，含 op 与对应字段。");
            }
            ops.add((Map<String, Object>) m);
        }
        try {
            TaskLedger.Applied applied = TaskLedger.apply(ctx, ops);
            return ToolResult.ok(TaskLedger.renderSummary(applied.rev(), applied.tasks(), applied.notes()));
        } catch (TaskLedger.LedgerException e) {
            return ToolResult.fail(e.getMessage());
        }
    }
}
