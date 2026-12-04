package com.codeagent.permission;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 五层纵深防御（详细设计 §3.3）。deny > ask > allow，且 allow 不短路。
 */
@Component
public class PermissionChain {

    private static final String[] SENSITIVE_GLOBS = {"**/.git/**", "**/.ssh/**", "**/.env", "**/*.pem", "**/id_rsa"};
    private static final String[] PATH_ARGS = {"path", "file_path", "cwd", "notebook_path"};
    private static final String[] WRITE_PATH_ARGS = {"path", "file_path", "notebook_path"};

    private final com.codeagent.team.TeamOwnership ownership;

    public PermissionChain(com.codeagent.team.TeamOwnership ownership) {
        this.ownership = ownership;
    }

    private PermissionDecision ownership(AgentSession s, ToolContext ctx, Path resolved, String raw) {
        String member = s.memberName == null ? "unknown" : s.memberName;
        if (ownership.owns(s.teamId, member, resolved, ctx.workspaceRoot)) {
            return null;
        }
        String owner = ownership.ownerOf(s.teamId, resolved, ctx.workspaceRoot);
        return PermissionDecision.deny(20, "该路径属 " + owner + "，你（" + member + "）无所有权：" + raw
                + "。请用 TeamMessage 与 " + owner + " 协商，不要越界写。")
                .withCode(com.codeagent.error.ErrorCode.E_TEAM_OWNERSHIP);
    }

    /** 审批中的“此目录”：目标是已有目录则取自身，否则取父目录。 */
    public static Path directoryFor(Map<String, Object> args, Path workspace) {
        Path base = workspace.toAbsolutePath().normalize();
        for (String key : WRITE_PATH_ARGS) {
            Object v = args.get(key);
            if (!(v instanceof String str) || str.isBlank()) {
                continue;
            }
            Path target = base.resolve(str).normalize().toAbsolutePath();
            if (Files.isDirectory(target)) {
                return target;
            }
            return target.getParent();
        }
        return null;
    }

    public static boolean inside(AgentSession s, Path p) {
        if (p.startsWith(s.root().toAbsolutePath().normalize())) {
            return true;
        }
        for (Path extra : s.additionalDirectories) {
            if (p.startsWith(extra.toAbsolutePath().normalize())) {
                return true;
            }
        }
        return false;
    }

    /** 目录放行只覆盖路径型写工具；Bash 不参与，避免借 cwd 绕过命令审批。 */
    private boolean sessionDirectoryAllowed(AgentSession s, Tool tool, Map<String, Object> args, ToolContext ctx) {
        if (tool.readOnly() || "Bash".equals(tool.name()) || s.sessionDirAllows.isEmpty()) {
            return false;
        }
        boolean saw = false;
        for (String key : WRITE_PATH_ARGS) {
            Object v = args.get(key);
            if (!(v instanceof String str) || str.isBlank()) {
                continue;
            }
            saw = true;
            Path resolved = ctx.resolve(str).toAbsolutePath().normalize();
            boolean allowed = false;
            for (String dir : s.sessionDirAllows.keySet()) {
                if (resolved.startsWith(Path.of(dir))) {
                    allowed = true;
                    break;
                }
            }
            if (!allowed) {
                return false;
            }
        }
        return saw;
    }

    public PermissionDecision evaluate(Tool tool, Map<String, Object> args, ToolContext ctx) {        AgentSession s = ctx.session;

        // 10 ModeRule
        if (!s.mode.writesAllowed() && !tool.readOnly()) {
            return PermissionDecision.deny(10, "模式 " + s.mode + " 禁止写操作/命令执行");
        }

        // 20 PathRule
        for (String key : PATH_ARGS) {
            Object v = args.get(key);
            if (!(v instanceof String str) || str.isBlank()) {
                continue;
            }
            Path resolved = ctx.resolve(str);
            if (!ctx.insideWorkspace(resolved)) {
                return PermissionDecision.deny(20, "路径越出工作区与附加目录：" + str);
            }
            for (String g : SENSITIVE_GLOBS) {
                if (matcher(g).matches(resolved)) {
                    return PermissionDecision.deny(20, "敏感路径红线：" + str + "（命中 " + g + "）");
                }
            }
            if (s.teamId != null && !tool.readOnly()) {
                PermissionDecision own = ownership(s, ctx, resolved, str);
                if (own != null) {
                    return own;
                }
            }
        }

        // 30 RuleSetRule：deny 终局；ask 终局；allow 只标记，继续下层
        // mcp_call 是转发器：规则必须同时按被转发的 mcp__server__tool 求值，否则 deny 规则可被绕过
        List<String> names = new ArrayList<>();
        names.add(tool.name());
        if ("mcp_call".equals(tool.name()) && args.get("toolName") instanceof String inner && !inner.isBlank()) {
            names.add(inner);
        }
        boolean ruleAllowed = false;
        for (String rule : s.denyRules) {
            for (String n : names) {
                if (matches(rule, n, args, ctx)) {
                    return PermissionDecision.deny(30, "命中 deny 规则：" + rule + "（作用于 " + n + "）");
                }
            }
        }
        for (String rule : s.askRules) {
            for (String n : names) {
                if (matches(rule, n, args, ctx)) {
                    return PermissionDecision.ask(30, "命中 ask 规则：" + rule + "（作用于 " + n + "）");
                }
            }
        }
        for (String rule : s.allowRules) {
            for (String n : names) {
                if (matches(rule, n, args, ctx)) {
                    ruleAllowed = true;
                    break;
                }
            }
            if (ruleAllowed) {
                break;
            }
        }
        String signature = signature(tool.name(), args);
        if (s.sessionAllows.containsKey(signature)) {
            ruleAllowed = true;
        }
        if (sessionDirectoryAllowed(s, tool, args, ctx)) {
            ruleAllowed = true;
        }

        // 40 CommandRule
        if ("Bash".equals(tool.name())) {
            PermissionDecision cmd = commandRule(args, s, ruleAllowed);
            if (cmd.verdict != PermissionDecision.Verdict.ALLOW) {
                return cmd;
            }
        }

        // 50 AskRule
        if (tool.readOnly()) {
            return PermissionDecision.allow(50, "只读工具");
        }
        if ("TaskStop".equals(tool.name()) && args.get("task_id") instanceof String taskId
                && !taskId.isBlank() && s.tasks.containsKey(taskId)) {
            return PermissionDecision.allow(50, "会话自有后台任务控制");
        }
        /* 任务台账只写会话元数据，不触达工作区/命令；逐条询问只会打断多步任务。 */
        if ("TaskUpdate".equals(tool.name())) {
            return PermissionDecision.allow(50, "会话任务台账维护，免询问");
        }
        if (ruleAllowed) {
            return PermissionDecision.allow(50, "命中 allow 规则且未触发高危识别");
        }
        if (s.mode == PermissionMode.AUTO) {
            return PermissionDecision.allow(50, "AUTO 模式免除兜底询问（deny 与高危识别仍生效）");
        }
        return PermissionDecision.ask(50, "写操作/命令执行兜底询问");
    }

