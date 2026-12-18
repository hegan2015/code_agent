package com.codeagent.web;

import com.codeagent.agent.AgentLoop;
import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionEventBus;
import com.codeagent.agent.SessionManager;
import com.codeagent.agent.SessionState;
import com.codeagent.checkpoint.CheckpointService;
import com.codeagent.command.Command;
import com.codeagent.command.CommandRegistry;
import com.codeagent.config.AppProps;
import com.codeagent.context.CostAccountant;
import com.codeagent.git.GitService;
import com.codeagent.permission.PermissionMode;
import com.codeagent.store.SessionStore;
import com.codeagent.subagent.WorktreeManager;
import com.codeagent.tool.builtin.TaskLedger;
import com.codeagent.tool.builtin.TodoListTool;
import com.codeagent.util.Json;
import com.codeagent.util.Money;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 会话生命周期、对话输入、审批/提问、设置、命令、检查点、git 与工作树。 */
@RestController
@RequestMapping("/api")
public class SessionController {

    private static final Logger log = LoggerFactory.getLogger(SessionController.class);

    private final SessionManager sessions;
    private final AgentLoop loop;
    private final SseHub hub;
    private final SessionEventBus bus;
    private final CommandRegistry commands;
    private final SessionStore store;
    private final AppProps props;
    private final CheckpointService checkpoints;
    private final GitService git;
    private final WorktreeManager worktrees;
    private final CostAccountant accountant;

    public SessionController(SessionManager sessions, AgentLoop loop, SseHub hub, SessionEventBus bus,
                             CommandRegistry commands, SessionStore store, AppProps props,
                             CheckpointService checkpoints,
                             GitService git, WorktreeManager worktrees,
                             CostAccountant accountant) {
        this.sessions = sessions;
        this.loop = loop;
        this.hub = hub;
        this.bus = bus;
        this.commands = commands;
        this.store = store;
        this.props = props;
        this.checkpoints = checkpoints;
        this.git = git;
        this.worktrees = worktrees;
        this.accountant = accountant;
    }

    @PostMapping("/sessions")
    public Map<String, Object> create(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        AgentSession s = sessions.create(str(b.get("workspace")), str(b.get("mode")), str(b.get("model")),
                str(b.get("isolation")));
        hub.attach(s.id);
        return loop.snapshot(s);
    }

    @GetMapping("/sessions")
    public Map<String, Object> list() {
        List<Map<String, Object>> live = new ArrayList<>();
        Set<String> liveIds = new HashSet<>();
        for (AgentSession s : sessions.all()) {
            if (s.subagentType != null || s.id.startsWith("task_")) {
                continue;
            }
            liveIds.add(s.id);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("session_id", s.id);
            m.put("title", s.title);
            m.put("created_at", s.createdAt);
            m.put("updated_at", lastActivity(s));
            m.put("parent_id", s.parentId);
            m.put("state", s.state.name());
            m.put("waiting_workspace_lock", s.waitingWorkspaceLock);
            m.put("mode", s.mode.name());
            m.put("model", s.modelName);
            m.put("workspace", s.workspace.toString());
            m.put("isolated", s.worktreePath != null);
            if (s.worktreePath != null) {
                m.put("root", s.worktreePath.toString());
                m.put("worktree_branch", s.worktreeBranch);
            }
            m.put("rounds", s.rounds.get());
            m.put("cost", s.totalCost());
            Map<String, Object> costView = accountant.summary(s);
            m.put("cost_currency", costView.get("display_currency") != null
                    ? costView.get("display_currency") : costView.get("currency"));
            m.put("cost_display", costView.get("display_cost_total"));
            m.put("cost_converted", costView.get("display_converted"));
            m.put("depth", s.depth);
            m.put("team_id", s.teamId);
            m.put("pending_approvals", s.approvals.values().stream()
                    .filter(r -> "pending".equals(r.status)).count());
            m.put("pending_questions", s.questions.values().stream()
                    .filter(r -> "pending".equals(r.status)).count());
            m.put("meta", store.readMeta(s.id));
            live.add(m);
        }
        List<Map<String, Object>> persisted = store.list().stream()
                .filter(row -> !liveIds.contains(String.valueOf(row.get("session_id"))))
                .filter(SessionController::visibleSessionRow)
                .map(SessionController::withUpdatedAt)
                .map(this::withSummary)
                .toList();
        return Map.of("live", live, "persisted", persisted,
                "archived", store.listArchived().stream()
                        .filter(SessionController::visibleSessionRow)
                        .map(this::withSummary)
                        .toList());
    }

