package com.codeagent.web;

import com.codeagent.agent.AgentLoop;
import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionEventBus;
import com.codeagent.agent.SessionManager;
import com.codeagent.agent.SessionState;
import com.codeagent.command.Command;
import com.codeagent.command.CommandRegistry;
import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.index.FileIndex;
import com.codeagent.index.VectorIndex;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.llm.ModelRouter;
import com.codeagent.lsp.LspManager;
import com.codeagent.mcp.McpManager;
import com.codeagent.skill.SkillMeta;
import com.codeagent.skill.SkillsLoader;
import com.codeagent.store.SessionStore;
import com.codeagent.team.TeamRunner;
import com.codeagent.tool.builtin.TaskLedger;
import com.codeagent.tool.builtin.TodoListTool;
import com.codeagent.util.Json;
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
import java.util.stream.Stream;

/** HTTP/SSE 传输层。不含任何编排逻辑：一律转交内核（架构红线 1）。 */
@RestController
@RequestMapping("/api")
public class ApiController {

    private final SessionManager sessions;
    private final AgentLoop loop;
    private final SseHub hub;
    private final SessionEventBus bus;
    private final CommandRegistry commands;
    private final SessionStore store;
    private final SkillsLoader skills;
    private final McpManager mcp;
    private final ModelCatalog models;
    private final TeamRunner teams;
    private final AppProps props;
    private final FileIndex fileIndex;
    private final SettingsStore settings;
    private final com.codeagent.checkpoint.CheckpointService checkpoints;
    private final com.codeagent.git.GitService git;
    private final com.codeagent.subagent.WorktreeManager worktrees;
    private final com.codeagent.context.CostAccountant accountant;
    private final VectorIndex vectorIndex;
    private final LspManager lsp;
    private final ModelRouter router;

    public ApiController(SessionManager sessions, AgentLoop loop, SseHub hub, SessionEventBus bus,
                         CommandRegistry commands, SessionStore store, SkillsLoader skills, McpManager mcp,
                         ModelCatalog models, TeamRunner teams, AppProps props, FileIndex fileIndex,
                         SettingsStore settings, com.codeagent.checkpoint.CheckpointService checkpoints,
                         com.codeagent.git.GitService git, com.codeagent.subagent.WorktreeManager worktrees,
                         com.codeagent.context.CostAccountant accountant, VectorIndex vectorIndex,
                         LspManager lsp, ModelRouter router) {
        this.sessions = sessions;
        this.loop = loop;
        this.hub = hub;
        this.bus = bus;
        this.commands = commands;
        this.store = store;
        this.skills = skills;
        this.mcp = mcp;
        this.models = models;
        this.teams = teams;
        this.props = props;
        this.fileIndex = fileIndex;
        this.settings = settings;
        this.checkpoints = checkpoints;
        this.git = git;
        this.worktrees = worktrees;
        this.accountant = accountant;
        this.vectorIndex = vectorIndex;
        this.lsp = lsp;
        this.router = router;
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
                .filter(ApiController::visibleSessionRow)
                .map(ApiController::withUpdatedAt)
                .map(this::withSummary)
                .toList();
        return Map.of("live", live, "persisted", persisted,
                "archived", store.listArchived().stream()
                        .filter(ApiController::visibleSessionRow)
                        .map(this::withSummary)
                        .toList());
    }

    /** 暂停/归档会话补金额、轮次、模型：列表行原本只有标题与大小，卡片金额恒为 0。 */
    private Map<String, Object> withSummary(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>(row);
        try {
            m.putAll(store.summary(String.valueOf(row.get("session_id"))));
        } catch (Exception ignored) {
            // 摘要读不到时保持原行，不影响列表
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
        } catch (Exception ignored) {
            // 读不到元信息就退回创建时间
        }
        return s.createdAt;
    }

