package com.codeagent.team;

import com.codeagent.agent.AgentEventListener;
import com.codeagent.agent.AgentLoop;
import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionEventBus;
import com.codeagent.agent.SessionManager;
import com.codeagent.agent.SessionState;
import com.codeagent.agent.StopReason;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.llm.ModelRouter;
import com.codeagent.util.Json;
import com.codeagent.util.Money;
import com.codeagent.util.Threads;
import java.math.BigDecimal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

/**
 * 团队运行态与消息总线（详细设计 §12.4 / §12.6）。
 * 消息在轮次边界注入；同指纹往返 > 3 次阻断；总预算超限 lead 汇总后终止。
 */
@Component
public class TeamRunner {

    private static final Logger log = LoggerFactory.getLogger(TeamRunner.class);

    private final TeamLoader loader;
    private final TeamOwnership ownership;
    private final SessionManager sessions;
    private final SessionEventBus bus;
    private final ModelCatalog models;
    private final ObjectProvider<AgentLoop> loop;
    /** 可选：父会话 auto 时给 default 成员按职责显式选具体模型，避免成员会话拿到虚拟模型名 AUTO。 */
    private volatile ModelRouter router;
    private final ExecutorService pool = Threads.virtual("team-run");

    private final Map<String, TeamLoader.Team> teams = new ConcurrentHashMap<>();
    private final Map<String, Map<String, AgentSession>> members = new ConcurrentHashMap<>();
    private final Map<String, String> parentOf = new ConcurrentHashMap<>();
    private final Map<String, Integer> sentCount = new ConcurrentHashMap<>();
    private final Map<String, Integer> fingerprints = new ConcurrentHashMap<>();
    private final Map<String, Boolean> terminated = new ConcurrentHashMap<>();
    /** 每成员一个轮次边界查闸订阅；团队终止时摘除，避免泄漏与重复触发。 */
    private final Map<String, Map<String, AgentEventListener>> budgetWatchers = new ConcurrentHashMap<>();

    public TeamRunner(TeamLoader loader, TeamOwnership ownership, SessionManager sessions,
                      SessionEventBus bus, ModelCatalog models,
                      ObjectProvider<AgentLoop> loop) {
        this.loader = loader;
        this.ownership = ownership;
        this.sessions = sessions;
        this.bus = bus;
        this.models = models;
        this.loop = loop;
    }

    @Autowired(required = false)
    public void setRouter(ModelRouter router) {
        this.router = router;
    }

    public record Started(String teamId, List<String> members, List<String> warnings, String error) {
    }

    public Started start(AgentSession parent, String teamName, String goal) {
        TeamLoader.Loaded l = loader.load(parent, teamName, sessions.context(parent));
        if (l.error() != null) {
            return new Started(null, List.of(), List.of(), l.error());
        }
        TeamLoader.Team def = l.team();
        String teamId = "team_" + UUID.randomUUID().toString().substring(0, 8);
        teams.put(teamId, def);
        parentOf.put(teamId, parent.id);
        Map<String, List<String>> owns = new LinkedHashMap<>();
        Map<String, AgentSession> roster = new LinkedHashMap<>();
        for (TeamLoader.Member m : def.members()) {
            AgentSession ms = new AgentSession(teamId + "_" + m.name(), parent.root(),
                    "default".equals(m.model()) ? memberModel(parent, m) : m.model());
            ms.teamId = teamId;
            ms.memberName = m.name();
            ms.owns.addAll(m.owns());
            ms.mode = parent.mode;
            ms.allowRules.addAll(parent.allowRules);
            ms.denyRules.addAll(parent.denyRules);
            ms.askRules.addAll(parent.askRules);
            ms.depth = parent.depth;
            ms.extra.put("role_prompt", m.rolePrompt());
            ms.extra.put("tool_narrowing", new ArrayList<Object>(List.of(m.tools())));
            ms.extra.put("readonly_memory", true);
            ms.extra.put("max_rounds", 30);
            sessions.register(ms);
            // 金额/token 闸每轮查：只在成员整轮结束后查，单个长轮就能在闸反应过来之前烧穿预算。
            // budget 事件每轮组上下文时发出，超闸即 close 中断该成员（及其余成员）并向父层回执说明
            AgentEventListener watcher = (event, payload) -> {
                if ("budget".equals(event) || "result".equals(event)) {
                    checkBudget(teamId);
                }
            };
            budgetWatchers.computeIfAbsent(teamId, k -> new ConcurrentHashMap<>()).put(m.name(), watcher);
            bus.subscribe(ms.id, watcher);
            roster.put(m.name(), ms);
            owns.put(m.name(), m.owns());
        }
        members.put(teamId, roster);
        ownership.register(teamId, def.lead(), owns);
        deliver(teamId, def.lead(), "[团队总目标]\n" + goal
                + "\n\n你是 lead。按 owns 边界拆解任务，用 TeamMessage 分派并写明验收判据；"
                + "收齐回执后校验再汇总，最后用 TeamClose 终止团队。你不亲自改代码。"
                + "\n默认走最短交付路径：低风险、边界清晰的改动只派「实现+自检」，不额外加评审/验收阶段；"
                + "确需评审时与验收并行分派，不串行等待。已跑通的验收证据在工作区未变更时直接复用"
                + "（VerifyItem 会自动复用，不重跑）；返工后只复检受影响的项，不全员重跑。");
        String goalBrief = goal == null ? "-" : goal.replaceAll("\\s+", " ").trim();
        if (goalBrief.length() > 120) {
            goalBrief = goalBrief.substring(0, 120) + "…";
        }
        log.info("team start team={} name={} lead={} members={} warnings={} goal={}",
                teamId, def.name(), def.lead(), roster.keySet(), def.warnings().size(), goalBrief);
        return new Started(teamId, new ArrayList<>(roster.keySet()), def.warnings(), null);
    }

