package com.codeagent.tool.builtin;

import com.codeagent.index.TestMap;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import java.util.ArrayList;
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
                        + "completed 前必须有 acceptance 且先 VerifyItem 跑通；没有验收命令的任务不能标 completed"),
                "note", Schemas.prop("string", "备注，可选"),
                "after", Schemas.prop("array", "依赖的任务 id 列表（add/update 用）：被依赖项放弃或阻塞时，"
                        + "宿主会提示重规划下游任务"),
                "reason", Schemas.prop("string", "放弃原因，drop 必填"),
                "blocker", Schemas.prop("string", "drop 的阻塞类型：缺权限 | 缺环境 | 缺数据 | 方向不清 | 做不到 | 用户取消"),
                "need_user", Schemas.prop("string", "drop 后需要用户做什么才能恢复，可选"));
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("type", "object");
        items.put("properties", op);
        Map<String, Object> operations = new LinkedHashMap<>();
        operations.put("type", "array");
        operations.put("description", "一次提交的台账操作，全部通过才落盘");
        operations.put("items", items);
        return Schemas.spec(name(), "维护会话任务台账（跨轮稳定）。多步任务开始前先 add 建立台账，"
                        + "每项必须给 acceptance（可复现的验收命令），没有 acceptance 不能 completed；"
                        + "开始一项 update 为 in_progress；完成一项先 VerifyItem 跑通验收命令，再 update 为 completed；"
                        + "确定不做必须 drop 并提供 reason，同时给 blocker（缺权限/缺环境/缺数据/方向不清/做不到/用户取消）"
                        + "与 need_user（需要用户做什么才能恢复）；一次放弃多项或放弃主线项须先输出阻塞卡（只标记放弃，不会物理删除）；"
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
        List<Map<String, Object>> ops = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                return ToolResult.fail("operations 每项必须是对象，含 op 与对应字段。");
            }
            Map<String, Object> op = new LinkedHashMap<>((Map<String, Object>) m);
            if ("drop".equals(String.valueOf(op.get("op")))) {
                String reason = op.get("reason") instanceof String r ? r.trim() : "";
                String blocker = op.get("blocker") instanceof String b ? b.trim() : "";
                String needUser = op.get("need_user") instanceof String n ? n.trim() : "";
                StringBuilder merged = new StringBuilder();
                if (!blocker.isBlank()) {
                    merged.append('[').append(blocker).append("] ");
                }
                merged.append(reason);
                if (!needUser.isBlank()) {
                    if (!merged.isEmpty()) {
                        merged.append(" · ");
                    }
                    merged.append("需要用户：").append(needUser);
                }
                op.put("reason", merged.toString());
            }
            ops.add(op);
        }
        try {
            TaskLedger.Applied applied = TaskLedger.apply(ctx, ops);
            String summary = TaskLedger.renderSummary(applied.rev(), applied.tasks(), applied.notes());
            String hint = acceptanceHint(ctx, ops);
            return ToolResult.ok(hint.isEmpty() ? summary : summary + "\n" + hint);
        } catch (TaskLedger.LedgerException e) {
            return ToolResult.fail(e.getMessage());
        }
    }

    /** 新增项没写 acceptance 时，按最近改动文件与测试映射给一条可执行命令作参考。 */
    private static String acceptanceHint(ToolContext ctx, List<Map<String, Object>> ops) {
        boolean missing = false;
        for (Map<String, Object> op : ops) {
            if ("add".equals(String.valueOf(op.get("op")))
                    && String.valueOf(op.getOrDefault("acceptance", "")).isBlank()) {
                missing = true;
                break;
            }
        }
        if (!missing) {
            return "";
        }
        List<String> files = new ArrayList<>();
        if (ctx.session.turnFiles != null) {
            for (Map<String, Object> f : ctx.session.turnFiles) {
                if (f.get("path") instanceof String p && !p.isBlank()) {
                    files.add(p);
                }
            }
        }
        if (files.isEmpty()) {
            files.addAll(ctx.session.focusFiles);
        }
        String command = TestMap.verifyCommand(ctx.session.workspace, files);
        if (command == null || command.isBlank()) {
            return "";
        }
        return "建议验收命令（依据最近改动文件与测试映射，可按任务实际判定调整）：" + command;
    }
}
