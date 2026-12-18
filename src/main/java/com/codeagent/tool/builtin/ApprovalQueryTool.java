package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** ApprovalQuery 工具：查询本会话挂起或已处理的审批请求状态。 */
@Component
public class ApprovalQueryTool implements Tool {

    @Override
    public String name() {
        return "ApprovalQuery";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "查询审批状态。用于区分「等待用户审批」与「真的卡死」——两者现象相同但处置不同。",
                Schemas.props("request_id", Schemas.prop("string", "省略则列出本会话全部挂起项")), List.of());
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        String rid = args.get("request_id") instanceof String s ? s : null;
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (AgentSession.ApprovalRequest r : ctx.session.approvals.values()) {
            if (rid != null && !rid.equals(r.requestId)) {
                continue;
            }
            sb.append("request_id=").append(r.requestId)
                    .append(" tool=").append(r.tool)
                    .append(" args=").append(r.args)
                    .append(" reason=").append(r.reason)
                    .append(" requested_at=").append(r.requestedAt)
                    .append(" expires_at=").append(r.expiresAt)
                    .append(" status=").append(r.status).append('\n');
            n++;
        }
        if (n == 0) {
            return ToolResult.ok(rid == null ? "本会话无审批记录。" : "无此审批记录：" + rid);
        }
        return ToolResult.ok(sb.toString());
    }
}