    public String teamIdOf(AgentSession s) {
        return s.teamId;
    }

    /** default 成员的模型：父显式模型照旧继承；父为 auto 时按职责显式路由到具体模型。 */
    private String memberModel(AgentSession parent, TeamLoader.Member m) {
        if (!ModelCatalog.AUTO.equals(parent.modelName)) {
            return parent.modelName;
        }
        int occ = parent.extra.get("auto_occupancy") instanceof Number n ? n.intValue() : 0;
        try {
            if (router != null) {
                ModelRouter.Decision d;
                if (isPlanMember(m)) {
                    d = router.routeStrong(parent, occ, Set.of());
                } else if (isReadOnlyMember(m)) {
                    d = router.routeReadOnly(parent, occ, Set.of());
                } else {
                    d = router.route(parent, occ, Set.of());
                }
                if (d != null && d.model() != null && !"local-stub".equals(d.model())) {
                    return d.model();
                }
            }
        } catch (RuntimeException e) {
            log.debug("team member route fallback member={} msg={}", m.name(), e.getMessage());
        }
        String fallback = parent.lastModelUsed;
        if (fallback == null || fallback.isBlank() || ModelCatalog.AUTO.equals(fallback)) {
            fallback = models.strongDefault();
        }
        return fallback == null || fallback.isBlank() ? "default" : fallback;
    }

    private static boolean isPlanMember(TeamLoader.Member m) {
        String name = m.name() == null ? "" : m.name().toLowerCase();
        return name.contains("plan") || name.contains("architect");
    }

    private static boolean isReadOnlyMember(TeamLoader.Member m) {
        return m.tools() != null && !m.tools().isEmpty()
                && m.tools().stream().allMatch(TeamRunner::isReadOnlyTool);
    }

    /** 名称含写/执行语义的工具视为可写；其余（Read/Grep/Glob/Web 等）按只读看待。 */
    private static boolean isReadOnlyTool(String tool) {
        if (tool == null) {
            return true;
        }
        String t = tool.toLowerCase();
        return !(t.contains("write") || t.contains("edit") || t.contains("patch")
                || t.contains("delete") || t.contains("move") || t.startsWith("bash")
                || t.startsWith("shell") || t.contains("terminal") || t.startsWith("exec")
                || t.contains("teammessage") || t.contains("teamclose"));
    }

    public TeamLoader.Team definition(String teamId) {
        return teams.get(teamId);
    }

    public Map<String, AgentSession> roster(String teamId) {
        return members.getOrDefault(teamId, Map.of());
    }

    /** 投递：写收件箱，在目标成员的下一个轮次边界注入。 */
    public String send(AgentSession from, String to, String subject, String body, boolean expectsReply) {
        String teamId = from.teamId;
        TeamLoader.Team def = teams.get(teamId);
        if (def == null) {
            return "团队已解散：" + teamId;
        }
        if (Boolean.TRUE.equals(terminated.get(teamId))) {
            return "团队已终止，不再投递消息";
        }
        Map<String, AgentSession> roster = members.get(teamId);
        List<String> targets = new ArrayList<>();
        if ("all".equals(to)) {
            for (String n : roster.keySet()) {
                if (!n.equals(from.memberName)) {
                    targets.add(n);
                }
            }
        } else if (roster.containsKey(to)) {
            targets.add(to);
        } else {
            return "无此成员：" + to + "。成员：" + roster.keySet();
        }
        String fp = teamId + "|" + from.memberName + "|" + to + "|" + subject;
        int round = fingerprints.merge(fp, 1, Integer::sum);
        if (round > 3) {
            return "环路防护触发：同指纹（" + from.memberName + "→" + to + "，主题 " + subject
                    + "）已往返 " + round + " 次，已阻断并上报 lead。请收敛讨论，不要互相客套刷屏。";
        }
        int sent = sentCount.merge(teamId + "|" + from.memberName, 1, Integer::sum);
        if (sent > def.limits().maxMessagesPerMember()) {
            return "成员 " + from.memberName + " 消息数已达上限 " + def.limits().maxMessagesPerMember()
                    + "，拒绝发送。请 lead 收敛讨论。";
        }
        String text = "[来自 " + from.memberName + " 的团队消息] 主题：" + subject + "\n" + body
                + (expectsReply ? "\n（对方期望回复）" : "");
        for (String t : targets) {
            deliver(teamId, t, text);
        }
        return "已投递给 " + targets + "（在各自轮次边界注入）"
                + (expectsReply ? "。expects_reply 有 120s 超时，超时回 fail 而非死等。" : "");
    }

