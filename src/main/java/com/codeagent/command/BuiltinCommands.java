package com.codeagent.command;

import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionManager;
import com.codeagent.agent.SystemPrompts;
import com.codeagent.config.AppProps;
import com.codeagent.context.BudgetBreakdown;
import com.codeagent.context.ContextManager;
import com.codeagent.context.CostAccountant;
import com.codeagent.context.PricingTable;
import com.codeagent.context.ResourceGuard;
import com.codeagent.llm.ChatModel;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.memory.MemoryService;
import com.codeagent.permission.ApprovalHost;
import com.codeagent.permission.PermissionMode;
import com.codeagent.skill.SkillMeta;
import com.codeagent.skill.SkillsLoader;
import com.codeagent.store.SessionStore;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolRegistry;
import com.codeagent.tool.builtin.TaskLedger;
import com.codeagent.tool.builtin.TodoListTool;
import com.codeagent.util.Json;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 13 个内置控制命令（详细设计 §7.4）。全部由宿主执行，零模型请求。 */
@Component
public class BuiltinCommands {

    private final AppProps props;
    private final SessionManager sessions;
    private final ContextManager context;
    private final CostAccountant cost;
    private final ResourceGuard guard;
    private final PricingTable pricing;
    private final SkillsLoader skills;
    private final MemoryService memory;
    private final SessionStore store;
    private final ToolRegistry registry;
    private final ModelCatalog models;
    private final com.codeagent.llm.ModelRouter router;
    private final ApprovalHost approvals;
    private final ObjectProvider<com.codeagent.mcp.McpManager> mcp;
    private final ObjectProvider<com.codeagent.subagent.WorktreeManager> worktrees;
    private CommandRegistry commands;

    public BuiltinCommands(AppProps props, SessionManager sessions, ContextManager context, CostAccountant cost,
                           ResourceGuard guard, PricingTable pricing, SkillsLoader skills, MemoryService memory,
                           SessionStore store, ToolRegistry registry, ModelCatalog models,
                           com.codeagent.llm.ModelRouter router, ApprovalHost approvals,
                           ObjectProvider<com.codeagent.mcp.McpManager> mcp,
                           ObjectProvider<com.codeagent.subagent.WorktreeManager> worktrees) {
        this.props = props;
        this.sessions = sessions;
        this.context = context;
        this.cost = cost;
        this.guard = guard;
        this.pricing = pricing;
        this.skills = skills;
        this.memory = memory;
        this.store = store;
        this.registry = registry;
        this.models = models;
        this.router = router;
        this.approvals = approvals;
        this.mcp = mcp;
        this.worktrees = worktrees;
    }

    public List<Command> list() {
        List<Command> out = new ArrayList<>();
        out.add(Command.control("help", "命令目录与当前能力概览", "[命令名]", true, false, this::help));
        out.add(Command.control("clear", "清空上下文、任务台账与本轮步骤（保留记忆/技能/模式/模型，磁盘轨迹不删）", "", false, true, this::clear));
        out.add(Command.control("compact", "立即压缩上下文", "[聚焦指示]", false, false, this::compact));
        out.add(Command.control("model", "查看或切换模型（下一轮生效）", "[模型名]", true, false, this::model));
        out.add(Command.control("mode", "查看或切换权限模式（升权需审批）", "[ASK|AUTO|READ_ONLY|PLAN]", false, false, this::mode));
        out.add(Command.control("root", "工作区多根：查看 / 添加 / 移除附加根目录（工具与检索同样生效）",
                "[add|remove <path>]", false, false, this::rootCmd));
        out.add(Command.control("memory", "显示记忆索引全文与路径（只读）", "[user|project]", true, false, this::memoryCmd));
        out.add(Command.control("skills", "列出技能与加载状态", "", true, false, this::skillsCmd));
        out.add(Command.control("mcp", "MCP server 状态与重连", "[reconnect <server>]", true, false, this::mcpCmd));
        out.add(Command.control("resume", "列出或恢复历史会话", "[会话id]", false, true, this::resume));
        out.add(Command.control("cost", "本会话 token/金额/时长/磁盘全口径账单", "", true, false, this::costCmd));
        out.add(Command.control("effort", "思考强度：auto / off / low / medium / high（下一轮生效）",
                "[档位]", true, false, this::effortCmd));
        out.add(Command.control("todo", "渲染本轮执行步骤", "", true, false, this::todo));
        out.add(Command.control("tasks", "渲染会话任务台账", "", true, false, this::tasksCmd));
        out.add(Command.control("export", "导出会话轨迹", "[md|jsonl]", true, false, this::export));
        out.add(Command.control("clean", "清理过期 exports 与会话轨迹（先出清单再确认；memory/台账/步骤永不删）",
                "[exports|sessions]", false, true, this::clean));
        return out;
    }

