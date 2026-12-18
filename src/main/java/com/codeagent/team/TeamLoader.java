package com.codeagent.team;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolRegistry;
import com.codeagent.util.Json;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 团队定义加载与校验（详细设计 §12.2）。校验失败一律拒绝加载，不静默降级。 */
@Component
public class TeamLoader {

    private static final List<String> LEAD_FORBIDDEN = List.of("WriteFile", "EditFile", "Bash");
    /**
     * 团队金额硬闸默认正值（元）：缺省 -1 等于无闸，团队烧钱没有底线。
     * 先用常量兜底，后续可配置化到 AppProps（配置文件不在本批改动范围）。
     */
    private static final java.math.BigDecimal DEFAULT_TOTAL_COST_BUDGET = new java.math.BigDecimal("5.0");

    private final AppProps props;
    private final ToolRegistry registry;
    private final ModelCatalog models;

    public TeamLoader(AppProps props, ToolRegistry registry, ModelCatalog models) {
        this.props = props;
        this.registry = registry;
        this.models = models;
    }

    public record Member(String name, String rolePrompt, List<String> tools, List<String> owns, String model) {
    }

    public record Limits(int maxMembers, int maxMessagesPerMember, long totalTokenBudget,
                         java.math.BigDecimal totalCostBudget, long totalWallClockMinutes) {
    }

    public record Team(String name, String lead, List<Member> members, Limits limits, List<String> warnings) {
    }

    public record Loaded(Team team, String error) {
    }

    public Path dir(AgentSession s) {
        return s.workspace.resolve(".codeagent/teams");
    }

    public List<String> names(AgentSession s) {
        List<String> out = new ArrayList<>();
        Path d = dir(s);
        if (!Files.isDirectory(d)) {
            return out;
        }
        try (var st = Files.list(d)) {
            st.filter(x -> x.toString().endsWith(".json"))
                    .forEach(p -> out.add(p.getFileName().toString().replaceFirst("\\.json$", "")));
        } catch (Exception ignored) {
            return out;
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public Loaded load(AgentSession s, String name, ToolContext ctx) {
        Path f = dir(s).resolve(name + ".json");
        if (!Files.isRegularFile(f)) {
            return new Loaded(null, "团队定义不存在：" + f + "。已定义：" + names(s));
        }
        Map<String, Object> root;
        try {
            root = Json.readMap(Files.readString(f));
        } catch (Exception e) {
            return new Loaded(null, "团队定义解析失败：" + e.getMessage());
        }
        List<String> warnings = new ArrayList<>();
        if (!name.equals(root.get("name"))) {
            return new Loaded(null, "团队 name 与文件名不一致：" + root.get("name") + " vs " + name);
        }
        if (!(root.get("members") instanceof List<?> rawMembers) || rawMembers.isEmpty()) {
            return new Loaded(null, "团队缺 members");
        }
        List<String> sessionTools = new ArrayList<>(
                registry.visible(ctx).stream().map(Tool::name).toList());
        sessionTools.addAll(TeamToolProvider.TEAM_SCOPED);
        List<Member> members = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        for (Object o : rawMembers) {
            if (!(o instanceof Map<?, ?> mm)) {
                return new Loaded(null, "members 元素不是对象");
            }
            Map<String, Object> m = (Map<String, Object>) mm;
            String mn = String.valueOf(m.get("name"));
            String role = m.get("role_prompt") instanceof String r ? r : null;
            if (mn.isBlank() || "null".equals(mn) || role == null || role.isBlank()) {
                return new Loaded(null, "成员缺 name 或 role_prompt：" + m);
            }
            if (seen.contains(mn)) {
                return new Loaded(null, "成员重名：" + mn + "（消息总线按 name 投递，重名会串消息）");
            }
            seen.add(mn);
            if (!(m.get("tools") instanceof List<?> tl) || tl.isEmpty()) {
                return new Loaded(null, "成员 " + mn + " 缺 tools");
            }
            List<String> tools = new ArrayList<>();
            for (Object t : tl) {
                String tn = String.valueOf(t);
                if (!sessionTools.contains(tn)) {
                    return new Loaded(null, "成员 " + mn + " 声明了会话没有的工具 " + tn
                            + "，拒绝加载（只能收窄不能提权）。当前会话工具：" + sessionTools);
                }
                tools.add(tn);
            }
            List<String> owns = new ArrayList<>();
            if (m.get("owns") instanceof List<?> ol) {
                for (Object g : ol) {
                    owns.add(String.valueOf(g));
                }
            }
            String model = m.get("model") instanceof String mo && !"default".equals(mo) ? mo : "default";
            if (!"default".equals(model) && !models.names().contains(model)) {
                return new Loaded(null, "成员 " + mn + " 的模型不在目录内：" + model + "。可用：" + models.names());
            }
            members.add(new Member(mn, role, tools, owns, model));
        }
        String lead = root.get("lead") instanceof String l ? l : null;
        if (lead == null || !seen.contains(lead)) {
            return new Loaded(null, "lead 指向不存在的成员：" + lead + "，拒绝加载（不静默选第一个）。members=" + seen);
        }
        List<Member> adjusted = new ArrayList<>();
        for (Member m : members) {
            if (m.name().equals(lead)) {
                List<String> kept = new ArrayList<>(m.tools());
                List<String> removed = new ArrayList<>();
                for (String bad : LEAD_FORBIDDEN) {
                    if (kept.remove(bad)) {
                        removed.add(bad);
                    }
                }
                if (!removed.isEmpty()) {
                    warnings.add("lead " + lead + " 声明了写工具 " + removed + "，已在加载期剔除（否则团队退化成单 Agent）");
                }
                adjusted.add(new Member(m.name(), m.rolePrompt(), kept, m.owns(), m.model()));
            } else {
                adjusted.add(m);
            }
        }
        Map<String, Object> lim = root.get("limits") instanceof Map<?, ?> lm
                ? (Map<String, Object>) lm : Map.of();
        int maxMembers = intOf(lim.get("max_members"), 5);
        if (maxMembers > 5) {
            warnings.add("limits.max_members=" + maxMembers + " 超上限，已截断为 5（不放宽）");
            maxMembers = 5;
        }
        if (adjusted.size() > maxMembers) {
            warnings.add("成员数 " + adjusted.size() + " 超 max_members=" + maxMembers + "，已截断");
            adjusted = new ArrayList<>(adjusted.subList(0, maxMembers));
            if (adjusted.stream().noneMatch(m -> m.name().equals(lead))) {
                return new Loaded(null, "截断后 lead 不在成员列表内，拒绝加载");
            }
        }
        Limits limits = new Limits(maxMembers, intOf(lim.get("max_messages_per_member"), 50),
                longOf(lim.get("total_token_budget"), 400_000L),
                costBudgetOf(lim.get("total_cost_budget"), DEFAULT_TOTAL_COST_BUDGET),
                longOf(lim.get("total_wall_clock_minutes"), -1));
        return new Loaded(new Team(name, lead, adjusted, limits, warnings), null);
    }

    private int intOf(Object o, int def) {
        return o instanceof Number n ? n.intValue() : def;
    }

    private long longOf(Object o, long def) {
        return o instanceof Number n ? n.longValue() : def;
    }

    private java.math.BigDecimal costBudgetOf(Object o, java.math.BigDecimal def) {
        java.math.BigDecimal v = com.codeagent.util.Money.of(o);
        return v == null ? def : v;
    }
}