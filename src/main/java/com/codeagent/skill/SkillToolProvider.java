package com.codeagent.skill;

import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolProvider;
import com.codeagent.util.Json;
import java.util.concurrent.ConcurrentHashMap;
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

    /** tools/*.json 解析结果按文件缓存：visible()/find() 会在每个工具调用的每个参数上被调用。 */
    private static final Map<String, CachedDef> DEFS = new ConcurrentHashMap<>();

    private record CachedDef(long mtime, long size, Map<String, Object> def) {
    }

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
                    Map<String, Object> def = cachedDef(p);
                    if (def == null) {
                        continue;
                    }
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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cachedDef(Path p) {
        try {
            long mtime = Files.getLastModifiedTime(p).toMillis();
            long size = Files.size(p);
            String key = p.toAbsolutePath().normalize().toString();
            CachedDef c = DEFS.get(key);
            if (c != null && c.mtime() == mtime && c.size() == size) {
                return c.def();
            }
            Object o = Json.read(Files.readString(p));
            if (!(o instanceof Map<?, ?> m)) {
                return null;
            }
            Map<String, Object> def = (Map<String, Object>) m;
            DEFS.put(key, new CachedDef(mtime, size, def));
            return def;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public int order() {
        return 50;
    }
}