    private Command.Result clean(AgentSession s, String args, boolean confirmed) {
        String scope = args == null || args.isBlank() ? "all" : args.trim();
        if (!List.of("all", "exports", "sessions").contains(scope)) {
            return Command.Result.fail("范围只能 exports / sessions / 留空（两者），收到 " + scope);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        if (!"sessions".equals(scope)) {
            items.addAll(guard.expiredExports(s.workspace.resolve(".codeagent/exports")));
        }
        if (!"exports".equals(scope)) {
            java.util.Set<String> live = new java.util.HashSet<>();
            for (AgentSession a : sessions.all()) {
                live.add(store.file(a.id).toString());
            }
            for (Map<String, Object> e : guard.expiredSessions(store.dir())) {
                if (!live.contains(String.valueOf(e.get("path")))) {
                    items.add(e);
                }
            }
        }
        if (items.isEmpty()) {
            return Command.Result.ok("没有到期产物，无需清理。memory / 任务台账 / 执行步骤 / 技能 / 命令本就不在清理范围内。",
                    Map.of("candidates", List.of(), "deleted", List.of()));
        }
        StringBuilder sb = new StringBuilder();
        long total = 0;
        for (Map<String, Object> e : items) {
            long bytes = e.get("bytes") instanceof Number n ? n.longValue() : 0;
            total += bytes;
            sb.append("- ").append(e.get("path")).append("  ").append(bytes).append(" 字节（")
                    .append(e.get("basis")).append("）\n");
        }
        String manifest = "待清理 " + items.size() + " 项，合计 " + total + " 字节：\n" + sb
                + "memory / 任务台账 / 执行步骤 / 技能 / 命令与用户未提交改动不在其中。";
        if (!confirmed) {
            return Command.Result.needConfirm(manifest + "确认删除？");
        }
        Map<String, Object> r = guard.clean(items);
        r.put("candidates", items);
        return Command.Result.ok(manifest + "\n已删除 " + ((List<?>) r.get("deleted")).size()
                + " 项，释放 " + r.get("freed_bytes") + " 字节；失败 "
                + ((List<?>) r.get("failed")).size() + " 项。", r);
    }

    private Command.Result help(AgentSession s, String args, boolean confirmed) {
        Map<String, Command> cat = commands.catalog(s);
        StringBuilder sb = new StringBuilder();
        ToolContext ctx = sessions.context(s);
        if (args != null && !args.isBlank()) {
            Command c = cat.get(args.trim().replaceFirst("^/", ""));
            if (c == null) {
                return Command.Result.fail("无此命令：" + args + "。用 /help 看目录。");
            }
            sb.append(c.catalogLine()).append('\n');
            sb.append("运行中可执行：").append(c.allowedWhileRunning() ? "是" : "否（需先中断或等本轮结束）").append('\n');
            sb.append("需确认：").append(c.needsConfirm() ? "是" : "否").append('\n');
            if (c.kind() == Command.Kind.PROMPT) {
                sb.append("展开正文：\n").append(c.body());
            }
        } else {
            for (Command c : cat.values()) {
                sb.append(c.catalogLine()).append('\n');
            }
            sb.append("\n当前可用工具 ").append(registry.visible(ctx).size()).append(" 个：");
            sb.append(registry.visible(ctx).stream().map(Tool::name).toList()).append('\n');
            sb.append("技能 ").append(skills.scan(s).size()).append(" 个，已加载 ").append(s.loadedSkills).append('\n');
            for (String w : commands.warnings()) {
                sb.append("[告警] ").append(w).append('\n');
            }
        }
        return Command.Result.ok(sb.toString(), Map.of("commands", cat.keySet()));
    }

    private Command.Result clear(AgentSession s, String args, boolean confirmed) {
        if (!confirmed) {
            return Command.Result.needConfirm("将清空上下文、任务台账与本轮步骤（记忆、技能、权限模式、模型保留；磁盘轨迹不删，仍可 /resume 找回）。确认？");
        }
        int beforeMsgs;
        synchronized (s.history) {
            beforeMsgs = s.history.size();
        }
        int beforeTokens = context.budget(s, "", List.of(), "", "").total();
        sessions.clear(s);
        try {
            TodoListTool.clear(s.workspace, s.id);
            TaskLedger.clear(s.workspace, s.id);
            s.extra.remove("host_tail_hash");
        } catch (Exception e) {
            return Command.Result.fail("台账/步骤清理失败：" + e.getMessage());
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("messages_before", beforeMsgs);
        data.put("messages_after", 0);
        data.put("tokens_before", beforeTokens);
        data.put("tokens_after", context.budget(s, "", List.of(), "", "").total());
        data.put("kept", List.of("memory", "loaded_skills", "permission_mode", "model", "disk_trace"));
        return Command.Result.ok("已清空上下文：消息 " + beforeMsgs + " → 0，估算 token " + beforeTokens
                + " → " + data.get("tokens_after") + "。记忆与技能未动，磁盘轨迹保留。", data);
    }

    private Command.Result compact(AgentSession s, String args, boolean confirmed) {
        ToolContext ctx = sessions.context(s);
        String system = SystemPrompts.main(s, ctx, skills.l1(s), memory.inject(s));
        List<Map<String, Object>> schemas = registry.schemas(ctx);
        /* auto 会话以前直接 models.get("auto") 抛「虚拟模型」，/compact 必然失败；压缩改用便宜候选 */
        int occupancy = context.budget(s, system, schemas, skills.l1(s), memory.inject(s)).total();
        ChatModel model = models.get(ModelCatalog.AUTO.equals(s.modelName)
                ? router.auxModel(s, occupancy, models.strongDefault(), Set.of())
                : s.modelName);
        /* 阈值分母用会话模型的窗口；auto 时 model 只是摘要候选，窗口可能更小 */
        int window = context.windowFor(safeModel(lookupModel(s)));
        ContextManager.CompressResult r = context.compressNow(s, ctx, model, window, system, schemas,
                skills.l1(s), memory.inject(s), args);
        BudgetBreakdown b = context.budget(s, system, schemas, skills.l1(s), memory.inject(s), window);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("before_tokens", r.before());
        data.put("after_tokens", r.after());
        data.put("kind", r.kind());
        data.put("breakdown", Map.of("system", b.system(), "tools", b.tools(), "skills", b.skills(),
                "memory", b.memory(), "messages", b.messages()));
        data.put("warnings", r.warnings());
        if (r.rejected()) {
            return new Command.Result(false, "压缩后仍占 " + String.format("%.1f%%", b.percent())
                    + "，无法再压。请用 /clear，或把关键契约落盘后新开会话。", data);
        }
        return Command.Result.ok("压缩完成（" + r.kind() + "）：" + r.before() + " → " + r.after()
                + " tokens，当前占用 " + String.format("%.1f%%", b.percent())
                + (r.warnings().isEmpty() ? "" : "\n告警：" + r.warnings()), data);
    }

    private Command.Result model(AgentSession s, String args, boolean confirmed) {
        if (args == null || args.isBlank()) {
            String cur = s.modelName
                    + (s.lastModelUsed != null && !s.lastModelUsed.equals(s.modelName)
                    ? "（本轮实际 " + s.lastModelUsed + "）" : "");
            String auto = "\nauto 路由：候选先过「已配 Key + 有单价 + 窗口 ≥ 当前占用×1.2」，再按成本排序"
                    + "（该模型本会话有 ≥3 次实测样本时用实测均次成本，否则用挂牌单价估算）；"
                    + "干活与问答便宜档起步（调用失败换下一候选，验收失败下轮走修复档升 " + models.strongDefault()
                    + "），规划/探索、只读定位、修复与多文件编辑取能力档（实测画像更优者优先，无样本时用 "
                    + models.strongModel() + "，不因累计金额降档），子代理跟随父层本轮实际模型，压缩摘要取最便宜可用；"
                    + "模型调用失败一次即剔出本轮候选换下一个。";
            Object reasonRaw = s.extra.get("auto_reason");
            String reason = reasonRaw == null ? null : String.valueOf(reasonRaw);
            return Command.Result.ok("当前模型：" + cur
                    + (reason == null ? "" : "\n上一轮决策：" + reason)
                    + auto + "\n可选：\n" + Json.write(models.describe()),
                    Map.of("models", models.describe(), "auto_reason", reason == null ? "" : reason));
        }
        String name = args.trim();
        if (ModelCatalog.AUTO.equals(name)) {
            s.modelName = name;
            s.lastModelUsed = null;
            s.extra.remove("auto_excluded");
            return Command.Result.ok("已切换为 auto 路由：干活与问答便宜档起步，验收失败下轮升修复档；"
                    + "规划/探索、只读定位、修复与多文件编辑按能力档（不因累计金额降档），"
                    + "子代理跟随本轮实际模型，压缩摘要用最便宜可用。下一轮生效，当前轮流式不中断。",
                    Map.of("model", name));
        }
        ChatModel target = models.get(name);
        ToolContext ctx = sessions.context(s);
        BudgetBreakdown b = context.budget(s, SystemPrompts.main(s, ctx, "", ""), registry.schemas(ctx), "", "");
        double newRatio = target.contextWindow() <= 0 ? 0 : (double) b.total() / target.contextWindow();
        if (newRatio >= 0.85) {
            String cur = ModelCatalog.AUTO.equals(s.modelName) || s.modelName == null
                    ? models.strongDefault() : s.modelName;
            ChatModel curModel = safeModel(cur);
            ContextManager.CompressResult r = context.compressNow(s, ctx, curModel == null ? target : curModel,
                    context.windowFor(curModel), SystemPrompts.main(s, ctx, "", ""), registry.schemas(ctx),
                    "", "", null);
            double after = target.contextWindow() <= 0 ? 0 : (double) r.after() / target.contextWindow();
            if (after >= 0.85) {
                return Command.Result.fail("切到 " + name + "（窗口 " + target.contextWindow()
                        + "）后占用仍达 " + String.format("%.1f%%", after * 100) + "，已拒绝切换。请先 /clear。");
            }
        }
        s.modelName = name;
        return Command.Result.ok("已切换模型：" + name + "，上下文窗口 " + target.contextWindow()
                + "，视觉能力 " + target.supportsVision() + "。下一轮生效，当前轮流式不中断。",
                Map.of("model", name, "context_window", target.contextWindow()));
    }

    private Command.Result mode(AgentSession s, String args, boolean confirmed) {
        if (args == null || args.isBlank()) {
            return Command.Result.ok("当前权限模式：" + s.mode + "。可选 ASK / AUTO / READ_ONLY / PLAN。"
                    + "升权需审批，降权立即生效。", Map.of("mode", s.mode.name()));
        }
        PermissionMode target;
        try {
            target = PermissionMode.valueOf(args.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return Command.Result.fail("未知模式：" + args + "。可选 ASK / AUTO / READ_ONLY / PLAN。");
        }
        if (target.isEscalationFrom(s.mode)) {
            ApprovalHost.Outcome o = approvals.request(s, "/mode", Map.of("from", s.mode.name(), "to", target.name()),
                    "权限模式升权：" + s.mode + " → " + target, "扩大 Agent 行动能力，需显式批准");
            if (!o.allowed()) {
                return Command.Result.fail("升权未获批准（" + o.by() + "）：" + o.reason() + "。模式仍为 " + s.mode);
            }
        }
        PermissionMode before = s.mode;
        s.mode = target;
        return Command.Result.ok("权限模式：" + before + " → " + target
                + "。只影响后续工具判定，不追溯已执行操作；deny 规则与高危识别不受模式影响。",
                Map.of("from", before.name(), "to", target.name()));
    }

    /** 多根工作区：只做查看/增删，路径必须真实存在；工具权限链再按目录裁决。 */
    private Command.Result rootCmd(AgentSession s, String args, boolean confirmed) {
        String a = args == null ? "" : args.trim();
        if (a.isEmpty()) {
            StringBuilder sb = new StringBuilder("主工作区：").append(s.workspace).append("\n附加根：\n");
            if (s.additionalDirectories.isEmpty()) {
                sb.append("- （无）\n");
            } else {
                for (Path p : s.additionalDirectories) {
                    sb.append("- ").append(p).append('\n');
                }
            }
            sb.append("用法：/root add <路径> | /root remove <路径>");
            List<String> roots = s.additionalDirectories.stream().map(Path::toString).toList();
            return Command.Result.ok(sb.toString(), Map.of("workspace", s.workspace.toString(), "roots", roots));
        }
        String[] parts = a.split("\\s+", 2);
        String action = parts[0].toLowerCase(java.util.Locale.ROOT);
        String raw = parts.length > 1 ? parts[1].trim() : "";
        if (raw.isEmpty()) {
            return Command.Result.fail("缺少路径。用法：/root add <路径> | /root remove <路径>");
        }
        Path p = Path.of(raw);
        if (!p.isAbsolute()) {
            p = s.workspace.resolve(p);
        }
        p = p.toAbsolutePath().normalize();
        if ("add".equals(action)) {
            if (!Files.isDirectory(p)) {
                return Command.Result.fail("目录不存在：" + p);
            }
            if (p.equals(s.workspace.toAbsolutePath().normalize()) || s.additionalDirectories.contains(p)) {
                return Command.Result.ok("已在根列表：" + p, Map.of());
            }
            s.additionalDirectories.add(p);
            return Command.Result.ok("已添加附加根：" + p + "（Glob/Grep/ReadFile/检索均可访问）", Map.of());
        }
        if ("remove".equals(action)) {
            Path target = p;
            boolean removed = s.additionalDirectories.removeIf(x -> x.equals(target));
            return removed
                    ? Command.Result.ok("已移除附加根：" + p, Map.of())
                    : Command.Result.fail("不在附加根列表：" + p);
        }
        return Command.Result.fail("未知操作：" + action + "。用法：/root add|remove <路径>");
    }

    private Command.Result memoryCmd(AgentSession s, String args, boolean confirmed) {
        String scope = args == null || args.isBlank() ? "both" : args.trim();
        StringBuilder sb = new StringBuilder();
        if (!"project".equals(scope)) {
            sb.append("== 用户级 ").append(memory.userDir()).append(" ==\n")
                    .append(readMasked(memory.userDir().resolve("MEMORY.md"))).append('\n');
        }
        if (!"user".equals(scope)) {
            sb.append("== 项目级 ").append(memory.projectDir(s)).append(" ==\n")
                    .append(readMasked(memory.projectDir(s).resolve("MEMORY.md"))).append('\n');
        }
        sb.append("只读展示。写入走 Remember 工具；要手工改直接编辑上述文件。");
        return Command.Result.ok(sb.toString(), Map.of("entries", memory.list(s)));
    }

    private String readMasked(Path f) {
        if (!Files.exists(f)) {
            return "（文件不存在）";
        }
        try {
            String text = Files.readString(f);
            return text.replaceAll("(?i)(sk-[A-Za-z0-9_\\-]{6,}|AKIA[A-Z0-9]{10,}|Bearer\\s+[A-Za-z0-9._\\-]{10,})",
                    "***已打码***");
        } catch (Exception e) {
            return "（读取失败：" + e.getMessage() + "）";
        }
    }

    private Command.Result skillsCmd(AgentSession s, String args, boolean confirmed) {
        Map<String, SkillMeta> all = skills.scan(s);
        StringBuilder sb = new StringBuilder("技能 " + all.size() + " 个：\n");
        List<Map<String, Object>> data = new ArrayList<>();
        for (SkillMeta m : all.values()) {
            int tools = 0;
            if (m.providesTools()) {
                try (var st = Files.list(m.dir().resolve("tools"))) {
                    tools = (int) st.filter(x -> x.toString().endsWith(".json")).count();
                } catch (Exception ignored) {
                    tools = 0;
                }
            }
            boolean loaded = s.loadedSkills.contains(m.name());
            sb.append("- ").append(m.name()).append("（").append(m.scope()).append("）")
                    .append(m.description()).append("｜自带工具 ").append(tools)
                    .append("｜").append(loaded ? "已加载" : "未加载").append('\n');
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", m.name());
            row.put("scope", m.scope());
            row.put("loaded", loaded);
            row.put("tools", tools);
            data.add(row);
        }
        return Command.Result.ok(sb.toString(), Map.of("skills", data));
    }

    private Command.Result mcpCmd(AgentSession s, String args, boolean confirmed) {
        com.codeagent.mcp.McpManager mgr = mcp.getIfAvailable();
        if (mgr == null) {
            return Command.Result.ok("MCP 未装配。", Map.of());
        }
        if (args != null && args.startsWith("reconnect ")) {
            String server = args.substring("reconnect ".length()).trim();
            String r = mgr.reconnect(server);
            return Command.Result.ok(r + "\n重连不中断当前轮，新工具下一轮才进 schema。", Map.of("server", server));
        }
        List<Map<String, Object>> status = mgr.status();
        StringBuilder sb = new StringBuilder("MCP server " + status.size() + " 个：\n");
        for (Map<String, Object> st : status) {
            sb.append("- ").append(st.get("name")).append("：").append(st.get("state"))
                    .append("，工具 ").append(st.get("tools")).append("，传输 ").append(st.get("transport"));
            if (st.get("error") != null) {
                sb.append("，最近错误：").append(st.get("error"));
            }
            sb.append('\n');
        }
        sb.append("注入策略：工具总数 ≤ ").append(mgr.lazyThreshold()).append(" 全量注入，超出只注入三元工具。当前 ")
                .append(mgr.toolCount()).append(" 个。");
        return Command.Result.ok(sb.toString(), Map.of("servers", status));
    }

    private Command.Result resume(AgentSession s, String args, boolean confirmed) {
        if (args == null || args.isBlank()) {
            List<Map<String, Object>> all = store.list();
            List<Map<String, Object>> recent = all.subList(0, Math.min(20, all.size()));
            StringBuilder sb = new StringBuilder("最近 " + recent.size() + " 个会话：\n");
            for (Map<String, Object> r : recent) {
                sb.append("- ").append(r.get("session_id")).append("  ").append(r.get("modified"))
                        .append("  ").append(r.get("bytes")).append(" 字节\n");
            }
            sb.append("用 /resume <id> 恢复（会替换当前上下文，需确认）。");
            return Command.Result.ok(sb.toString(), Map.of("sessions", recent));
        }
        if (!confirmed) {
            return Command.Result.needConfirm("恢复 " + args.trim() + " 会替换当前会话上下文，确认？");
        }
        Map<String, Object> r = sessions.resume(args.trim(), s);
        StringBuilder sb = new StringBuilder("已恢复：" + args.trim() + "\n");
        sb.append("消息 ").append(r.get("messages")).append(" 条，累计输入 ").append(r.get("prompt_tokens"))
                .append(" / 输出 ").append(r.get("completion_tokens"))
                .append(" tokens，累计金额 ").append(r.get("cost_total"))
                .append(r.get("cost_currency") == null ? "" : " " + r.get("cost_currency"))
                .append("，活跃时长 ").append(r.get("active_ms")).append("ms（额度已重建，重启不能绕过闸门）\n");
        for (Object w : (List<?>) r.get("warnings")) {
            sb.append("[告警] ").append(w).append('\n');
        }
        sb.append(r.get("pending_approvals")).append('\n').append(r.get("background_tasks"));
        if (Boolean.TRUE.equals(r.get("cross_workspace"))) {
            sb.append("\n[注意] 跨工作区恢复：工具权限边界随当前工作区，不是原工作区。");
        }
        return Command.Result.ok(sb.toString(), r);
    }

    /** 查单价用具体模型：auto 尚未跑过时按默认强模型口径（与下一轮实际解析一致）。 */
    private String lookupModel(AgentSession s) {
        if (s.lastModelUsed != null) {
            return s.lastModelUsed;
        }
        return ModelCatalog.AUTO.equals(s.modelName) ? models.strongDefault() : s.modelName;
    }

    /** 按名取模型，取不到返回 null（窗口退回全局兜底），调用方自行判空。 */
    private ChatModel safeModel(String name) {
        try {
            return models.get(name);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Command.Result effortCmd(AgentSession s, String args, boolean confirmed) {
        String cur = s.extra.get("reasoning_effort") instanceof String e ? e : "auto（跟随模型/全局设置）";
        String want = args == null ? "" : args.trim().toLowerCase();
        if (want.isBlank()) {
            return Command.Result.ok("当前思考强度：" + cur
                    + "。可选 auto / off / low / medium / high；off=不发送该参数，auto=跟随模型设置。",
                    Map.of("effort", cur));
        }
        if (!List.of("auto", "off", "low", "medium", "high").contains(want)) {
            return Command.Result.fail("档位只能是 auto / off / low / medium / high，收到 " + want);
        }
        if ("auto".equals(want)) {
            // auto=跟随模型/全局默认档：撤掉覆盖而不是把 "auto" 当显式值写入，否则会压掉模型配置好的默认档
            s.extra.remove("reasoning_effort");
            return Command.Result.ok("已把思考强度恢复为 auto＝跟随模型/全局默认档（不发送覆盖参数，下一轮生效）。",
                    Map.of("effort", "auto"));
        }
        s.extra.put("reasoning_effort", want);
        return Command.Result.ok("已把思考强度设为 " + want + "（下一轮生效；仅对支持 reasoning_effort 的服务端有效"
                        + ("off".equals(want) ? "；off=不发送该参数" : "") + "）。",
                Map.of("effort", want));
    }

    private Command.Result costCmd(AgentSession s, String args, boolean confirmed) {
        ToolContext ctx = sessions.context(s);
        String system = SystemPrompts.main(s, ctx, skills.l1(s), memory.inject(s));
        ChatModel windowModel = safeModel(lookupModel(s)); // 取不到时 budget 退回全局兜底，不阻断 /cost
        BudgetBreakdown b = context.budget(s, system, registry.schemas(ctx), skills.l1(s), memory.inject(s),
                windowModel);
        Map<String, Object> m = new LinkedHashMap<>(cost.summary(s));
        m.put("rounds", s.rounds.get() + " / " + props.getMaxRounds());
        m.put("estimated_tokens", b.total());
        m.put("estimated_basis", b.basis());
        m.put("by_category", Map.of("system", b.system(), "tools", b.tools(), "skills", b.skills(),
                "memory", b.memory(), "messages", b.messages()));
        m.put("window_percent", String.format("%.1f%%", b.percent()));
        List<Map<String, Object>> ledger = (List<Map<String, Object>>) s.extra.getOrDefault("cost_ledger", List.of());
        java.math.BigDecimal compactionCost = java.math.BigDecimal.ZERO;
        java.math.BigDecimal turnCost = java.math.BigDecimal.ZERO;
        synchronized (ledger) {
            for (Map<String, Object> e : ledger) {
                java.math.BigDecimal v = com.codeagent.util.Money.of(
                        e.get("cost"), java.math.BigDecimal.ZERO);
                if ("compaction".equals(e.get("kind"))) {
                    compactionCost = compactionCost.add(v);
                } else {
                    turnCost = turnCost.add(v);
                }
            }
        }
        PricingTable.Lookup l = pricing.lookup(lookupModel(s));
        Map<String, Object> breakdown = new LinkedHashMap<>();
        breakdown.put("turn_calls", turnCost);
        breakdown.put("compaction_calls_cost", compactionCost);
        breakdown.put("children_rolled_up", s.childCost);
        breakdown.put("currency", m.get("currency"));
        breakdown.put("display_currency", m.get("display_currency"));
        breakdown.put("display_cost_total", m.get("display_cost_total"));
        breakdown.put("display_converted", m.get("display_converted"));
        m.put("cost_breakdown", breakdown);
        m.put("cost_basis", pricing.describe(lookupModel(s)));
        m.put("subagent_tokens", s.extra.getOrDefault("subagent_tokens", "无子会话"));
        Map<String, Object> gate = new LinkedHashMap<>();
        boolean hardPositive = com.codeagent.util.Money.positive(s.hardCost);
        gate.put("hard", s.hardCost);
        gate.put("remind_yuan", s.costRemindedYuan);
        gate.put("effective", l.price() != null && hardPositive);
        gate.put("reason", l.price() == null ? "无单价，金额闸未生效"
                : !hardPositive ? "未配置硬闸阈值（默认关闭，仅整元提醒）" : "生效");
        gate.put("headroom", hardPositive ? s.hardCost.subtract(cost.gateAmount(s)) : null);
        m.put("cost_gate", gate);
        m.put("active_time", guard.timeReport(s));
        m.put("elapsed_time_ms", s.elapsedMillis());
        m.put("disk", guard.diskReport(s));
        com.codeagent.subagent.WorktreeManager wm = worktrees.getIfAvailable();
        if (wm != null) {
            m.put("worktrees", wm.report(s));
        }
        m.put("expired_exports", guard.expiredExports(s.workspace.resolve(".codeagent/exports")));
        StringBuilder sb = new StringBuilder();
        sb.append("轮次 ").append(m.get("rounds")).append('\n');
        sb.append("实测累加：输入 ").append(s.promptTokens).append(" / 输出 ").append(s.completionTokens)
                .append("（来源：").append(m.get("usage_basis")).append("）\n");
        if (s.promptTokens > 0) {
            sb.append("缓存命中 ").append(String.format("%.1f%%", 100.0 * s.cacheHitTokens / s.promptTokens))
                    .append("（命中 ").append(s.cacheHitTokens).append(" / 输入 ").append(s.promptTokens)
                    .append("，命中部分按缓存价计费）\n");
        }
        /* 缓存节省估算：会话累计命中 tokens × (input − input_cache_hit) / 1e6；缺价或未配缓存价不猜。 */
        if (l.price() == null || !l.price().cacheConfigured()) {
            sb.append("缓存节省估算：未配缓存价，无法估算\n");
        } else {
            java.math.BigDecimal saved = com.codeagent.util.Money.perMillion(
                    l.price().input().subtract(l.price().inputCacheHit()), s.cacheHitTokens);
            java.math.BigDecimal savedRounded = com.codeagent.util.Money.round(saved, 6);
            String priceCur = l.currency() == null ? "" : l.currency();
            if ("USD".equalsIgnoreCase(priceCur)) {
                java.math.BigDecimal fx = pricing.fxUsdCny();
                if (com.codeagent.util.Money.positive(fx)) {
                    java.math.BigDecimal cny = com.codeagent.util.Money.round(
                            com.codeagent.util.Money.multiply(saved, fx), 6);
                    sb.append("缓存节省估算：≈").append(cny).append(" CNY（按命中 ").append(s.cacheHitTokens)
                            .append(" tokens × (input − input_cache_hit) 单价估算，原币 ").append(savedRounded)
                            .append(" USD × fx ").append(com.codeagent.util.Money.plain(fx)).append("）\n");
                } else {
                    sb.append("缓存节省估算：").append(savedRounded)
                            .append(" USD（未配 fx_usd_cny，无法折算 ≈CNY；按命中 tokens × (input − input_cache_hit) 单价估算）\n");
                }
            } else {
                sb.append("缓存节省估算：").append(savedRounded)
                        .append(priceCur.isEmpty() ? "" : " " + priceCur)
                        .append("（按命中 ").append(s.cacheHitTokens)
                        .append(" tokens × (input − input_cache_hit) 单价估算）\n");
            }
        }
        sb.append("当前估算占用 ").append(b.total()).append(" tokens（").append(m.get("window_percent"))
                .append("，").append(b.basis()).append("）——估算与实测并列，不混为一谈\n");
        String cur = (String) m.get("currency");
        String displayCur = (String) m.get("display_currency");
        Object displayTotal = m.get("display_cost_total");
        java.math.BigDecimal displayAmount = com.codeagent.util.Money.of(displayTotal);
        if (Boolean.TRUE.equals(m.get("display_converted")) && displayAmount != null) {
            sb.append("金额：≈").append(com.codeagent.util.Money.plain(displayAmount)).append(' ').append(displayCur)
                    .append("（含子会话归集 ").append(com.codeagent.util.Money.plain(s.childCost)).append("；")
                    .append(m.get("display_basis")).append("）");
        } else if (displayTotal == null && "MIXED".equals(cur)) {
            sb.append("金额：混合币种，无法折算为单一金额（")
                    .append(m.get("display_basis")).append("；原始累加 ")
                    .append(com.codeagent.util.Money.plain(s.totalCost())).append("）");
        } else if (l.price() != null || com.codeagent.util.Money.positive(s.totalCost())) {
            sb.append("金额：").append(com.codeagent.util.Money.plain(s.totalCost()))
                    .append(cur == null ? "" : " " + cur)
                    .append("（含子会话归集 ").append(com.codeagent.util.Money.plain(s.childCost)).append("）");
        } else {
            sb.append("金额：未配置单价，无法折算（不是 0）");
        }
        sb.append('\n');
        sb.append("活跃时长 ").append(s.activeMillis()).append("ms ／ 自然经过 ").append(s.elapsedMillis())
                .append("ms（活跃不含审批等待与空闲）\n");
        if (l.warning() != null) {
            sb.append("[告警] ").append(l.warning()).append('\n');
        }
        return Command.Result.ok(sb.toString(), m);
    }

    private Command.Result todo(AgentSession s, String args, boolean confirmed) {
        String rendered = TodoListTool.render(TodoListTool.stepsFile(s.workspace, s.id));
        return Command.Result.ok(rendered.isBlank() ? "当前无执行步骤。写入走 TodoList 工具。" : rendered, Map.of());
    }

    private Command.Result tasksCmd(AgentSession s, String args, boolean confirmed) {
        TaskLedger.Ledger ledger = TaskLedger.load(s.workspace, s.id);
        if (ledger.tasks().isEmpty() && ledger.warning() == null) {
            return Command.Result.ok("当前无任务台账。写入走 TaskUpdate 工具（add/update/drop/reopen）。", Map.of());
        }
        return Command.Result.ok(TaskLedger.renderSummary(ledger.rev(), ledger.tasks(), List.of()), Map.of());
    }

    private Command.Result export(AgentSession s, String args, boolean confirmed) {
        String fmt = args == null || args.isBlank() ? "jsonl" : args.trim();
        if (!List.of("jsonl", "md").contains(fmt)) {
            return Command.Result.fail("格式只能 md / jsonl，收到 " + fmt);
        }
        Path dir = s.workspace.resolve(".codeagent/exports");
        try {
            if ("jsonl".equals(fmt)) {
                String path = store.export(s, dir);
                long size = Files.size(Path.of(path));
                return Command.Result.ok("已导出：" + path + "（" + size + " 字节）\n"
                        + "[提示] 含工具结果原文，可能有敏感内容；导出目录已在 .gitignore。",
                        Map.of("path", path, "bytes", size));
            }
            Files.createDirectories(dir);
            Path target = dir.resolve("export-" + s.id + "-" + System.currentTimeMillis() + ".md");
            StringBuilder sb = new StringBuilder("# 会话 ").append(s.id).append("\n\n");
            sb.append("工作区：").append(s.workspace).append("　模式：").append(s.mode)
                    .append("　模型：").append(s.modelName).append("\n\n");
            synchronized (s.history) {
                for (var msg : s.history) {
                    sb.append("## ").append(msg.role).append("\n\n");
                    if (msg.hasToolCalls()) {
                        sb.append("```\n").append(Json.write(msg.toolCalls)).append("\n```\n\n");
                    }
                    String text = msg.content == null ? "" : msg.content;
                    sb.append(text.length() > 4000 ? text.substring(0, 4000) + "\n…（摘要截断，全文见 jsonl）" : text)
                            .append("\n\n");
                }
            }
            Files.writeString(target, sb.toString());
            return Command.Result.ok("已导出：" + target + "（" + Files.size(target) + " 字节，不含 thinking 增量）\n"
                    + "[提示] 含工具结果原文，可能有敏感内容。", Map.of("path", target.toString()));
        } catch (Exception e) {
            return Command.Result.fail("导出失败：" + e.getMessage());
        }
    }

    void bind(CommandRegistry registry) {
        this.commands = registry;
    }
}