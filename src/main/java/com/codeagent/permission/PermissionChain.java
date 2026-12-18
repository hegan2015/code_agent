package com.codeagent.permission;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.error.ErrorCode;
import com.codeagent.team.TeamOwnership;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 五层纵深防御（详细设计 §3.3）。deny > ask > allow，且 allow 不短路。
 */
@Component
public class PermissionChain {

    private static final Logger log = LoggerFactory.getLogger(PermissionChain.class);

    private static final String[] SENSITIVE_GLOBS = {"**/.git/**", "**/.ssh/**", "**/.env", "**/*.pem", "**/id_rsa"};
    private static final String[] PATH_ARGS = {"path", "file_path", "cwd", "notebook_path"};
    private static final String[] WRITE_PATH_ARGS = {"path", "file_path", "notebook_path"};

    /** 无风险只读命令：参数里的路径全在工作区内即放行。 */
    private static final Set<String> SAFE_READ = Set.of(
            "ls", "cat", "head", "tail", "grep", "rg", "find", "pwd", "wc", "sort", "uniq", "cut",
            "tr", "diff", "stat", "file", "du", "df", "tree", "which", "type", "basename", "dirname",
            "realpath", "readlink", "md5sum", "shasum", "sha256sum", "jq", "column", "echo", "printf",
            "date", "true", "false", "test", "[");
    /** 仅作用于工作区内文件的常规写命令。 */
    private static final Set<String> SAFE_WRITE = Set.of(
            "mkdir", "touch", "rm", "rmdir", "cp", "mv", "ln", "sed", "tee", "cd");
    /** 常规构建/测试工具链：在工程目录内跑测试与编译不再逐条询问。 */
    private static final Set<String> SAFE_BUILD = Set.of(
            "mvn", "mvnw", "gradle", "gradlew", "npm", "npx", "pnpm", "yarn", "node", "tsc",
            "eslint", "prettier", "jest", "vitest", "pytest", "python", "python3", "javac", "java",
            "go", "cargo", "make", "dotnet", "ruff", "black", "gofmt");
    /** git 只允许本地、可回滚子命令；push/checkout/reset/clean 等仍走审批。 */
    private static final Set<String> SAFE_GIT = Set.of(
            "status", "diff", "log", "show", "rev-parse", "blame", "ls-files", "describe",
            "shortlog", "remote", "config", "add", "commit", "fetch");
    /** 只处理值、不触达文件系统的命令：可以接受 $() 的动态返回值，其余命令拿到动态值一律询问。 */
    private static final Set<String> VALUE_ONLY = Set.of("echo", "printf", "test", "[", "true", "false");
    /** 带值开关：`git -C repo status` 的子命令是 status，不是 -C。 */
    private static final Set<String> GIT_VALUE_FLAGS = Set.of("-C", "-c", "--git-dir", "--work-tree", "--namespace");
    /** 丢弃/接收标准输出的设备文件，不算越出工作区。 */
    private static final Set<String> SAFE_DEVICES = Set.of("/dev/null", "/dev/stdout", "/dev/stderr");
    /** 构建工具里会对外发布或改全局环境的动作，不自动放行。 */
    private static final Set<String> BUILD_EXTERNAL = Set.of(
            "publish", "unpublish", "deploy", "dist-tag", "login", "logout", "adduser");
    /** AUTO 模式下允许递归删除的生成目录名（出现在路径任一段即可）；源码目录仍需审批。 */
    private static final Set<String> GENERATED_DIRS = Set.of(
            "target", "build", "dist", "out", "bin", "coverage", "node_modules", ".next", ".nuxt",
            ".cache", ".turbo", ".parcel-cache", ".gradle", "__pycache__", ".pytest_cache",
            ".mypy_cache", ".ruff_cache", "tmp", "temp", "logs");
    /** L0：只写会话元数据/技能/记忆的宿主内部工具，不触达工作区与命令，询问只会打断多步任务。 */
    private static final Set<String> INTERNAL_TOOLS = Set.of(
            "TaskUpdate", "TodoList", "Remember", "RecordAssumption", "VerifyItem",
            "LoadSkill", "ReadSkillResource", "SearchSkills", "ReloadSkills", "ApprovalQuery");