    private void deliver(String teamId, String member, String text) {
        AgentSession target = members.get(teamId).get(member);
        if (target == null) {
            return;
        }
        if (target.state == SessionState.RUNNING || target.state == SessionState.AWAITING_APPROVAL) {
            target.queue.add(AgentSession.UserInput.queued(text, true, List.of()));
            return;
        }
        pool.submit(() -> {
            loop.getObject().run(target, text);
            checkBudget(teamId);
        });
    }

    /** 团队总量硬闸：token / 金额 / 活跃时长，谁先触谁生效。 */
    public void checkBudget(String teamId) {
        TeamLoader.Team def = teams.get(teamId);
        if (def == null || Boolean.TRUE.equals(terminated.get(teamId))) {
            return;
        }
        long tokens = 0;
        BigDecimal money = BigDecimal.ZERO;
        long active = 0;
        for (AgentSession s : members.get(teamId).values()) {
            tokens += s.promptTokens + s.completionTokens;
            money = money.add(s.totalCost());
            active += s.activeMillis();
        }
        String why = null;
        BigDecimal costBudget = def.limits().totalCostBudget();
        if (def.limits().totalTokenBudget() > 0 && tokens >= def.limits().totalTokenBudget()) {
            why = "团队总 token " + tokens + " 触硬闸 " + def.limits().totalTokenBudget();
        } else if (Money.positive(costBudget)
                && money.compareTo(costBudget) >= 0) {
            why = "团队总金额 " + Money.plain(money) + " 触硬闸 "
                    + Money.plain(costBudget);
        } else if (def.limits().totalWallClockMinutes() > 0
                && active >= def.limits().totalWallClockMinutes() * 60_000L) {
            why = "团队活跃时长 " + active + "ms 触硬闸 " + def.limits().totalWallClockMinutes() + " 分钟";
        }
        if (why != null) {
            log.warn("team budget hard limit team={} tokens={} money={} active_ms={} why={}",
                    teamId, tokens, money, active, why);
            close(teamId, why);
        }
    }

    public Map<String, Object> close(String teamId, String reason) {
        TeamLoader.Team def = teams.get(teamId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("team_id", teamId);
        out.put("reason", reason);
        if (def == null) {
            out.put("error", "团队不存在或已解散");
            return out;
        }
        terminated.put(teamId, true);
        Map<String, AgentEventListener> watchers = budgetWatchers.remove(teamId);
        List<Map<String, Object>> summary = new ArrayList<>();
        long tokens = 0;
        BigDecimal money = BigDecimal.ZERO;
        for (Map.Entry<String, AgentSession> e : members.get(teamId).entrySet()) {
            AgentSession s = e.getValue();
            s.interruptRequested.set(true);
            if (watchers != null && watchers.get(e.getKey()) != null) {
                bus.unsubscribe(s.id, watchers.get(e.getKey()));
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("member", e.getKey());
            row.put("rounds", s.rounds.get());
            row.put("prompt_tokens", s.promptTokens);
            row.put("completion_tokens", s.completionTokens);
            row.put("cost", s.totalCost());
            row.put("owns", s.owns);
            summary.add(row);
            tokens += s.promptTokens + s.completionTokens;
            money = money.add(s.totalCost());
        }
        out.put("members", summary);
        out.put("total_tokens", tokens);
        out.put("total_cost", money);
        log.info("team close team={} reason={} members={} total_tokens={} total_cost={}",
                teamId, reason, summary.size(), tokens, money);
        out.put("stop_reason", StopReason.team_terminated.name());
        out.put("status", StopReason.team_terminated.status().name());
        String parentId = parentOf.get(teamId);
        if (parentId != null) {
            bus.emit(parentId, "result", Map.of("status", StopReason.team_terminated.status().name(),
                    "stop_reason", StopReason.team_terminated.name(), "team_summary", out));
            AgentSession parent = sessions.all().stream().filter(x -> x.id.equals(parentId)).findFirst().orElse(null);
            if (parent != null) {
                parent.childCost = parent.childCost.add(money);
                sessions.deliverReceipt(parent, "[团队 " + teamId + " 汇总]\n" + Json.write(out));
            }
        }
        ownership.drop(teamId);
        return out;
    }

    public boolean isLead(AgentSession s) {
        TeamLoader.Team def = teams.get(s.teamId);
        return def != null && def.lead().equals(s.memberName);
    }

    public List<Map<String, Object>> status() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, TeamLoader.Team> e : teams.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("team_id", e.getKey());
            m.put("name", e.getValue().name());
            m.put("lead", e.getValue().lead());
            m.put("members", new ArrayList<>(roster(e.getKey()).keySet()));
            m.put("terminated", Boolean.TRUE.equals(terminated.get(e.getKey())));
            out.add(m);
        }
        return out;
    }
}