    /** 暂停/归档会话补金额、轮次、模型：列表行原本只有标题与大小，卡片金额恒为 0。 */
    private Map<String, Object> withSummary(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>(row);
        try {
            m.putAll(store.summary(String.valueOf(row.get("session_id"))));
        } catch (Exception e) {
            log.debug("session summary join fail msg={}", e.getMessage());
        }
        return m;
    }

    /** 最近活动时间：轨迹文件 mtime 与创建时间取大者（token/thinking 增量不落盘，不影响结算后的 mtime）。 */
    private long lastActivity(AgentSession s) {
        try {
            Path f = store.file(s.id);
            if (Files.exists(f)) {
                return Math.max(s.createdAt, Files.getLastModifiedTime(f).toMillis());
            }
        } catch (Exception e) {
            log.debug("session mtime read fail msg={}", e.getMessage());
        }
        return s.createdAt;
    }

    private static Map<String, Object> withUpdatedAt(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>(row);
        Object modified = row.get("modified");
        if (modified != null) {
            try {
                m.put("updated_at", Instant.parse(String.valueOf(modified)).toEpochMilli());
            } catch (Exception e) {
                log.debug("modified parse fail msg={}", e.getMessage());
            }
        }
        return m;
    }

    private static boolean visibleSessionRow(Map<String, Object> row) {
        return !String.valueOf(row.getOrDefault("session_id", "")).startsWith("task_");
    }

    @GetMapping("/sessions/{id}")
    public Map<String, Object> get(@PathVariable String id) {
        return loop.snapshot(sessions.get(id));
    }

    /** 置顶 / 自定义分组 / 未读标记。合并写入 meta 侧车，归档随迁。 */
    @PostMapping("/sessions/{id}/meta")
    public Map<String, Object> meta(@PathVariable String id, @RequestBody Map<String, Object> body) {
        boolean known = sessions.all().stream().anyMatch(s -> s.id.equals(id))
                || store.list().stream().anyMatch(r -> id.equals(r.get("session_id")))
                || store.listArchived().stream().anyMatch(r -> id.equals(r.get("session_id")));
        if (!known) {
            throw new IllegalArgumentException("无此会话：" + id);
        }
        Map<String, Object> meta = new LinkedHashMap<>(store.readMeta(id));
        if (body.containsKey("pinned")) {
            meta.put("pinned", Boolean.TRUE.equals(body.get("pinned")));
        }
        if (body.containsKey("unread")) {
            meta.put("unread", Boolean.TRUE.equals(body.get("unread")));
        }
        if (body.containsKey("group")) {
            String g = str(body.get("group"));
            if (g.length() > 40) {
                throw new IllegalArgumentException("分组名最长 40 字符");
            }
            if (g.isBlank()) {
                meta.remove("group");
            } else {
                meta.put("group", g);
            }
        }
        if (body.containsKey("order")) {
            Object o = body.get("order");
            if (o == null) {
                meta.remove("order");
            } else if (o instanceof Number n && Double.isFinite(n.doubleValue())) {
                meta.put("order", n.doubleValue());
            } else {
                throw new IllegalArgumentException("order 须为有限数值");
            }
        }
        store.saveMeta(id, meta);
        return Map.of("session_id", id, "meta", meta);
    }

