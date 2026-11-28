package com.codeagent.skill;

import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolProvider;
import com.codeagent.util.Json;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 只有 LoadSkill 成功的技能才注册工具——渐进披露延伸到工具层（§6.6）。 */
@Component
public class SkillToolProvider implements ToolProvider {

    private final SkillsLoader loader;

    public SkillToolProvider(SkillsLoader loader) {
        this.loader = loader;
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<Tool> tools(ToolContext ctx) {
        List<Tool> out = new ArrayList<>();
        if (ctx == null || ctx.session.loadedSkills.isEmpty()) {
            return out;
        }
        Map<String, SkillMeta> all = loader.scan(ctx.session);
        for (String name : ctx.session.loadedSkills) {
            SkillMeta meta = all.get(name);
            if (meta == null || !meta.providesTools()) {
                continue;
            }
            Path toolsDir = meta.dir().resolve("tools");
            try (var st = Files.list(toolsDir)) {
                for (Path p : st.filter(x -> x.toString().endsWith(".json")).toList()) {
                    Object o = Json.read(Files.readString(p));
                    if (!(o instanceof Map<?, ?> m)) {
                        continue;
                    }
                    Map<String, Object> def = (Map<String, Object>) m;
                    String toolName = String.valueOf(def.get("name"));
                    if (List.of("Agent", "TeamMessage", "SubAgent").contains(toolName)) {
                        continue;
                    }
                    out.add(new SkillScriptTool(name, def, meta.dir(), meta.scope()));
                }
            } catch (Exception ignored) {
                // 单个技能工具定义损坏不影响其他工具
            }
        }
        return out;
    }

    @Override
    public int order() {
        return 50;
    }
}