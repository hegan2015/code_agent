package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentSession;
import com.codeagent.agent.TurnPlan;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型自述本轮计划：goal / kind / evidence_plan / write_needed。
 * 宿主用它决定工具预算与收口口径，替代按关键词猜意图；计划变化可重新调用。
 */
@Component
public class TurnPlanTool implements Tool {

    @Override
    public String name() {
        return "TurnPlan";
    }

    @Override
    public Map<String, Object> spec() {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("type", "array");
        evidence.put("description", "打算用什么证据闭环：读哪些文件、跑什么命令/探针、测哪些谓词");
        evidence.put("items", Map.of("type", "string"));
        return Schemas.spec(name(),
                "声明本轮计划。每个用户轮次开始时调用一次；发现计划不成立或目标变化时重新调用修订。"
                        + "kind 含义：LOCATE=定位在哪；QUESTION=解释/事实问答/「有没有/是否」；"
                        + "VERIFY=用户明确要求验证某行为或改动是否生效（接受跑测试/探针）；"
                        + "ANALYZE=方案/评估；EDIT=要改代码；COMMIT=提交推送；REPORT=汇报进度；OTHER=其余。"
                        + "QUESTION 用能直接定性的现有证据回答并标注证据档即可收口；"
                        + "只有结论取决于运行时值/分支，或用户要求 VERIFY 时，evidence_plan 才安排运行时测量。",
                Schemas.props(
                        "kind", Schemas.prop("string",
                                "LOCATE | QUESTION | VERIFY | ANALYZE | EDIT | COMMIT | REPORT | OTHER"),
                        "goal", Schemas.prop("string", "用户真正要判定的问题（一句话）"),
                        "evidence_plan", evidence,
                        "write_needed", Schemas.prop("boolean", "本轮是否需要改文件；只读回答填 false")),
                List.of("kind", "goal"));
    }

    /** 只写会话元数据，不触达工作区。 */
    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    @SuppressWarnings("unchecked")
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object rawKind = args.get("kind");
        if (!(rawKind instanceof String kindText) || kindText.isBlank()) {
            return ToolResult.fail("缺少参数 kind（string）。可选：LOCATE/QUESTION/VERIFY/ANALYZE/EDIT/COMMIT/REPORT/OTHER。");
        }
        TurnPlan.Kind kind = TurnPlan.parse(kindText);
        if (!kind.name().equalsIgnoreCase(kindText.strip())) {
            return ToolResult.fail("未知 kind：" + kindText
                    + "。可选：LOCATE/QUESTION/VERIFY/ANALYZE/EDIT/COMMIT/REPORT/OTHER。");
        }
        String goal = args.get("goal") instanceof String g ? g : "";
        List<String> evidence = new ArrayList<>();
        if (args.get("evidence_plan") instanceof List<?> list) {
            for (Object o : list) {
                if (o != null && !String.valueOf(o).isBlank()) {
                    evidence.add(String.valueOf(o));
                }
            }
        }
        boolean writeNeeded = ReadFileTool.boolArg(args, "write_needed", false);

        AgentSession s = ctx.session;
        TurnPlan.Kind latch = TurnPlan.parse(String.valueOf(s.extra.get(TurnPlan.LATCH)));
        if (latch == TurnPlan.Kind.COMMIT || latch == TurnPlan.Kind.REPORT) {
            if (kind != latch) {
                return ToolResult.ok("本轮由宿主锁定为 " + TurnPlan.label(latch)
                        + "（显式收尾指令），忽略计划变更；按" + TurnPlan.label(latch) + "收口。");
            }
        }

        TurnPlan.declare(s, kind, goal, evidence, writeNeeded);
        s.extra.put("turn_intent", kind.name());
        s.reportOnlyTurn = TurnPlan.reportOnly(kind);
        s.turnToolBudget = TurnPlan.budget(kind);

        StringBuilder out = new StringBuilder();
        out.append("已声明本轮计划：kind=").append(kind.name())
                .append("（").append(TurnPlan.label(kind)).append("）");
        out.append("\ngoal：").append(goal.isBlank() ? "（未填）" : goal.strip());
        out.append("\nevidence_plan：").append(evidence.isEmpty() ? "（未填）" : String.join("；", evidence));
        out.append("\nwrite_needed：").append(writeNeeded);
        out.append("\n工具预算：").append(s.turnToolBudget < 0 ? "不限" : s.turnToolBudget);
        if (kind == TurnPlan.Kind.VERIFY || kind == TurnPlan.Kind.QUESTION) {
            out.append("\n提醒：行为类结论必须给运行时证据；可测的问题不要留成「请用户确认」。");
        }
        return ToolResult.ok(out.toString());
    }
}