    /** 从当前会话（含已归档）派生独立 Side task：沿用原工作区/模式/模型，meta 记 side_of 关联。 */
    @PostMapping("/sessions/{id}/side-task")
    public Map<String, Object> sideTask(@PathVariable String id,
                                        @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        String workspace;
        String mode;
        String model;
        String sourceTitle;
        AgentSession live = sessions.all().stream().filter(x -> x.id.equals(id)).findFirst().orElse(null);
        if (live != null) {
            workspace = live.workspace.toString();
            mode = live.mode.name();
            model = live.modelName;
            sourceTitle = live.title;
        } else {
            boolean known = store.list().stream().anyMatch(r -> id.equals(r.get("session_id")))
                    || store.listArchived().stream().anyMatch(r -> id.equals(r.get("session_id")));
            if (!known) {
                throw new IllegalArgumentException("无此会话：" + id);
            }
            SessionStore.Restored r = store.restore(id);
            workspace = r.workspace();
            mode = r.mode();
            model = r.model();
            sourceTitle = store.readTitle(id);
        }
        AgentSession s = sessions.create(workspace, mode, model, null);
        hub.attach(s.id);
        String title = str(b.get("title"));
        if (title == null || title.isBlank()) {
            String base = sourceTitle == null || sourceTitle.isBlank() ? id : sourceTitle;
            title = "Side task · " + base;
        }
        title = title.trim();
        if (title.length() > 80) {
            title = title.substring(0, 80);
        }
        s.title = title;
        store.saveTitle(s.id, title);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("side_of", id);
        if (sourceTitle != null && !sourceTitle.isBlank()) {
            meta.put("side_of_title", sourceTitle);
        }
        store.saveMeta(s.id, meta);
        Map<String, Object> out = new LinkedHashMap<>(loop.snapshot(s));
        out.put("side_of", id);
        out.put("meta", meta);
        return out;
    }

    @GetMapping(value = "/sessions/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String id,
                             @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
                             @RequestParam(value = "last_event_id", required = false) String query) {
        AgentSession session;
        try {
            session = sessions.get(id);
        } catch (IllegalArgumentException e) {
            // 会话不在内存：SSE 的 Accept 是 text/event-stream，抛出去错误处理器写不了 JSON
            // 会退化成 500 空响应，客户端只能盲重试。回一帧 session_gone 后正常结束。
            return gone(id, e.getMessage());
        }
        List<String> pendingApprovals = session.approvals.values().stream()
                .filter(r -> "pending".equals(r.status))
                .map(r -> r.requestId)
                .toList();
        List<String> pendingQuestions = session.questions.values().stream()
                .filter(r -> "pending".equals(r.status))
                .map(r -> r.requestId)
                .toList();
        // 断线重连时浏览器自动带 Last-Event-ID 头（环形数字），客户端同时用 query 传 f<轨迹序号>。
        // f 序号跨后端重启稳定，优先用它，否则重启后会被数字 id 拖进整段回放（可见闪屏）
        String resume = lastEventId;
        if (query != null && query.startsWith("f")) {
            resume = query;
        }
        return hub.open(id, resume, pendingApprovals, pendingQuestions);
    }

    /** 会话不在内存时给 SSE 一个明确的收尾帧，客户端据此停止重连并提示重新加载。 */
    private SseEmitter gone(String id, String message) {
        SseEmitter em = new SseEmitter(0L);
        try {
            em.send(SseEmitter.event().name("session_gone").data(Json.write(Map.of(
                    "code", "E_SESSION_NOT_FOUND",
                    "session_id", id,
                    "message", message == null ? "" : message,
                    "recoverable", false))));
        } catch (IOException e) {
            log.debug("sse error frame send fail msg={}", e.getMessage());
        }
        em.complete();
        return em;
    }

    @PostMapping("/sessions/{id}/message")
    public Map<String, Object> message(@PathVariable String id, @RequestBody Map<String, Object> body) {
        List<String> images = body.get("images") instanceof List<?> l
                ? l.stream().map(String::valueOf).toList() : List.of();
        boolean high = "HIGH".equalsIgnoreCase(str(body.get("priority"))) || Boolean.TRUE.equals(body.get("steer"));
        return sessions.submit(id, str(body.get("text")), high, images);
    }

    @PatchMapping("/sessions/{id}/queue/{queueId}")
    public Map<String, Object> updateQueued(@PathVariable String id, @PathVariable String queueId,
                                            @RequestBody Map<String, Object> body) {
        return sessions.updateQueued(id, queueId, str(body.get("text")));
    }

    @PostMapping("/sessions/{id}/queue/{queueId}/promote")
    public Map<String, Object> promoteQueued(@PathVariable String id, @PathVariable String queueId) {
        return sessions.promoteQueued(id, queueId);
    }

    @DeleteMapping("/sessions/{id}/queue/{queueId}")
    public Map<String, Object> removeQueued(@PathVariable String id, @PathVariable String queueId) {
        return sessions.removeQueued(id, queueId);
    }

    @PostMapping("/sessions/{id}/interrupt")
    public Map<String, Object> interrupt(@PathVariable String id) {
        sessions.interrupt(id);
        return Map.of("session_id", id, "interrupted", true,
                "note", "已请求中断；挂起审批按拒绝处理，后台进程需 DELETE 会话才强杀");
    }

