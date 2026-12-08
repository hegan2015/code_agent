package com.codeagent.tool.builtin;

import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 记录一个「自行拍板」的假设。用于把本该反问用户的小决策显式化：
 * 记下来、继续推进，用户看到后可纠正，不必打断流程。
 */
@Component
public class RecordAssumptionTool implements Tool {

    @Override
    public String name() {
        return "RecordAssumption";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "记录一个自行决定的默认假设（例如「未指定端口，沿用 8104」）。"
                        + "信息不足但可以合理默认定夺时，先记录假设再继续执行，不要停下来反问。"
                        + "涉及不可逆/对外影响/安全边界时不许假设，必须询问或停下。",
                Schemas.props(
                        "text", Schemas.prop("string", "假设内容，一句话，写清默认值"),
                        "basis", Schemas.prop("string", "依据：来自代码/配置/惯例/上下文的事实")),
                List.of("text"));
    }

    /** 只写会话假设台账，不触达工作区；计划/只读模式下也应可用。 */
    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object t = args.get("text");
        if (!(t instanceof String text) || text.isBlank()) {
            return ToolResult.fail("缺少参数 text（string），请写清假设内容。");
        }
        Assumptions.record(ctx, text, args.get("basis") instanceof String b ? b : "");
        return ToolResult.ok("已记录假设：" + text.trim() + "。继续推进；用户纠正后再调整。");
    }
}
