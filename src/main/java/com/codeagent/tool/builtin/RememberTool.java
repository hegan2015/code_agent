package com.codeagent.tool.builtin;

import com.codeagent.memory.MemoryService;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** Remember 工具：把会话中确认的用户偏好、规则或事实写入长期记忆。 */
@Component
public class RememberTool implements Tool {

    private final MemoryService memory;

    public RememberTool(MemoryService memory) {
        this.memory = memory;
    }

    @Override
    public String name() {
        return "Remember";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(), "写入跨会话记忆。只记用户偏好、项目决策等跨会话有用的信息，不记本会话进度（那是 TodoList）。",
                Schemas.props(
                        "scope", Schemas.prop("string", "user | project"),
                        "type", Schemas.prop("string", "user | feedback | project | reference"),
                        "title", Schemas.prop("string", "条目标题"),
                        "body", Schemas.prop("string", "正文，须含理由")),
                List.of("scope", "type", "title", "body"));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        String scope = String.valueOf(args.get("scope"));
        String type = String.valueOf(args.get("type"));
        if (!List.of("user", "project").contains(scope)) {
            return ToolResult.fail("scope 取值非法：" + scope + "，只能 user / project。");
        }
        if (!List.of("user", "feedback", "project", "reference").contains(type)) {
            return ToolResult.fail("type 取值非法：" + type + "，只能 user / feedback / project / reference。");
        }
        try {
            String file = memory.remember(ctx.session, scope, type,
                    String.valueOf(args.get("title")), String.valueOf(args.get("body")));
            return ToolResult.ok("已写入记忆：" + file);
        } catch (Exception e) {
            return ToolResult.fail("记忆写入失败：" + e.getMessage());
        }
    }
}