    @DeleteMapping("/sessions/{id}")
    public Map<String, Object> cancel(@PathVariable String id) {
        boolean archived = sessions.cancel(id);
        hub.detach(id);
        return Map.of("session_id", id, "cancelled", true, "archived", archived);
    }

    /** 归档：轨迹移入 sessions/archive/。仍在册的会话须先 DELETE 结束，避免运行中轨迹被移走。 */
    @PostMapping("/sessions/{id}/archive")
    public Map<String, Object> archive(@PathVariable String id) {
        boolean live = sessions.all().stream().anyMatch(s -> s.id.equals(id));
        if (live) {
            throw new IllegalStateException("会话仍在册（可能运行中），请先 DELETE 结束再归档：" + id);
        }
        store.archive(id);
        return Map.of("session_id", id, "archived", true);
    }

    @PostMapping("/sessions/{id}/unarchive")
    public Map<String, Object> unarchive(@PathVariable String id) {
        store.unarchive(id);
        return Map.of("session_id", id, "archived", false);
    }

    /** 永久删除归档，不可恢复。会话隔离的任务台账与执行步骤一并清理。 */
    @DeleteMapping("/archive/{id}")
    public Map<String, Object> deleteArchived(@PathVariable String id) {
        String workspace = null;
        for (Map<String, Object> row : store.listArchived()) {
            if (id.equals(row.get("session_id")) && row.get("workspace") instanceof String ws) {
                workspace = ws;
                break;
            }
        }
        store.deleteArchived(id);
        if (workspace != null) {
            try {
                TaskLedger.clear(Path.of(workspace), id);
                TodoListTool.clear(Path.of(workspace), id);
            } catch (Exception e) {
                log.debug("archived task cleanup fail session={} msg={}", id, e.getMessage());
            }
        }
        return Map.of("session_id", id, "deleted", true);
    }

