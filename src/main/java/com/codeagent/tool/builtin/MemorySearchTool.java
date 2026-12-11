package com.codeagent.tool.builtin;

import com.codeagent.memory.MemoryService;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 记忆正文按需检索：系统提示只注入总览索引，正文用本工具按主题取（Qoder SearchMemory 式）。 */
@Component
public class MemorySearchTool implements Tool {

    private final MemoryService memory;

    public MemorySearchTool(MemoryService memory) {
        this.memory = memory;
    }

    @Override
    public String name() {
        return "MemorySearch";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "按主题检索跨会话记忆正文（用户级+项目级）。系统提示里的记忆总览只有索引，"
                        + "需要某条记忆的完整内容时用本工具；写入用 Remember。",
                Schemas.props(
                        "query", Schemas.prop("string", "主题词，如「模型路由」「验收门禁」"),
                        "max_results", Schemas.prop("integer", "返回条数 1~5，默认 3")),
                List.of("query"));
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        if (!(args.get("query") instanceof String query) || query.isBlank()) {
            return ToolResult.fail("缺少参数 query（string）。示例：{\"query\":\"模型路由\",\"max_results\":3}");
        }
        int max = Math.max(1, Math.min(5, ReadFileTool.intArg(args, "max_results", 3)));
        return ToolResult.ok(memory.search(ctx.session, query, max));
    }
}