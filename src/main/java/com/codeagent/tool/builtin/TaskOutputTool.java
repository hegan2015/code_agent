package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;

/** TaskOutput 工具：读取后台任务的增量输出与运行状态。 */
@Component
public class TaskOutputTool implements Tool {

    private final AppProps props;

    public TaskOutputTool(AppProps props) {
        this.props = props;
    }

    @Override
    public String name() {
        return "TaskOutput";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(), "读取后台任务输出与状态。wait_ms 为有限等待，不会无限阻塞。",
                Schemas.props(
                        "task_id", Schemas.prop("string", "后台任务 id"),
                        "tail_lines", Schemas.prop("integer", "默认 100"),
                        "wait_ms", Schemas.prop("integer", "最多等待多久，默认 0；上限 30000")),
                List.of("task_id"));
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object id = args.get("task_id");
        if (!(id instanceof String taskId)) {
            return ToolResult.fail("缺少参数 task_id（string）。当前任务：" + activeList(ctx.session));
        }
        AgentSession.BackgroundTask t = ctx.session.tasks.get(taskId);
        if (t == null) {
            return ToolResult.fail("未知 task_id：" + taskId + "。当前任务：" + activeList(ctx.session));
        }
        if (t.lost) {
            return ToolResult.ok("status=lost\n该任务在会话中断/重启后失联，进程状态未知（PID 可能已被复用，不会盲杀）。"
                    + "历史输出如下，如需确认副作用请核实现状。\n" + tail(t, ReadFileTool.intArg(args, "tail_lines", 100)));
        }
        long wait = Math.min(30_000L, Math.max(0L, ReadFileTool.intArg(args, "wait_ms", 0)));
        long deadline = System.currentTimeMillis() + wait;
        while ("running".equals(t.status) && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if ("running".equals(t.status)
                && System.currentTimeMillis() - t.startedAt > props.getBackgroundMaxAliveMs()) {
            BashTool.destroyTree(t.process);
            t.status = "stopped";
            return ToolResult.ok("status=stopped\n后台任务超过最长存活时间（" + props.getBackgroundMaxAliveMs()
                    + "ms）已终止进程树。\n" + tail(t, ReadFileTool.intArg(args, "tail_lines", 100)));
        }
        StringBuilder sb = new StringBuilder("status=").append(t.status);
        if (t.exitCode != null) {
            sb.append("\nexit_code=").append(t.exitCode);
        }
        sb.append('\n').append(tail(t, ReadFileTool.intArg(args, "tail_lines", 100)));
        return ToolResult.ok(sb.toString());
    }

    private String tail(AgentSession.BackgroundTask t, int lines) {
        try {
            if (t.logFile == null || !Files.exists(t.logFile)) {
                return "[暂无输出]";
            }
            List<String> all = Files.readAllLines(t.logFile);
            int from = Math.max(0, all.size() - lines);
            String body = String.join("\n", all.subList(from, all.size()));
            if (from > 0) {
                return "[共 " + all.size() + " 行，已显示末 " + lines + " 行，完整输出见 " + t.logFile + "]\n"
                        + BashTool.cap(body);
            }
            return BashTool.cap(body);
        } catch (Exception e) {
            return "[输出读取失败: " + e.getMessage() + "]";
        }
    }

    static String activeList(AgentSession s) {
        if (s.tasks.isEmpty()) {
            return "（无）";
        }
        return s.tasks.values().stream()
                .map(t -> t.taskId + "(" + t.status + ")")
                .reduce((a, b) -> a + ", " + b).orElse("（无）");
    }
}