    public static String signature(String tool, Map<String, Object> args) {
        return tool + "(" + new java.util.TreeMap<>(args) + ")";
    }

    private PermissionDecision commandRule(Map<String, Object> args, AgentSession s, boolean ruleAllowed) {
        if (s.sessionAllows.containsKey(signature("Bash", args))) {
            return PermissionDecision.allow(40, "本会话已允许相同命令");
        }
        String command = String.valueOf(args.get("command"));
        BashTokenizer.Parsed parsed = BashTokenizer.parse(command);
        if (parsed.unparseable()) {
            return PermissionDecision.ask(40, "Bash 结构无法确定性解析（" + parsed.unparseableReason() + "），按询问处理");
        }
        if (parsed.dangerous()) {
            return PermissionDecision.ask(40, "高危命令形态：" + parsed.dangerousReason());
        }
        List<PermissionDecision.Verdict> verdicts = new ArrayList<>();
        for (String sub : parsed.commands()) {
            String head = BashTokenizer.head(sub);
            for (String rule : s.denyRules) {
                if (matchesBash(rule, head, sub)) {
                    return PermissionDecision.deny(40, "子命令命中 deny：" + rule + "（" + head + "）");
                }
            }
            boolean ask = false;
            boolean allow = false;
            for (String rule : s.askRules) {
                ask |= matchesBash(rule, head, sub);
            }
            for (String rule : s.allowRules) {
                allow |= matchesBash(rule, head, sub);
            }
            verdicts.add(ask ? PermissionDecision.Verdict.ASK
                    : allow || ruleAllowed || s.mode == PermissionMode.AUTO ? PermissionDecision.Verdict.ALLOW
                    : PermissionDecision.Verdict.ASK);
        }
        if (verdicts.contains(PermissionDecision.Verdict.ASK)) {
            return PermissionDecision.ask(40, "子命令需审批（多子命令取最严结果）");
        }
        return PermissionDecision.allow(40, "全部子命令命中 allow 或 AUTO 免除兜底询问");
    }

    private boolean matchesBash(String rule, String head, String fullSub) {
        if (!rule.startsWith("Bash(") || !rule.endsWith(")")) {
            return false;
        }
        String inner = rule.substring(5, rule.length() - 1);
        if (inner.endsWith(":*")) {
            String prefix = inner.substring(0, inner.length() - 2).trim();
            return head.equals(prefix) || head.startsWith(prefix + " ") || fullSub.equals(prefix)
                    || fullSub.startsWith(prefix + " ");
        }
        return matcher(inner).matches(Path.of(head));
    }

    private boolean matches(String rule, String toolName, Map<String, Object> args, ToolContext ctx) {
        if (rule.equals(toolName)) {
            return true;
        }
        if (rule.endsWith("__*") && toolName.startsWith(rule.substring(0, rule.length() - 1))) {
            return true;
        }
        int lp = rule.indexOf('(');
        if (lp < 0 || !rule.endsWith(")")) {
            return false;
        }
        String name = rule.substring(0, lp);
        if (!name.equals(toolName)) {
            return false;
        }
        String inner = rule.substring(lp + 1, rule.length() - 1);
        if ("Bash".equals(toolName)) {
            String command = String.valueOf(args.get("command"));
            for (String sub : BashTokenizer.split(command)) {
                if (matchesBash(rule, BashTokenizer.head(sub), sub)) {
                    return true;
                }
            }
            return false;
        }
        for (String key : PATH_ARGS) {
            Object v = args.get(key);
            if (v instanceof String str && !str.isBlank()) {
                Path p = ctx.resolve(str);
                if (matcher(inner).matches(p) || matcher(inner).matches(Path.of(str))) {
                    return true;
                }
            }
        }
        return false;
    }

    private PathMatcher matcher(String glob) {
        return FileSystems.getDefault().getPathMatcher("glob:" + glob);
    }
}