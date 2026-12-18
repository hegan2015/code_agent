package com.codeagent.tool.builtin;

import com.codeagent.llm.ToolCall;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolExecutor;
import com.codeagent.tool.ToolResult;
import java.util.Locale;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 台账项验收：真正执行验收命令并经权限链，结果作为证据落盘。
 * 台账的 completed 闸门只认这里记录的通过证据——「我觉得做完了」不算完成。
 */
@Component
public class VerifyItemTool implements Tool {

    private final ObjectProvider<ToolExecutor> executorSource;

    /** 延迟解析，避免 ToolExecutor ↔ Tool 启动期成环。 */
    public VerifyItemTool(ObjectProvider<ToolExecutor> executorSource) {
        this.executorSource = executorSource;
    }

    @Override
    public String name() {
        return "VerifyItem";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "执行台账某项的验收命令，通过后写入验收证据，之后才能把该项标记 completed。"
                        + "命令会像 Bash 一样经过权限链；同一任务的验收命令需与 acceptance 一致。"
                        + "工作区未变更时同一命令直接复用上次通过证据，不重跑；依赖外部状态（服务/网络）的验收传 rerun=true。"
                        + "验收失败时先修再验，不要直接完成；确实做不到就 drop 并写明原因。",
                Schemas.props(
                        "item_id", Schemas.prop("string", "台账任务 id（t_xxxxxxxx）"),
                        "command", Schemas.prop("string", "验收命令，例如 mvn -q -Dtest=X test、curl -s localhost:8104/health"),
                        "note", Schemas.prop("string", "本次验收说明，可选"),
                        "rerun", Schemas.prop("boolean", "默认 false；true 时即使有可复用证据也强制重跑")),
                List.of("item_id", "command"));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public long timeoutMs() {
        return 600_000;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        String itemId = args.get("item_id") instanceof String s ? s.trim() : "";
        String command = args.get("command") instanceof String c ? c.trim() : "";
        if (itemId.isBlank() || command.isBlank()) {
            return ToolResult.fail("缺少参数：item_id 与 command 都必须非空。");
        }
        String lowered = command.toLowerCase(Locale.ROOT);
        if (lowered.contains(".tmp/") || lowered.contains("/scratch") || lowered.contains("scratch/")) {
            return ToolResult.fail("验收命令只依赖自研临时脚本/产物（" + command + "）。"
                    + "请改用外部独立 oracle：真实运行链路（启动服务/CLI/官方测试）、官方测试套件，"
                    + "或与独立样本对拍；自研脚本只用于迭代，不能作为完成的唯一证据。");
        }
        TaskLedger.Ledger led = TaskLedger.load(ctx.session.workspace, ctx.sessionId());
        Map<String, Object> task = null;
        StringBuilder ids = new StringBuilder();
        for (Map<String, Object> t : led.tasks()) {
            if (ids.length() > 0) {
                ids.append("、");
            }
            ids.append(t.get("id")).append("(").append(t.get("content")).append(")");
            if (itemId.equals(String.valueOf(t.get("id")))) {
                task = t;
            }
        }
        if (task == null) {
            return ToolResult.fail("台账中不存在任务 " + itemId + "。当前任务："
                    + (ids.length() == 0 ? "空" : ids.toString()));
        }
        String acceptance = String.valueOf(task.getOrDefault("acceptance", "")).trim();
        if (acceptance.isBlank()) {
            Map<String, Object> op = new LinkedHashMap<>();
            op.put("op", "update");
            op.put("id", itemId);
            op.put("acceptance", command);
            try {
                TaskLedger.apply(ctx, List.of(op));
            } catch (TaskLedger.LedgerException e) {
                return ToolResult.fail("登记验收命令失败：" + e.getMessage());
            }
        } else if (!acceptance.equals(command)) {
            return ToolResult.fail("任务 " + itemId + " 的验收命令是「" + acceptance + "」，与本次「" + command
                    + "」不一致。请用原验收命令执行；若确需更换，先 TaskUpdate 修改 acceptance，再重新验收。");
        }

        if (!Boolean.TRUE.equals(args.get("rerun"))) {
            Map<String, Object> prev = Evidence.reusable(ctx.session.workspace, ctx.sessionId(), itemId, command);
            if (prev != null) {
                return ToolResult.ok("验收复用：该命令上次已跑通且工作区此后未变更，未重跑（证据时间 "
                        + prev.get("ts") + "）。\n--- 上次验收输出 ---\n" + prev.get("output")
                        + "\n现在可以把 " + itemId + " 标记 completed。");
            }
        }

        ToolExecutor executor = executorSource.getObject();
        Map<String, Object> bashArgs = new LinkedHashMap<>();
        bashArgs.put("command", command);
        ToolCall call = new ToolCall("verify_" + UUID.randomUUID().toString().substring(0, 8), "Bash", bashArgs);
        ToolResult r = executor.execute(ctx.session, ctx, call, ctx.session.rounds.get(), null);
        String out = r.text == null ? "" : r.text;
        Evidence.record(ctx, itemId, command, r.ok, out);

        String note = args.get("note") instanceof String n && !n.isBlank() ? "（" + n.trim() + "）" : "";
        if (r.ok) {
            return ToolResult.ok("验收通过，证据已记录" + note + "：任务 " + itemId + " · " + command
                    + "\n--- 验收输出 ---\n" + out + "\n现在可以把 " + itemId + " 标记 completed。");
        }
        return ToolResult.fail("验收未通过，证据已记录" + note + "：任务 " + itemId + " · " + command
                + "\n--- 验收输出 ---\n" + out + "\n请修复后重新验收；若判断无法完成，用 drop 写明 reason。");
    }
}
