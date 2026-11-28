package com.codeagent.tool.builtin;

import com.codeagent.skill.SkillMeta;
import com.codeagent.skill.SkillsLoader;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 技能数超阈值时 L1 只给目录，靠这里检索（详细设计 §6.3）。 */
@Component
public class SearchSkillsTool implements Tool {

    private final SkillsLoader loader;

    public SearchSkillsTool(SkillsLoader loader) {
        this.loader = loader;
    }

    @Override
    public String name() {
        return "SearchSkills";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(), "按关键词检索技能的名称与描述，返回匹配清单。检索不加载正文。",
                Schemas.props("keyword", Schemas.prop("string", "关键词，空格分隔按任一命中")),
                List.of("keyword"));
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        String kw = String.valueOf(args.get("keyword")).toLowerCase();
        List<String> terms = new ArrayList<>(List.of(kw.split("\\s+")));
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (SkillMeta m : loader.scan(ctx.session).values()) {
            String hay = (m.name() + " " + m.description()).toLowerCase();
            boolean hit = terms.stream().anyMatch(t -> !t.isBlank() && hay.contains(t));
            if (hit) {
                sb.append(m.l1()).append("（").append(m.scope()).append("）\n");
                n++;
            }
        }
        if (n == 0) {
            return ToolResult.ok("无匹配技能。关键词：" + kw + "。可用 ReloadSkills 看全量清单。");
        }
        return ToolResult.ok("匹配 " + n + " 个：\n" + sb);
    }
}