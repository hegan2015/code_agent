package com.codeagent.web;

import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionManager;
import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.context.CostAccountant;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.llm.ModelRouter;
import com.codeagent.skill.SkillMeta;
import com.codeagent.skill.SkillsLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 全局设置、模型目录与用户级技能管理。 */
@RestController
@RequestMapping("/api")
public class SettingsController {

    private static final Logger log = LoggerFactory.getLogger(SettingsController.class);

    private final SessionManager sessions;
    private final SkillsLoader skills;
    private final SettingsStore settings;
    private final ModelCatalog models;
    private final AppProps props;
    private final CostAccountant accountant;
    private final ModelRouter router;

    public SettingsController(SessionManager sessions, SkillsLoader skills, SettingsStore settings,
                              ModelCatalog models, AppProps props, CostAccountant accountant, ModelRouter router) {
        this.sessions = sessions;
        this.skills = skills;
        this.settings = settings;
        this.models = models;
        this.props = props;
        this.accountant = accountant;
        this.router = router;
    }

    /** 全局设置（用户级 + 项目级 + 合并视图），供压缩/索引/MCP 等配置界面读取。 */
    @GetMapping("/settings")
    public Map<String, Object> globalSettings() {
        Path ws = Path.of(props.getWorkspace());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user", settings.read(settings.userSettings()));
        out.put("project", settings.read(settings.projectSettings(ws)));
        out.put("merged", settings.merged(ws));
        return out;
    }

    /** 写用户级设置段：仅开放 compact / index / embedding，其余段走各自专用端点。 */
    @PostMapping("/settings")
    @SuppressWarnings("unchecked")
    public Map<String, Object> updateGlobalSettings(@RequestBody Map<String, Object> body) {
        for (Map.Entry<String, Object> e : body.entrySet()) {
            if (!List.of("compact", "index", "embedding", "reasoning").contains(e.getKey())) {
                throw new IllegalArgumentException("不可经此端点写入设置段：" + e.getKey());
            }
            if (!(e.getValue() instanceof Map<?, ?>)) {
                throw new IllegalArgumentException("设置段 " + e.getKey() + " 必须是对象");
            }
            Map<String, Object> sec = (Map<String, Object>) e.getValue();
            if ("compact".equals(e.getKey())) {
                validateCompact(sec);
            }
            if ("index".equals(e.getKey()) && sec.get("embedder") instanceof String em
                    && !List.of("auto", "local", "remote").contains(em)) {
                throw new IllegalArgumentException("index.embedder 须为 auto/local/remote");
            }
            if ("embedding".equals(e.getKey()) && sec.get("base_url") instanceof String u
                    && !u.isBlank() && !u.matches("https?://.+")) {
                throw new IllegalArgumentException("embedding.base_url 须为 http(s) 地址");
            }
            settings.updateUserSection(e.getKey(), sec);
        }
        return globalSettings();
    }

    private void validateCompact(Map<String, Object> sec) {
        if (sec.containsKey("enabled") && !(sec.get("enabled") instanceof Boolean)
                && !String.valueOf(sec.get("enabled")).matches("true|false")) {
            throw new IllegalArgumentException("compact.enabled 须为布尔");
        }
        if (sec.containsKey("adaptive") && !(sec.get("adaptive") instanceof Boolean)
                && !String.valueOf(sec.get("adaptive")).matches("true|false")) {
            throw new IllegalArgumentException("compact.adaptive 须为布尔");
        }
        Double ev = ratioOrNull(sec.get("evict_ratio"), "evict_ratio");
        Double su = ratioOrNull(sec.get("summary_ratio"), "summary_ratio");
        if (ev != null && su != null && ev >= su) {
            throw new IllegalArgumentException("compact.evict_ratio 须小于 summary_ratio");
        }
    }

