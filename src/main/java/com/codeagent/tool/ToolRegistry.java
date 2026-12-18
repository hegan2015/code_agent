package com.codeagent.tool;

import com.codeagent.agent.AgentSession;
import com.codeagent.permission.PermissionMode;
import java.util.LinkedHashSet;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 工具注册表。聚合全部 ToolProvider，按会话过滤。
 * 新增工具/技能/MCP 不改 AgentLoop（红线 1）。
 */
@Component
public class ToolRegistry {

    /** 子 Agent 类型的工具集，必须是父集的子集（详细设计 §10.2）。 */
    public static final Map<String, Set<String>> SUBAGENT_TOOLSETS = Map.of(
            "explore", Set.of("ReadFile", "Glob", "Grep", "SymbolSearch", "ModuleMap", "CodeIntel"),
            "plan", Set.of("ReadFile", "Glob", "Grep", "SymbolSearch", "ModuleMap", "CodeIntel", "TodoList"),
            "verify", Set.of("ReadFile", "Glob", "Grep", "SymbolSearch", "ModuleMap", "CodeIntel", "ScratchRun"),
            "general-purpose", Set.of());

    /** 收窄永不摘掉的元工具，否则会话会把自己锁死。 */
    private static final Set<String> META_TOOLS = Set.of(
            "LoadSkill", "ReadSkillResource", "ReloadSkills", "SearchSkills", "ApprovalQuery",
            "RecordAssumption", "VerifyItem", "AskUserQuestion", "TurnPlan");

    /**
     * 只读/计划模式下不出现在 schema 里的工具：写工具本就无法落盘；Bash 权限链会拒绝，
     * 留在 schema 里只会诱导模型拿它代替检索（评测里便宜模型因此浪费整轮）。
     */
    private static final Set<String> READONLY_HIDDEN = Set.of(
            "WriteFile", "EditFile", "RenameSymbol", "VerifyItem", "Bash", "ScratchRun");

    private final ObjectProvider<ToolProvider> providerSource;
    private volatile List<ToolProvider> cached;

    public ToolRegistry(ObjectProvider<ToolProvider> providerSource) {
        this.providerSource = providerSource;
    }

    /** 懒解析：provider 可以反向依赖注册表（技能/子 Agent/团队都需要），启动期不成环。 */
    private List<ToolProvider> providers() {
        List<ToolProvider> local = cached;
        if (local != null) {
            return local;
        }
        synchronized (this) {
            if (cached == null) {
                List<ToolProvider> sorted = providerSource.orderedStream()
                        .sorted(Comparator.comparingInt(ToolProvider::order))
                        .toList();
                Map<String, String> seen = new LinkedHashMap<>();
                for (ToolProvider p : sorted) {
                    if (!(p instanceof BuiltinToolProvider)) {
                        continue;
                    }
                    for (Tool t : p.tools(null)) {
                        String prev = seen.putIfAbsent(t.name(), p.getClass().getSimpleName());
                        if (prev != null) {
                            throw new IllegalStateException("工具命名冲突：" + t.name() + " 同时由 " + prev + " 与 "
                                    + p.getClass().getSimpleName() + " 提供");
                        }
                    }
                }
                cached = sorted;
            }
            return cached;
        }
    }

    public List<Tool> visible(ToolContext ctx) {
        Map<String, Tool> out = new LinkedHashMap<>();
        for (ToolProvider p : providers()) {
            for (Tool t : p.tools(ctx)) {
                out.putIfAbsent(t.name(), t);
            }
        }
        AgentSession s = ctx == null ? null : ctx.session;
        if (s != null && s.subagentType != null) {
            Set<String> allowed = SUBAGENT_TOOLSETS.get(s.subagentType);
            if (allowed == null) {
                throw new IllegalArgumentException("未知 subagent_type：" + s.subagentType
                        + "，可选 " + SUBAGENT_TOOLSETS.keySet());
            }
            if (!allowed.isEmpty()) {
                out.keySet().retainAll(allowed);
            }
        }
        if (s != null) {
            // 子 Agent 够不到用户，提问只会把父会话卡死：一律不给
            if (s.subagentType != null) {
                out.remove("AskUserQuestion");
            }
            if (s.mode == PermissionMode.READ_ONLY
                    || s.mode == PermissionMode.PLAN) {
                out.keySet().removeAll(READONLY_HIDDEN);
            }
            Set<String> narrow = narrowing(s);
            if (narrow != null) {
                out.keySet().removeIf(n -> !narrow.contains(n) && !META_TOOLS.contains(n));
            }
        }
        // 工具顺序确定化：按名字排序，保证同一会话每轮的 schema 前缀逐字节一致，利于提示缓存命中
        List<Tool> ordered = new ArrayList<>(out.values());
        ordered.sort(Comparator.comparing(Tool::name));
        return ordered;
    }

    /** 技能/命令的 allowed-tools 只收窄不供给；多份声明取交集（保守）。 */
    @SuppressWarnings("unchecked")
    private Set<String> narrowing(AgentSession s) {
        Object o = s.extra.get("tool_narrowing");
        if (!(o instanceof List<?> list) || list.isEmpty()) {
            return null;
        }
        Set<String> acc = null;
        for (Object item : list) {
            if (!(item instanceof List<?> one) || one.isEmpty()) {
                continue;
            }
            Set<String> cur = new LinkedHashSet<>();
            for (Object n : one) {
                cur.add(String.valueOf(n));
            }
            if (acc == null) {
                acc = cur;
            } else {
                acc.retainAll(cur);
            }
        }
        return acc;
    }

    public Tool find(ToolContext ctx, String name) {
        for (Tool t : visible(ctx)) {
            if (t.name().equals(name)) {
                return t;
            }
        }
        return null;
    }

    public List<Map<String, Object>> schemas(ToolContext ctx) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Tool t : visible(ctx)) {
            out.add(t.spec());
        }
        return out;
    }
}