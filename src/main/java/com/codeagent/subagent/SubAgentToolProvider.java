package com.codeagent.subagent;

import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolProvider;
import com.codeagent.tool.ToolResult;
import com.codeagent.util.Json;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 派发工具。作为 provider 注册，AgentLoop 零改动（红线 1）。 */
@Component
public class SubAgentToolProvider implements ToolProvider {

    private final SubAgentRunner runner;

    public SubAgentToolProvider(SubAgentRunner runner) {
        this.runner = runner;
    }

    @Override
    public List<Tool> tools(ToolContext ctx) {
        return List.of(new AgentTool(), new SubAgentResultTool());
    }

    @Override
    public int order() {
        return 70;
    }

    private final class AgentTool implements Tool {
        @Override
        public String name() {
            return "Agent";
        }

        @Override
        public Map<String, Object> spec() {
            return Schemas.spec(name(),
                    "把任务派给独立子 Agent。子 Agent 看不到本会话历史，prompt 必须自包含："
                            + "目标、为什么做、已知结论或已排除项、涉及文件路径与行号、期望产出格式。"
                            + "含糊的 prompt 必然产出浅层结果。"
                            + "类型：explore(只读定位) / verify(运行时验证，可写 ScratchRun 探针) / plan(方案) / general-purpose(可写执行)。",
                    Schemas.props(
                            "description", Schemas.prop("string", "3-5 词任务简述"),
                            "prompt", Schemas.prop("string", "完整自包含任务说明"),
                            "subagent_type", Schemas.prop("string",
                                    "explore | verify | plan | general-purpose | 自定义类型名"),
                            "isolation", Schemas.prop("string", "default | worktree"),
                            "model", Schemas.prop("string",
                                    "可选。指定子 Agent 模型名；不传时跟随父层本轮实际模型"
                                            + "（父为 auto 时取本轮已选模型，未跑过则取默认强模型）"),
                            "run_in_background", Schemas.prop("boolean", "默认 true；仅当下一步完全依赖该结果才用 false")),
                    List.of("description", "prompt"));
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public long timeoutMs() {
            return 1_800_000;
        }

        @Override
        public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
            boolean background = !Boolean.FALSE.equals(args.get("run_in_background"))
                    && !"false".equals(String.valueOf(args.get("run_in_background")));
            SubAgentRunner.Dispatch d = runner.dispatch(ctx.session,
                    String.valueOf(args.get("description")), String.valueOf(args.get("prompt")),
                    args.get("subagent_type") == null ? null : String.valueOf(args.get("subagent_type")),
                    args.get("isolation") == null ? "default" : String.valueOf(args.get("isolation")),
                    background,
                    args.get("model") == null ? null : String.valueOf(args.get("model")));
            if (d.error() != null) {
                return ToolResult.fail(d.error());
            }
            return ToolResult.ok(Json.write(d.immediate()));
        }
    }

    private final class SubAgentResultTool implements Tool {
        @Override
        public String name() {
            return "SubAgentResult";
        }

        @Override
        public Map<String, Object> spec() {
            return Schemas.spec(name(), "按 task_id 取已完成的子任务摘要。仅在收到 subagent_done 后使用，不要轮询。",
                    Schemas.props("task_id", Schemas.prop("string", "子任务 id")), List.of("task_id"));
        }

        @Override
        public boolean readOnly() {
            return true;
        }

        @Override
        public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
            String id = String.valueOf(args.get("task_id"));
            Map<String, Object> s = runner.summary(id);
            return s == null ? ToolResult.fail("尚无该子任务摘要：" + id + "。未完成时不要轮询，等 subagent_done 通知。")
                    : ToolResult.ok(Json.write(s));
        }
    }
}