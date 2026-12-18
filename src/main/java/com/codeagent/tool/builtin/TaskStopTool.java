package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** TaskStop 工具：终止指定后台任务及其子进程树。 */
@Component
public class TaskStopTool implements Tool {

    @Override
    public String name() {
        return "TaskStop";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(), "终止后台任务的进程树（含子进程）。",
                Schemas.props("task_id", Schemas.prop("string", "后台任务 id")), List.of("task_id"));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object id = args.get("task_id");
        if (!(id instanceof String taskId)) {
            return ToolResult.fail("缺少参数 task_id。当前任务：" + TaskOutputTool.activeList(ctx.session));
        }
        AgentSession.BackgroundTask t = ctx.session.tasks.get(taskId);
        if (t == null) {
            return ToolResult.fail("未知 task_id：" + taskId + "。当前任务：" + TaskOutputTool.activeList(ctx.session));
        }
        if (t.lost || t.process == null || !t.process.isAlive()) {
            t.status = t.lost ? "lost" : "exited";
            return ToolResult.ok("任务 " + taskId + " 已不在运行（status=" + t.status + "），未执行终止。");
        }
        long children = t.process.descendants().count();
        BashTool.destroyTree(t.process);
        t.status = "stopped";
        return ToolResult.ok("已终止 " + taskId + " 进程树（含 " + children + " 个子进程）。");
    }
}