    private Double ratioOrNull(Object o, String key) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n && n.doubleValue() >= 0.5 && n.doubleValue() <= 0.95) {
            return n.doubleValue();
        }
        throw new IllegalArgumentException("compact." + key + " 须为 0.5..0.95 的数值");
    }

    @GetMapping("/skills")
    public Map<String, Object> skillCatalog(@RequestParam(value = "session_id", required = false) String id) {
        AgentSession s = sessionOrNull(id);
        Map<String, SkillMeta> all = s != null ? skills.scan(s) : skills.scanUser();
        List<Map<String, Object>> out = new ArrayList<>();
        for (SkillMeta m : all.values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", m.name());
            row.put("description", m.description());
            row.put("scope", m.scope());
            row.put("loaded", s != null && s.loadedSkills.contains(m.name()));
            row.put("allowed_tools", m.allowedTools());
            row.put("provides_tools", m.providesTools());
            row.put("resources", m.resources());
            out.add(row);
        }
        return Map.of("skills", out, "resident", s != null ? skills.l1(s) : "");
    }

    @GetMapping("/skills/{name}")
    public Map<String, Object> skillDetail(@PathVariable String name,
            @RequestParam(value = "session_id", required = false) String id) {
        AgentSession s = sessionOrNull(id);
        SkillMeta m = (s != null ? skills.scan(s) : skills.scanUser()).get(name);
        if (m == null) {
            throw new IllegalArgumentException("技能不存在：" + name);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", m.name());
        out.put("description", m.description());
        out.put("scope", m.scope());
        out.put("body", m.body());
        out.put("allowed_tools", m.allowedTools());
        out.put("provides_tools", m.providesTools());
        out.put("resources", m.resources());
        return out;
    }

    /** 界面化新增/编辑用户级技能：写 ~/.codeagent/skills/<name>/SKILL.md。 */
    @PostMapping("/skills")
    public Map<String, Object> upsertSkill(@RequestBody Map<String, Object> body) {
        SkillMeta m = skills.saveUserSkill(str(body.get("name")), str(body.get("description")), str(body.get("body")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", m.name());
        out.put("description", m.description());
        out.put("scope", m.scope());
        out.put("note", "已写入用户级 skills 并热加载；本轮已加载的旧正文在新会话或重新加载后生效");
        return out;
    }

    @DeleteMapping("/skills/{name}")
    public Map<String, Object> deleteSkill(@PathVariable String name) {
        if (!skills.deleteUserSkill(name)) {
            throw new IllegalArgumentException("用户级技能不存在：" + name + "（项目级技能请在项目 .codeagent/skills 中管理）");
        }
        return Map.of("deleted", name);
    }

    private AgentSession sessionOrNull(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        try {
            return sessions.get(id);
        } catch (IllegalArgumentException e) {
            log.debug("session lookup fail session={} msg={}", id, e.getMessage());
            return null;
        }
    }

    @GetMapping("/models")
    public Map<String, Object> modelList(@RequestParam(value = "session_id", required = false) String id) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("models", models.describe());
        out.put("key_dir", models.keyDir().toString());
        out.put("note", "Key 只从 " + models.keyDir() + "/<name>.key 或环境变量读取，仓库内不存任何凭据");
        out.put("auto", autoRouting(id));
        return out;
    }

    /** auto 路由透明化：强模型、默认模型，以及（有会话时）按当前实测成本算出的选择与降档判断。 */
    private Map<String, Object> autoRouting(String sessionId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("strong", models.strongModel());
        m.put("default", models.strongDefault());
        AgentSession s = null;
        if (sessionId != null && !sessionId.isBlank()) {
            try {
                s = sessions.get(sessionId);
            } catch (Exception e) {
                log.debug("session lookup fail session={} msg={}", sessionId, e.getMessage());
            }
        }
        if (s == null) {
            m.put("note", "传 session_id 可看按当前会话实测成本算出的实际候选与降档判断");
            return m;
        }
        m.put("spent", accountant.gateAmount(s));
        m.put("work", decisionMap(router.route(s, 0, Set.of())));
        m.put("plan", decisionMap(router.routeStrong(s, 0, Set.of())));
        m.put("light", decisionMap(router.routeLight(s, 0, Set.of())));
        return m;
    }

    private static Map<String, Object> decisionMap(ModelRouter.Decision d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("model", d.model());
        m.put("reason", d.reason());
        m.put("fallbacks", d.fallbacks());
        return m;
    }

    /** 新增/更新自定义模型。只收连接配置，不收密钥本身。 */
    @PostMapping("/models")
    public Map<String, Object> upsertModel(@RequestBody Map<String, Object> body) {
        Map<String, Object> m = models.upsert(body);
        return Map.of("model", m, "models", models.describe());
    }

    @DeleteMapping("/models/{name}")
    public Map<String, Object> deleteModel(@PathVariable String name) {
        models.delete(name);
        return Map.of("deleted", name, "models", models.describe());
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