    private static Map<String, Object> withUpdatedAt(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>(row);
        Object modified = row.get("modified");
        if (modified != null) {
            try {
                m.put("updated_at", java.time.Instant.parse(String.valueOf(modified)).toEpochMilli());
            } catch (Exception ignored) {
                // modified 非 ISO 时不下发 updated_at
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
        store.saveMeta(id, meta);
        return Map.of("session_id", id, "meta", meta);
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
        if (query != null && query.startsWith("f")) resume = query;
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
        } catch (java.io.IOException ignored) {
            // 对端已断开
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
            } catch (Exception ignored) {
                // 台账/步骤清理失败不影响归档删除结果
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
            s.hardCost = Double.parseDouble(String.valueOf(body.get("hard_cost")));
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

    @GetMapping("/skills")
    public Map<String, Object> skillCatalog(@RequestParam("session_id") String id) {
        AgentSession s = sessions.get(id);
        List<Map<String, Object>> out = new ArrayList<>();
        for (SkillMeta m : skills.scan(s).values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", m.name());
            row.put("description", m.description());
            row.put("scope", m.scope());
            row.put("loaded", s.loadedSkills.contains(m.name()));
            row.put("allowed_tools", m.allowedTools());
            row.put("provides_tools", m.providesTools());
            row.put("resources", m.resources());
            out.add(row);
        }
        return Map.of("skills", out, "resident", skills.l1(s));
    }

    @GetMapping("/mcp")
    public Map<String, Object> mcpStatus() {
        return Map.of("servers", mcp.status(), "warnings", mcp.warnings(),
                "lazy", mcp.lazy(), "tool_count", mcp.toolCount(), "lazy_threshold", mcp.lazyThreshold());
    }

    @PostMapping("/mcp/{server}/reconnect")
    public Map<String, Object> reconnect(@PathVariable String server) {
        return Map.of("server", server, "result", mcp.reconnect(server));
    }

    /** 界面化增改 MCP server：写用户级 settings 并热加载。 */
    @PostMapping("/mcp")
    @SuppressWarnings("unchecked")
    public Map<String, Object> upsertMcp(@RequestBody Map<String, Object> body) {
        String name = str(body.get("name"));
        Map<String, Object> config;
        if (body.get("config") instanceof Map<?, ?> m) {
            config = (Map<String, Object>) m;
        } else {
            config = new LinkedHashMap<>(body);
            config.remove("name");
        }
        if (config.isEmpty()) {
            throw new IllegalArgumentException("config 不能为空");
        }
        return mcp.upsertServer(name, config);
    }

    @DeleteMapping("/mcp/{server}")
    public Map<String, Object> deleteMcp(@PathVariable String server) {
        return mcp.removeServer(server);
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
            } catch (Exception ignored) {
                // 会话不存在时只返回静态信息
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

    @GetMapping("/index/status")
    public Map<String, Object> indexStatus(@RequestParam(value = "session_id", required = false) String id) {
        Path ws = workspaceOf(id);
        return indexPayload(ws, vectorIndex.status(ws));
    }

    @PostMapping("/index/refresh")
    public Map<String, Object> indexRefresh(@RequestBody(required = false) Map<String, Object> body) {
        Path ws = workspaceOf(body == null ? null : str(body.get("session_id")));
        return indexPayload(ws, vectorIndex.refresh(ws));
    }

    private Map<String, Object> indexPayload(Path ws, VectorIndex.Status st) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("workspace", ws.toString());
        m.put("enabled", st.enabled());
        m.put("embedder", st.embedder());
        m.put("files", st.files());
        m.put("chunks", st.chunks());
        m.put("built_at", st.builtAt() == 0 ? null : java.time.Instant.ofEpochMilli(st.builtAt()).toString());
        m.put("dir", vectorIndex.dir(ws).toString());
        m.put("note", st.note());
        return m;
    }

    /** 代码库百科状态：.codeagent/wiki.md 是否存在、新鲜度与刷新提示。 */
    @GetMapping("/wiki")
    public Map<String, Object> wikiStatus(@RequestParam(value = "session_id", required = false) String id) {
        Path ws = workspaceOf(id);
        Path file = ws.resolve(".codeagent/wiki.md");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("workspace", ws.toString());
        m.put("path", file.toString());
        boolean exists = Files.isRegularFile(file);
        m.put("exists", exists);
        m.put("plan_exists", Files.isRegularFile(ws.resolve(".codeagent/wiki-plan.json")));
        if (exists) {
            try {
                long mtime = Files.getLastModifiedTime(file).toMillis();
                long ageHours = Math.max(0, (System.currentTimeMillis() - mtime) / 3_600_000L);
                m.put("bytes", Files.size(file));
                m.put("modified_at", java.time.Instant.ofEpochMilli(mtime).toString());
                m.put("age_hours", ageHours);
                m.put("hint", ageHours > 24 * 7
                        ? "百科已超过 7 天，结构变化后建议重新调用 CodebaseWiki 刷新"
                        : "百科较新，可直接作为参考；结构大改后再刷新");
            } catch (Exception e) {
                m.put("hint", "读取百科属性失败：" + e.getMessage());
            }
        } else {
            m.put("hint", "尚未生成：在会话里让模型调用 CodebaseWiki 生成 .codeagent/wiki.md");
        }
        return m;
    }

    /** LSP 生效服务：settings 显式配置优先，未配置时按 PATH 自动发现；附运行中连接。 */
    @GetMapping("/lsp/status")
    public Map<String, Object> lspStatus(@RequestParam(value = "session_id", required = false) String id) {
        Path ws = workspaceOf(id);
        Set<String> running = new HashSet<>(lsp.runningNames());
        List<Map<String, Object>> servers = new ArrayList<>();
        for (LspManager.Effective e : lsp.effective(ws)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", e.name());
            m.put("command", e.command());
            m.put("extensions", e.extensions());
            m.put("source", e.source());
            m.put("running", running.contains(e.name()));
            servers.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("workspace", ws.toString());
        out.put("servers", servers);
        out.put("running", lsp.runningNames());
        if (servers.isEmpty()) {
            out.put("hint", "未配置 lsp.servers 且 PATH 未发现语言服务；安装 jdtls/clangd/gopls 等或显式配置后重试");
        }
        return out;
    }

    /** 会话工作区；session_id 缺失或不存在时退回默认工作区。 */
    private Path workspaceOf(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            try {
                return sessions.get(sessionId).root().toAbsolutePath().normalize();
            } catch (Exception ignored) {
                // 退回默认工作区
            }
        }
        return Path.of(props.getWorkspace()).toAbsolutePath().normalize();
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

    @GetMapping("/teams")
    public List<Map<String, Object>> teamList() {
        return teams.status();
    }

    /** @ 文件补全：只列工作区内、不跟随符号链接越界。 */
    @GetMapping("/files")
    public Map<String, Object> files(@RequestParam("session_id") String id,
                                     @RequestParam(value = "prefix", required = false) String prefix) {
        AgentSession s = sessions.get(id);
        String p = prefix == null ? "" : prefix;
        Path base = s.root();
        Path dir = p.contains("/") ? base.resolve(p.substring(0, p.lastIndexOf('/') + 1)).normalize() : base;
        String stem = p.contains("/") ? p.substring(p.lastIndexOf('/') + 1) : p;
        List<String> out = new ArrayList<>();
        if (!dir.startsWith(base) || !Files.isDirectory(dir)) {
            return Map.of("prefix", p, "entries", out);
        }
        try (Stream<Path> st = Files.list(dir)) {
            st.sorted().limit(400).forEach(f -> {
                String n = f.getFileName().toString();
                if (!n.startsWith(stem) || n.startsWith(".git")) {
                    return;
                }
                String rel = base.relativize(f).toString();
                out.add(Files.isDirectory(f) ? rel + "/" : rel);
            });
        } catch (Exception e) {
            return Map.of("prefix", p, "entries", out, "error", String.valueOf(e.getMessage()));
        }
        return Map.of("prefix", p, "entries", out);
    }

    /** 文件树：本地索引缓存，path 下 depth 层（1..4），目录可懒加载展开。 */
    @GetMapping("/files/tree")
    public Map<String, Object> fileTree(@RequestParam("session_id") String id,
                                        @RequestParam(value = "path", required = false) String path,
                                        @RequestParam(value = "depth", defaultValue = "2") int depth,
                                        @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        AgentSession s = sessions.get(id);
        String p = path == null ? "" : path;
        Path base = s.root();
        if (refresh) {
            fileIndex.invalidate(base);
        }
        if (!p.isEmpty()) {
            Path dir = base.resolve(p).normalize();
            if (!dir.startsWith(base) || !Files.isDirectory(dir)) {
                throw new IllegalArgumentException("目录不存在或越界：" + p);
            }
        }
        return fileIndex.tree(base, p, Math.max(1, Math.min(4, depth)));
    }

    /** 文件名搜索：索引子串匹配，供浏览面板过滤。 */
    @GetMapping("/files/search")
    public Map<String, Object> fileSearch(@RequestParam("session_id") String id,
                                          @RequestParam("q") String q) {
        AgentSession s = sessions.get(id);
        if (q == null || q.isBlank()) {
            return Map.of("q", "", "entries", List.of());
        }
        return Map.of("q", q, "entries", fileIndex.search(s.root(), q, 100));
    }

    /** 文件预览：默认 200KB，可按 cap 提升至 1MB；二进制与越界拒绝。 */
    @GetMapping("/files/content")
    public Map<String, Object> fileContent(@RequestParam("session_id") String id,
                                           @RequestParam("path") String path,
                                           @RequestParam(name = "cap", defaultValue = "200000") int requestedCap) throws Exception {
        AgentSession s = sessions.get(id);
        Path base = s.root().toRealPath();
        Path f = base.resolve(path).normalize();
        if (!f.startsWith(base) || !Files.isRegularFile(f)) {
            throw new IllegalArgumentException("文件不存在或越界：" + path);
        }
        if (!f.toRealPath().startsWith(base)) {
            throw new IllegalArgumentException("符号链接越界：" + path);
        }
        long size = Files.size(f);
        int cap = Math.max(200_000, Math.min(1_000_000, requestedCap));
        byte[] bytes;
        try (var in = Files.newInputStream(f)) {
            bytes = in.readNBytes(cap + 1);
        }
        for (int i = 0; i < Math.min(bytes.length, 8000); i++) {
            if (bytes[i] == 0) {
                throw new IllegalArgumentException("二进制文件不支持预览：" + path);
            }
        }
        boolean truncated = bytes.length > cap;
        String text;
        try {
            text = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes, 0, Math.min(bytes.length, cap))).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new IllegalArgumentException("文件不是有效的 UTF-8 文本，不支持预览：" + path);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", path);
        out.put("bytes", size);
        out.put("cap", cap);
        out.put("truncated", truncated);
        out.put("content", text);
        return out;
    }

    /** 原始字节预览：图片/PDF 交给浏览器按格式渲染；扩展名白名单 + 与 content 相同的越界守卫。 */
    @GetMapping("/files/raw")
    public ResponseEntity<byte[]> fileRaw(@RequestParam("session_id") String id,
                                          @RequestParam("path") String path) throws Exception {
        AgentSession s = sessions.get(id);
        Path base = s.root().toRealPath();
        Path f = base.resolve(path).normalize();
        if (!f.startsWith(base) || !Files.isRegularFile(f)) {
            throw new IllegalArgumentException("文件不存在或越界：" + path);
        }
        if (!f.toRealPath().startsWith(base)) {
            throw new IllegalArgumentException("符号链接越界：" + path);
        }
        String name = f.getFileName().toString().toLowerCase();
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1);
        String type = switch (ext) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "bmp" -> "image/bmp";
            case "ico" -> "image/x-icon";
            case "svg" -> "image/svg+xml";
            case "pdf" -> "application/pdf";
            default -> throw new IllegalArgumentException("该格式不支持原始预览：" + path);
        };
        if (Files.size(f) > 10_000_000L) {
            throw new IllegalArgumentException("文件超过 10MB 原始预览上限：" + path);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.set("Content-Type", type);
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Content-Disposition", "inline");
        if ("svg".equals(ext)) {
            // SVG 可携带脚本，sandbox 使其即使被直接打开也不执行
            headers.set("Content-Security-Policy", "sandbox");
        }
        return new ResponseEntity<>(Files.readAllBytes(f), headers, HttpStatus.OK);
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

    /** 工作区可隔离性检查：是否仓库根、基线是否干净。 */
    @GetMapping("/workspace/status")
    public Map<String, Object> workspaceStatus(@RequestParam(value = "workspace", required = false) String workspace) {
        Path ws = Path.of(workspace == null || workspace.isBlank() ? props.getWorkspace() : workspace)
                .toAbsolutePath().normalize();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("workspace", ws.toString());
        m.put("exists", Files.isDirectory(ws));
        if (!Files.isDirectory(ws)) {
            m.put("is_repo_root", false);
            return m;
        }
        com.codeagent.subagent.WorktreeManager.SessionRepoProbe probe = worktrees.probe(ws);
        m.put("is_repo_root", probe.repoRoot());
        m.put("clean", probe.clean());
        m.put("dirty", probe.dirty());
        m.put("message", probe.message());
        return m;
    }

    /** 为工作区建立 git 基线（写 .gitignore 并提交），之后可启用会话隔离。 */
    @PostMapping("/workspace/git-init")
    public Map<String, Object> workspaceGitInit(@RequestBody(required = false) Map<String, Object> body) {
        Path ws = Path.of(body == null || str(body.get("workspace")) == null || str(body.get("workspace")).isBlank()
                ? props.getWorkspace() : str(body.get("workspace"))).toAbsolutePath().normalize();
        if (!Files.isDirectory(ws)) {
            throw new IllegalArgumentException("工作区不存在：" + ws);
        }
        return worktrees.initRepo(ws);
    }

    /** 计划确认：PLAN → ASK 由用户显式点击触发，然后立即提交执行指令。 */
    @PostMapping("/sessions/{id}/plan/approve")
    public Map<String, Object> planApprove(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        AgentSession s = sessions.get(id);
        if (s.mode != com.codeagent.permission.PermissionMode.PLAN) {
            throw new IllegalStateException("当前不是 PLAN 模式（" + s.mode + "），无需确认计划");
        }
        if (s.state == SessionState.RUNNING || s.state == SessionState.AWAITING_APPROVAL) {
            throw new IllegalStateException("会话正在运行，无法确认计划");
        }
        s.mode = com.codeagent.permission.PermissionMode.ASK;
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

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("ok", true, "home", props.getHome(), "workspace", props.getWorkspace(),
                "default_model", props.getModel(), "sessions", sessions.all().size(),
                "mcp_servers", mcp.serverNames());
    }

    @GetMapping("/sessions/{id}/export")
    public ResponseEntity<String> export(@PathVariable String id) throws Exception {
        String path = store.export(sessions.get(id), Path.of(props.getHome(), "exports"));
        return ResponseEntity.ok(Json.write(Map.of("file", path)));
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}