    /** 会话任务台账：跨轮稳定、可追溯的需求任务清单。 */
    @GetMapping("/sessions/{id}/task-ledger")
    public Map<String, Object> taskLedger(@PathVariable String id) {
        AgentSession s = sessions.get(id);
        TaskLedger.Ledger led = TaskLedger.load(s.workspace, s.id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("session_id", s.id);
        out.put("rev", led.rev());
        out.put("tasks", led.tasks());
        out.put("warning", led.warning());
        return out;
    }

    /** 任务监控：本会话后台进程与 SubAgent 的统一进展清单。 */
    @GetMapping("/sessions/{id}/tasks")
    public List<Map<String, Object>> tasks(@PathVariable String id) {
        AgentSession s = sessions.get(id);
        List<Map<String, Object>> out = new ArrayList<>();
        for (AgentSession.BackgroundTask t : s.tasks.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", "bash");
            m.put("task_id", t.taskId);
            m.put("command", t.command);
            m.put("status", t.status);
            m.put("exit_code", t.exitCode);
            m.put("lost", t.lost);
            m.put("started_at", t.startedAt);
            m.put("elapsed_ms", System.currentTimeMillis() - t.startedAt);
            m.put("log_file", t.logFile == null ? null : t.logFile.toString());
            out.add(m);
        }
        for (Map<String, Object> snapshot : s.subagentTaskSnapshots()) {
            Map<String, Object> m = new LinkedHashMap<>(snapshot);
            m.put("kind", "subagent");
            out.add(m);
        }
        return out;
    }

    @GetMapping("/sessions/{id}/approvals")
    public List<Map<String, Object>> approvals(@PathVariable String id) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AgentSession.ApprovalRequest r : sessions.get(id).approvals.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("request_id", r.requestId);
            m.put("tool", r.tool);
            m.put("args", r.args);
            m.put("reason", r.reason);
            m.put("detail", r.detail);
            m.put("status", r.status);
            m.put("decision", r.decision);
            m.put("by", r.by);
            m.put("scope", r.scope);
            m.put("expires_at", r.expiresAt);
            out.add(m);
        }
        return out;
    }

    @PostMapping("/sessions/{id}/approvals/{requestId}")
    public Map<String, Object> approve(@PathVariable String id, @PathVariable String requestId,
                                       @RequestBody Map<String, Object> body) {
        return sessions.resolveApproval(id, requestId, str(body.get("decision")),
                str(body.get("scope")), str(body.get("reason")));
    }

    @GetMapping("/sessions/{id}/questions")
    public List<Map<String, Object>> questions(@PathVariable String id) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AgentSession.QuestionRequest r : sessions.get(id).questions.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("request_id", r.requestId);
            m.put("session_id", r.requestedBy == null ? id : r.requestedBy.ownerSession().id);
            m.put("requester_session_id", r.requestedBy == null ? id : r.requestedBy.id);
            m.put("questions", r.questions);
            m.put("status", r.status);
            m.put("by", r.by);
            m.put("answers", r.answers);
            m.put("note", r.note);
            m.put("requested_at", r.requestedAt);
            m.put("expires_at", r.expiresAt);
            out.add(m);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    @PostMapping("/sessions/{id}/questions/{requestId}")
    public Map<String, Object> answerQuestion(@PathVariable String id, @PathVariable String requestId,
                                              @RequestBody Map<String, Object> body) {
        List<Map<String, Object>> answers = new ArrayList<>();
        if (body.get("answers") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    answers.add((Map<String, Object>) m);
                }
            }
        }
        return sessions.resolveQuestion(id, requestId, answers);
    }

    @PostMapping("/sessions/{id}/title")
    public Map<String, Object> rename(@PathVariable String id, @RequestBody Map<String, Object> body) {
        AgentSession s = sessions.get(id);
        String t = str(body.get("title"));
        if (t == null || t.isBlank()) {
            throw new IllegalArgumentException("标题不能为空");
        }
        t = t.trim();
        if (t.length() > 80) {
            t = t.substring(0, 80);
        }
        s.title = t;
        store.saveTitle(id, t);
        return Map.of("session_id", id, "title", t);
    }

    @GetMapping("/sessions/{id}/settings")
    public Map<String, Object> settings(@PathVariable String id) {
        AgentSession s = sessions.get(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("session_id", s.id);
        m.put("title", s.title);
        m.put("mode", s.mode.name());
        m.put("model", s.modelName);
        m.put("approval_timeout_ms", s.approvalTimeoutMs != null ? s.approvalTimeoutMs : props.getApprovalTimeoutMs());
        m.put("approval_timeout_default_ms", props.getApprovalTimeoutMs());
        m.put("approval_timeout_overridden", s.approvalTimeoutMs != null);
        Object maxRounds = s.extra.get("max_rounds");
        m.put("max_rounds", maxRounds instanceof Number n ? n.intValue() : props.getMaxRounds());
        m.put("max_rounds_default", props.getMaxRounds());
        m.put("max_rounds_overridden", maxRounds != null);
        m.put("hard_cost", s.hardCost);
        m.put("allow_rules", new ArrayList<>(s.allowRules));
        m.put("ask_rules", new ArrayList<>(s.askRules));
        m.put("deny_rules", new ArrayList<>(s.denyRules));
        m.put("headless", props.isHeadless());
        return m;
    }

    @PostMapping("/sessions/{id}/settings")
    public Map<String, Object> updateSettings(@PathVariable String id, @RequestBody Map<String, Object> body) {
        AgentSession s = sessions.get(id);
        if (body.containsKey("approval_timeout_ms")) {
            Object v = body.get("approval_timeout_ms");
            if (v == null) {
                s.approvalTimeoutMs = null;
            } else {
                long ms = Long.parseLong(String.valueOf(v));
                if (ms < 1000 || ms > 3_600_000) {
                    throw new IllegalArgumentException("审批超时需在 1000~3600000ms 之间");
                }
                s.approvalTimeoutMs = ms;
            }
        }
        if (body.containsKey("max_rounds")) {
            Object v = body.get("max_rounds");
            if (v == null) {
                s.extra.remove("max_rounds");
            } else {
                int rounds = Integer.parseInt(String.valueOf(v));
                if (rounds < 20 || rounds > 1000) {
                    throw new IllegalArgumentException("轮次上限需在 20~1000 之间");
                }
                s.extra.put("max_rounds", rounds);
            }
        }
        if (body.containsKey("hard_cost")) {
            BigDecimal parsed = Money.of(body.get("hard_cost"));
            if (parsed == null) {
                throw new IllegalArgumentException("hard_cost 须为数值");
            }
            s.hardCost = parsed;
        }
        replaceRules(s.allowRules, body.get("allow_rules"));
        replaceRules(s.askRules, body.get("ask_rules"));
        replaceRules(s.denyRules, body.get("deny_rules"));
        return settings(id);
    }

    private void replaceRules(List<String> target, Object v) {
        if (!(v instanceof List<?> l)) {
            return;
        }
        List<String> parsed = new ArrayList<>();
        for (Object o : l) {
            String r = str(o);
            if (r != null && !r.isBlank()) {
                parsed.add(r.trim());
            }
        }
        synchronized (target) {
            target.clear();
            target.addAll(parsed);
        }
    }

    /** 就地加载历史会话（原 id 续写），界面「加载」按钮入口；不产生 /resume 式副本。 */
    @PostMapping("/sessions/{id}/reload")
    public Map<String, Object> reload(@PathVariable String id) {
        AgentSession s = sessions.reload(id);
        hub.attach(s.id);
        Map<String, Object> out = new LinkedHashMap<>(loop.snapshot(s));
        out.put("reload_warnings", s.extra.getOrDefault("reload_warnings", List.of()));
        out.put("reload_incomplete", s.extra.getOrDefault("reload_incomplete", false));
        return out;
    }

    @PostMapping("/sessions/{id}/resume")
    public Map<String, Object> resume(@PathVariable String id, @RequestBody Map<String, Object> body) {
        String source = str(body.get("source_id"));
        if (source == null) {
            throw new IllegalArgumentException("source_id 必填：要恢复的历史会话 id");
        }
        Map<String, Object> r = sessions.resume(source, sessions.get(id));
        hub.attach(id);
        return r;
    }

    @GetMapping("/commands")
    public Map<String, Object> commandCatalog(@RequestParam("session_id") String id) {
        AgentSession s = sessions.get(id);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Command c : commands.catalog(s).values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", c.name());
            m.put("description", c.description());
            m.put("argument_hint", c.argumentHint());
            m.put("kind", c.kind().name());
            m.put("source", c.source());
            m.put("allowed_while_running", c.allowedWhileRunning());
            m.put("needs_confirm", c.needsConfirm());
            out.add(m);
        }
        return Map.of("commands", out, "warnings", commands.warnings());
    }

    /**
     * 命令派发。控制类由宿主执行：不进循环、不耗 token、不产生 result 事件（§7.5 不变式二），
     * 但必须留审计痕迹（command_result 落轨迹）。提示类只展开为用户文本后走正常输入。
     */
    @PostMapping("/sessions/{id}/commands")
    public Map<String, Object> command(@PathVariable String id, @RequestBody Map<String, Object> body) {
        AgentSession s = sessions.get(id);
        String input = str(body.get("input"));
        if (input == null || !input.startsWith("/")) {
            throw new IllegalArgumentException("命令必须以 / 开头，收到：" + input);
        }
        String[] parts = input.substring(1).split("\\s+", 2);
        String name = parts[0];
        String args = parts.length > 1 ? parts[1] : "";
        Command c = commands.catalog(s).get(name);
        if (c == null) {
            throw new IllegalArgumentException("未知命令 /" + name + "。用 /help 查看可用命令");
        }
        boolean running = s.state == SessionState.RUNNING || s.state == SessionState.AWAITING_APPROVAL;
        if (running && !c.allowedWhileRunning()) {
            throw new IllegalStateException("命令 /" + name + " 不允许在运行中执行，请先 Esc 中断或等本轮结束");
        }
        boolean confirmed = Boolean.TRUE.equals(body.get("confirm"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("command", name);
        out.put("kind", c.kind().name());
        if (c.kind() == Command.Kind.CONTROL) {
            Command.Result r = c.handler().handle(s, args, confirmed);
            out.put("ok", r.ok());
            out.put("text", r.text());
            out.put("data", r.data());
            out.put("audited", true);
            bus.emit(id, "command_result", out);
            return out;
        }
        CommandRegistry.Expanded ex = commands.expand(s, c, args);
        out.put("ok", true);
        out.put("warnings", ex.warnings());
        out.put("expanded", true);
        bus.emit(id, "command_result", out);
        out.put("submit", sessions.submit(id, ex.text(), false, List.of()));
        return out;
    }

    /** 检查点清单：按全局轮次分组，供回退界面选择。 */
    @GetMapping("/sessions/{id}/checkpoints")
    public Map<String, Object> checkpointList(@PathVariable String id) {
        AgentSession s = sessions.get(id);
        return Map.of("session_id", id, "checkpoints", checkpoints.list(s.id));
    }

    /** 某一轮某个文件的写前快照内容：回退前先看差异。 */
    @GetMapping("/sessions/{id}/checkpoints/{round}/content")
    public Map<String, Object> checkpointContent(@PathVariable String id, @PathVariable String round,
                                                 @RequestParam(name = "path") String path) {
        AgentSession s = sessions.get(id);
        int r;
        try {
            r = Integer.parseInt(round);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("轮次必须是整数：" + round);
        }
        return checkpoints.content(s.id, r, path);
    }

    /** 工作区 vs HEAD 的逐文件前后内容，供客户端渲染全量 diff。 */
    @GetMapping("/sessions/{id}/git/diff")
    public Map<String, Object> gitDiff(@PathVariable String id,
                                       @RequestParam(name = "path", required = false) String path) {
        AgentSession s = sessions.get(id);
        return git.diff(s.root(), path);
    }

    /** 截图清单：只列 home/screenshots/<会话>/ 下的 png。 */
    @GetMapping("/sessions/{id}/screenshots")
    public Map<String, Object> screenshotList(@PathVariable String id) throws Exception {
        String safe = id.replaceAll("[^A-Za-z0-9_-]", "_");
        Path dir = Path.of(props.getHome(), "screenshots", safe).toAbsolutePath().normalize();
        List<Map<String, Object>> out = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (var st = Files.list(dir)) {
                for (Path f : st.filter(p -> p.getFileName().toString().endsWith(".png")).sorted().toList()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", f.getFileName().toString());
                    m.put("bytes", Files.size(f));
                    m.put("modified", Files.getLastModifiedTime(f).toMillis());
                    out.add(m);
                }
            }
        }
        return Map.of("session_id", id, "screenshots", out);
    }

    /** 回退：恢复 from_round 及之后所有写前快照。运行中拒绝，避免与写入竞争。 */
    @PostMapping("/sessions/{id}/checkpoints/{round}/revert")
    public Map<String, Object> revert(@PathVariable String id, @PathVariable String round) {
        AgentSession s = sessions.get(id);
        if (s.state == SessionState.RUNNING || s.state == SessionState.AWAITING_APPROVAL) {
            throw new IllegalStateException("会话正在运行，无法回退；请先中断或等本轮结束");
        }
        int from;
        try {
            from = Integer.parseInt(round);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("轮次必须是整数：" + round);
        }
        if (from < 1) {
            throw new IllegalArgumentException("轮次必须大于 0");
        }
        Map<String, Object> out = checkpoints.revert(s, from);
        bus.emit(id, "checkpoint_reverted", out);
        return out;
    }

    /** 勾选文件提交/推送：路径与说明全部校验，执行过程逐步回传。 */
    @PostMapping("/sessions/{id}/git/commit")
    public Map<String, Object> gitCommit(@PathVariable String id, @RequestBody Map<String, Object> body) {
        AgentSession s = sessions.get(id);
        List<String> files = body.get("files") instanceof List<?> l
                ? l.stream().map(String::valueOf).toList() : List.of();
        boolean push = Boolean.TRUE.equals(body.get("push")) || "true".equalsIgnoreCase(str(body.get("push")));
        Map<String, Object> out = git.commit(s.root(), files, str(body.get("message")), push);
        bus.emit(id, "git_commit", out);
        return out;
    }

    /** 当前会话的隔离工作树状态；未启用时 enabled=false。 */
    @GetMapping("/sessions/{id}/worktree")
    public Map<String, Object> worktreeInfo(@PathVariable String id) {
        return worktrees.sessionInfo(sessions.get(id));
    }

    /** 合并隔离工作树到主工作区（需主工作区干净；冲突中止，不留半合并）。 */
    @PostMapping("/sessions/{id}/worktree/merge")
    public Map<String, Object> worktreeMerge(@PathVariable String id,
                                             @RequestBody(required = false) Map<String, Object> body) {
        AgentSession s = sessions.get(id);
        Map<String, Object> out = worktrees.mergeSession(s, body == null ? null : str(body.get("message")));
        bus.emit(id, "worktree", out);
        return out;
    }

    /** 丢弃隔离工作树与分支：有改动或未合并提交时必须 force=true。 */
    @PostMapping("/sessions/{id}/worktree/discard")
    public Map<String, Object> worktreeDiscard(@PathVariable String id,
                                               @RequestBody(required = false) Map<String, Object> body) {
        AgentSession s = sessions.get(id);
        boolean force = body != null && (Boolean.TRUE.equals(body.get("force"))
                || "true".equalsIgnoreCase(str(body.get("force"))));
        Map<String, Object> out = worktrees.discardSession(s, force);
        bus.emit(id, "worktree", out);
        return out;
    }

    /** 计划确认：PLAN → ASK 由用户显式点击触发，然后立即提交执行指令。 */
    @PostMapping("/sessions/{id}/plan/approve")
    public Map<String, Object> planApprove(@PathVariable String id,
                                           @RequestBody(required = false) Map<String, Object> body) {
        AgentSession s = sessions.get(id);
        if (s.mode != PermissionMode.PLAN) {
            throw new IllegalStateException("当前不是 PLAN 模式（" + s.mode + "），无需确认计划");
        }
        if (s.state == SessionState.RUNNING || s.state == SessionState.AWAITING_APPROVAL) {
            throw new IllegalStateException("会话正在运行，无法确认计划");
        }
        s.mode = PermissionMode.ASK;
        String text = body != null && str(body.get("text")) != null && !str(body.get("text")).isBlank()
                ? str(body.get("text")) : "已确认上一条计划，按计划开始执行。";
        bus.emit(id, "plan_approved", Map.of("session_id", id, "mode", s.mode.name(), "text", text));
        Map<String, Object> submit = sessions.submit(id, text, false, List.of());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("session_id", id);
        out.put("mode", s.mode.name());
        out.put("submit", submit);
        return out;
    }

    /** 浏览器截图回传：仅限 home/screenshots/<会话>/ 下的 png。 */
    @GetMapping("/sessions/{id}/screenshots/{name}")
    public ResponseEntity<byte[]> screenshot(@PathVariable String id, @PathVariable String name) throws Exception {
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,80}\\.png")) {
            throw new IllegalArgumentException("非法截图名：" + name);
        }
        String safe = id.replaceAll("[^A-Za-z0-9_-]", "_");
        Path dir = Path.of(props.getHome(), "screenshots", safe).toAbsolutePath().normalize();
        Path f = dir.resolve(name).normalize();
        if (!f.startsWith(dir) || !Files.isRegularFile(f)) {
            throw new IllegalArgumentException("截图不存在：" + name);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.set("Content-Type", "image/png");
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        return new ResponseEntity<>(Files.readAllBytes(f), headers, HttpStatus.OK);
    }

    /** 用户附图回传：仅限 home/attachments/<会话>/ 下的图片；文件名是内容哈希，可长缓存。 */
    @GetMapping("/sessions/{id}/attachments/{name}")
    public ResponseEntity<byte[]> attachment(@PathVariable String id, @PathVariable String name) throws Exception {
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,80}\\.(png|jpg|jpeg|webp|gif)")) {
            throw new IllegalArgumentException("非法附件名：" + name);
        }
        String safe = id.replaceAll("[^A-Za-z0-9_-]", "_");
        Path dir = Path.of(props.getHome(), "attachments", safe).toAbsolutePath().normalize();
        Path f = dir.resolve(name).normalize();
        if (!f.startsWith(dir) || !Files.isRegularFile(f)) {
            throw new IllegalArgumentException("附件不存在：" + name);
        }
        String type = name.endsWith(".png") ? "image/png"
                : name.endsWith(".gif") ? "image/gif"
                : name.endsWith(".webp") ? "image/webp" : "image/jpeg";
        HttpHeaders headers = new HttpHeaders();
        headers.set("Content-Type", type);
        headers.set("Cache-Control", "max-age=31536000, immutable");
        headers.set("X-Content-Type-Options", "nosniff");
        return new ResponseEntity<>(Files.readAllBytes(f), headers, HttpStatus.OK);
    }

    @GetMapping("/sessions/{id}/export")
    public ResponseEntity<String> export(@PathVariable String id) throws Exception {
        String path = store.export(sessions.get(id), Path.of(props.getHome(), "exports"));
        return ResponseEntity.ok(Json.write(Map.of("file", path)));
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