    private final TeamOwnership ownership;
    private final AppProps props;

    @Autowired
    public PermissionChain(TeamOwnership ownership,
                           AppProps props) {
        this.ownership = ownership;
        this.props = props;
    }

    /** 单参构造保留给测试：等价于关闭 L1 工作区写免询问。 */
    public PermissionChain(TeamOwnership ownership) {
        this(ownership, null);
    }

    private PermissionDecision ownership(AgentSession s, ToolContext ctx, Path resolved, String raw) {
        String member = s.memberName == null ? "unknown" : s.memberName;
        if (ownership.owns(s.teamId, member, resolved, ctx.workspaceRoot)) {
            return null;
        }
        String owner = ownership.ownerOf(s.teamId, resolved, ctx.workspaceRoot);
        return PermissionDecision.deny(20, "该路径属 " + owner + "，你（" + member + "）无所有权：" + raw
                + "。请用 TeamMessage 与 " + owner + " 协商，不要越界写。")
                .withCode(ErrorCode.E_TEAM_OWNERSHIP);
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

    public PermissionDecision evaluate(Tool tool, Map<String, Object> args, ToolContext ctx) {
        AgentSession s = ctx.session;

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
        List<String> names = names(tool.name(), args);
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
        boolean workspaceSafeCommand = false;
        if ("Bash".equals(tool.name())) {
            String command = String.valueOf(args.get("command"));
            BashTokenizer.Parsed parsed = BashTokenizer.parse(command);
            /* 结构展开优先：把 for/$()/子壳拆成可逐条校验的具体命令；展不出东西才退回原切分 */
            List<String> expanded = BashTokenizer.atoms(command);
            List<String> units = expanded.isEmpty() ? parsed.commands() : expanded;
            /* 工作区内低风险命令视同 allow 规则：只免除第 50 层兜底询问，显式 ask/deny 与高危识别照旧 */
            if (!ruleAllowed && !parsed.dangerous() && !units.isEmpty()) {
                boolean safe = true;
                for (String sub : units) {
                    safe &= !BashTokenizer.opaque(sub) && !BashTokenizer.dangerous(sub)
                            && !BashTokenizer.recursiveDelete(sub) && workspaceSafe(sub, ctx);
                }
                ruleAllowed = safe;
                workspaceSafeCommand = safe;
            }
            PermissionDecision cmd = commandRule(args, s, ruleAllowed, ctx, parsed, units);
            if (cmd.verdict != PermissionDecision.Verdict.ALLOW) {
                return cmd;
            }
        }

        // 50 AskRule
        if (tool.readOnly()) {
            return PermissionDecision.allow(50, "只读工具（L0）");
        }
        /* 任务台账只写会话元数据，不触达工作区/命令；逐条询问只会打断多步任务。 */
        if ("TaskUpdate".equals(tool.name())) {
            return PermissionDecision.allow(50, "会话任务台账维护（L0），免询问");
        }
        if (INTERNAL_TOOLS.contains(tool.name())) {
            return PermissionDecision.allow(50, "会话元数据/技能/记忆等内部工具（L0），免询问");
        }
        if ("TaskStop".equals(tool.name()) && args.get("task_id") instanceof String taskId
                && !taskId.isBlank() && s.tasks.containsKey(taskId)) {
            return PermissionDecision.allow(50, "会话自有后台任务控制（L1）");
        }
        if (ruleAllowed) {
            return PermissionDecision.allow(50, workspaceSafeCommand
                    ? "工作区内低风险命令（只读/常规写入/构建），免兜底询问"
                    : "命中 allow 规则且未触发高危识别");
        }
        if (s.mode == PermissionMode.AUTO) {
            return PermissionDecision.allow(50, "AUTO 模式免除兜底询问（deny 与高危识别仍生效）");
        }
        if (sessionToolAllowed(s, tool, args)) {
            return PermissionDecision.allow(50, "本会话已按工具名放行该 MCP 工具（L1）");
        }
        if (autoAllowLocalWrite(tool, args)) {
            return PermissionDecision.allow(50, "工作区内文件写入（L1，可回滚；敏感路径已在第 20 层拒绝）");
        }
        return PermissionDecision.ask(50, "兜底询问（L2/L3：越界命令、外部 MCP、未知工具）");
    }

    /** MCP 工具参数每次不同，按签名记会反复询问；用户按会话放行后按工具名生效。 */
    private static boolean sessionToolAllowed(AgentSession s, Tool tool, Map<String, Object> args) {
        if (s.sessionToolAllows.isEmpty()) {
            return false;
        }
        for (String n : names(tool.name(), args)) {
            if (isMcpName(n) && s.sessionToolAllows.contains(n)) {
                return true;
            }
        }
        return false;
    }

    /** 规则层与审批落盘共用的名字列表：mcp_call 转发器要同时按被转发的真实工具名求值。 */
    public static List<String> names(String tool, Map<String, Object> args) {
        List<String> names = new ArrayList<>();
        names.add(tool);
        if ("mcp_call".equals(tool) && args.get("toolName") instanceof String inner && !inner.isBlank()) {
            names.add(inner);
        }
        return names;
    }

    public static boolean isMcpName(String name) {
        return name != null && name.startsWith("mcp__");
    }

    /** L1：路径型写工具能走到这层，说明第 20 层已确认目标在工作区内且非敏感。 */
    private boolean autoAllowLocalWrite(Tool tool, Map<String, Object> args) {
        if (props == null || !props.isAutoAllowLocalWrites()) {
            return false;
        }
        String name = tool.name();
        if ("Bash".equals(name) || "mcp_call".equals(name) || isMcpName(name)) {
            return false;
        }
        for (String key : WRITE_PATH_ARGS) {
            if (args.get(key) instanceof String str && !str.isBlank()) {
                return true;
            }
        }
        return false;
    }

    public static String signature(String tool, Map<String, Object> args) {
        return tool + "(" + new TreeMap<>(args) + ")";
    }

    private PermissionDecision commandRule(Map<String, Object> args, AgentSession s, boolean ruleAllowed,
                                           ToolContext ctx, BashTokenizer.Parsed parsed, List<String> units) {
        if (s.sessionAllows.containsKey(signature("Bash", args))) {
            return PermissionDecision.allow(40, "本会话已允许相同命令");
        }
        if (parsed.dangerous()) {
            return PermissionDecision.ask(40, "高危命令形态：" + parsed.dangerousReason());
        }
        if (parsed.unparseable() && units.isEmpty()) {
            return PermissionDecision.ask(40, "Bash 结构无法确定性解析（" + parsed.unparseableReason() + "），按询问处理");
        }
        List<PermissionDecision.Verdict> verdicts = new ArrayList<>();
        for (String sub : units) {
            if (BashTokenizer.opaque(sub)) {
                return PermissionDecision.ask(40, "Bash 结构无法确定性解析（展开后的子命令仍含不可解析形态），按询问处理");
            }
            if (BashTokenizer.dangerous(sub)) {
                return PermissionDecision.ask(40, "高危命令形态：" + sub);
            }
            if (BashTokenizer.recursiveDelete(sub)
                    && (parsed.unparseable() || !autoRecursiveDelete(s, sub, ctx))) {
                return PermissionDecision.ask(40, "递归删除需审批（AUTO 仅放行工作区内的生成目录）：" + sub);
            }
            if (BashTokenizer.forcedDelete(sub) && !workspaceSafe(sub, ctx)) {
                return PermissionDecision.ask(40, "强制删除目标越出工作区或不可核验，需审批");
            }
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

    /**
     * 工作区内低风险命令豁免（第 40 层）：只读/常规文件操作/构建工具，且参数中的路径全部落在工作区。
     * 显式 ask 规则、deny 规则与高危识别在此之前已判定，不受影响。
     */
    private boolean workspaceSafe(String sub, ToolContext ctx) {
        List<String> tokens = BashTokenizer.tokenize(sub);
        if (tokens.isEmpty()) {
            return false;
        }
        for (String t : tokens) {
            if (Set.of("-exec", "-execdir", "-ok", "-okdir").contains(t)) {
                return false;
            }
        }
        String head = BashTokenizer.head(sub);
        String cmd = head.split(" ", 2)[0];
        String bare = cmd.startsWith("./") ? cmd.substring(2) : cmd;
        boolean dynamic = sub.indexOf(BashTokenizer.DYN) >= 0;
        if ("git".equals(cmd)) {
            String gitSub = gitSubcommand(tokens);
            if (!SAFE_GIT.contains(gitSub) || touchesGlobal(tokens)) {
                return false;
            }
        } else if (SAFE_BUILD.contains(bare)) {
            if (touchesGlobal(tokens)) {
                return false;
            }
            for (String t : tokens) {
                if (BUILD_EXTERNAL.contains(t)) {
                    return false;
                }
            }
        } else if (VALUE_ONLY.contains(cmd)) {
            /* echo/printf/test 只处理值不碰路径：拿到 $() 的返回值也无副作用，但重定向目标仍要落在工作区 */
            return argsInsideWorkspace(tokens, ctx, true);
        } else if (!SAFE_READ.contains(cmd) && !SAFE_WRITE.contains(cmd)) {
            return false;
        }
        /* 动态值进不了路径位：展开后仍带占位符说明取值判不了，交上层询问 */
        return argsInsideWorkspace(tokens, ctx, !dynamic);
    }

    /**
     * AUTO 模式的常规清理：rm -r/-rf 的目标全部在工作区内、属于生成目录（target/build/node_modules…）
     * 且非敏感路径时免审批；源码目录、通配符、越界路径与符号链接逃逸照旧询问。
     */
    private boolean autoRecursiveDelete(AgentSession s, String sub, ToolContext ctx) {
        if (s.mode != PermissionMode.AUTO) {
            return false;
        }
        Path root = ctx.workspaceRoot.toAbsolutePath().normalize();
        List<String> targets = new ArrayList<>();
        boolean first = true;
        for (String raw : BashTokenizer.tokenize(sub)) {
            String t = stripRedirect(raw);
            if (t.isEmpty()) {
                continue;
            }
            if (first) {
                first = false;
                /* 只放行「命令本身就是 rm」的形态；掩码/嵌套里的 rm 不享受常规清理豁免 */
                if (!"rm".equals(t)) {
                    return false;
                }
                continue;
            }
            if (t.startsWith("-") || "--".equals(t)) {
                continue;
            }
            targets.add(t);
        }
        if (targets.isEmpty()) {
            return false;
        }
        for (String t : targets) {
            if (t.indexOf(BashTokenizer.DYN) >= 0) {
                return false;
            }
            if (".".equals(t) || "..".equals(t) || "/".equals(t) || "~".equals(t)
                    || t.indexOf('*') >= 0 || t.indexOf('?') >= 0 || t.startsWith("[")) {
                return false;
            }
            Path p = ctx.resolve(t).toAbsolutePath().normalize();
            if (!p.startsWith(root) || p.equals(root)) {
                return false;
            }
            boolean generated = false;
            for (Path seg : root.relativize(p)) {
                if (GENERATED_DIRS.contains(seg.toString())) {
                    generated = true;
                    break;
                }
            }
            if (!generated) {
                return false;
            }
            for (String g : SENSITIVE_GLOBS) {
                if (matcher(g).matches(p)) {
                    return false;
                }
            }
            if (!realInside(root, p)) {
                return false;
            }
        }
        return true;
    }

    /** 真实路径校验：最近已存在祖先（含目标本身）解析符号链接后仍须在工作区内。 */
    private static boolean realInside(Path root, Path target) {
        try {
            Path probe = target;
            while (probe != null && !Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
                probe = probe.getParent();
            }
            if (probe == null || !Files.exists(probe)) {
                return false;
            }
            return probe.toRealPath().startsWith(root.toRealPath());
        } catch (Exception e) {
            log.debug("permission realpath escape check fail target={} msg={}", target, e.getMessage());
            return false;
        }
    }

    /** 取 git 子命令：跳过 `-C <path>`、`-c k=v` 这类带值开关，否则 `git -C repo status` 会被认成 `-C`。 */
    private static String gitSubcommand(List<String> tokens) {
        int start = tokens.indexOf("git");
        if (start < 0) {
            return "";
        }
        for (int i = start + 1; i < tokens.size(); i++) {
            String t = tokens.get(i);
            if (GIT_VALUE_FLAGS.contains(t)) {
                i++;
                continue;
            }
            if (t.startsWith("-")) {
                continue;
            }
            return t;
        }
        return "";
    }

    /** --global/-g/--system 会写到工作区外（全局安装、全局 git 配置）。 */
    private static boolean touchesGlobal(List<String> tokens) {
        for (String t : tokens) {
            if (t.equals("--global") || t.equals("--system") || t.equals("-g")) {
                return true;
            }
        }
        return false;
    }

    /** allowDynamic=false 时，带占位符的 token 不能进路径位（$() 的返回值不是可核验的路径）。 */
    private boolean argsInsideWorkspace(List<String> tokens, ToolContext ctx, boolean allowDynamic) {
        for (String raw : tokens) {
            String t = stripRedirect(raw);
            if (t.isEmpty()) {
                continue;
            }
            if (t.startsWith("-")) {
                int eq = t.indexOf('=');
                if (eq < 0) {
                    continue;
                }
                t = t.substring(eq + 1);
            }
            // 裸文件名也可能是敏感文件（.env/id_rsa），所有非开关 token 都按工作区相对路径判定
            if (!contained(t, ctx, allowDynamic)) {
                return false;
            }
        }
        return true;
    }

    /** 重定向运算符与路径可能粘连（>/tmp/x、2>log），先剥离运算符再判定目标。 */
    private static String stripRedirect(String t) {
        int i = 0;
        if (t.length() > 1 && Character.isDigit(t.charAt(0)) && (t.charAt(1) == '>' || t.charAt(1) == '<')) {
            i = 1;
        }
        while (i < t.length() && (t.charAt(i) == '>' || t.charAt(i) == '<')) {
            i++;
        }
        return i == 0 ? t : t.substring(i);
    }

    private boolean contained(String raw, ToolContext ctx, boolean allowDynamic) {
        if (!allowDynamic && raw.indexOf(BashTokenizer.DYN) >= 0) {
            return false;
        }
        if (raw.startsWith("~") || raw.contains("$")) {
            return false;
        }
        /* 重定向到空设备/标准输出不算越界 */
        if (SAFE_DEVICES.contains(raw)) {
            return true;
        }
        Path p;
        try {
            p = ctx.workspaceRoot.toAbsolutePath().normalize().resolve(raw).normalize();
        } catch (Exception e) {
            log.debug("permission path resolve fail raw={} msg={}", raw, e.getMessage());
            return false;
        }
        if (!ctx.insideWorkspace(p)) {
            return false;
        }
        for (String g : SENSITIVE_GLOBS) {
            if (matcher(g).matches(p)) {
                return false;
            }
        }
        // 已存在的目标按真实路径复检，防工作区内符号链接指向工作区外
        try {
            if (Files.exists(p) && !ctx.insideWorkspace(p.toRealPath())) {
                return false;
            }
        } catch (Exception e) {
            log.debug("permission path realpath fail path={} msg={}", p, e.getMessage());
            return false;
        }
        return true;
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