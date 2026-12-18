package com.codeagent.tool.builtin;

import com.codeagent.skill.SkillMeta;
import com.codeagent.skill.SkillsLoader;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import java.util.List;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 重扫技能目录。放入新技能后不必重启（详细设计 §6.4）。 */
@Component
public class ReloadSkillsTool implements Tool {

    private final SkillsLoader loader;

    public ReloadSkillsTool(SkillsLoader loader) {
        this.loader = loader;
    }

    @Override
    public String name() {
        return "ReloadSkills";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(), "重新扫描用户级与项目级技能目录，返回最新清单与校验结果。",
                Schemas.props(), List.of());
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Map<String, SkillMeta> all = loader.scan(ctx.session);
        StringBuilder sb = new StringBuilder("技能目录：\n- 用户级 " + loader.userDir()
                + "\n- 项目级 " + loader.projectDir(ctx.session) + "\n共 " + all.size() + " 个\n");
        for (SkillMeta m : all.values()) {
            String invalid = loader.validate(m);
            sb.append("- ").append(m.name()).append("（").append(m.scope()).append("）")
                    .append(m.description());
            if (m.providesTools()) {
                sb.append(" [自带工具]");
            }
            if (ctx.session.loadedSkills.contains(m.name())) {
                sb.append(" [已加载]");
            }
            if (invalid != null) {
                sb.append(" [非法：").append(invalid).append(']');
            }
            sb.append('\n');
        }
        return ToolResult.ok(sb.toString());
    }
}