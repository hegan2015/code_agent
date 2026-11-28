package com.codeagent.web;

import com.codeagent.agent.AgentLoop;
import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionEventBus;
import com.codeagent.agent.SessionManager;
import com.codeagent.agent.SessionState;
import com.codeagent.command.Command;
import com.codeagent.command.CommandRegistry;
import com.codeagent.config.AppProps;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.mcp.McpManager;
import com.codeagent.skill.SkillMeta;
import com.codeagent.skill.SkillsLoader;
import com.codeagent.store.SessionStore;
import com.codeagent.team.TeamRunner;
import com.codeagent.util.Json;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    public ApiController(SessionManager sessions, AgentLoop loop, SseHub hub, SessionEventBus bus,
                         CommandRegistry commands, SessionStore store, SkillsLoader skills, McpManager mcp,
                         ModelCatalog models, TeamRunner teams, AppProps props) {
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
    }

    @PostMapping("/sessions")
    public Map<String, Object> create(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        AgentSession s = sessions.create(str(b.get("workspace")), str(b.get("mode")), str(b.get("model")));
        hub.attach(s.id);
        return loop.snapshot(s);
    }

    @GetMapping("/sessions")
    public Map<String, Object> list() {
        List<Map<String, Object>> live = new ArrayList<>();
        for (AgentSession s : sessions.all()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("session_id", s.id);
            m.put("title", s.title);
            m.put("created_at", s.createdAt);
            m.put("parent_id", s.parentId);
            m.put("state", s.state.name());
            m.put("mode", s.mode.name());
            m.put("model", s.modelName);
            m.put("workspace", s.workspace.toString());
            m.put("rounds", s.rounds.get());
            m.put("cost", s.totalCost());
            m.put("depth", s.depth);
            m.put("team_id", s.teamId);
            live.add(m);
        }
        return Map.of("live", live, "persisted", store.list());
    }

    @GetMapping("/sessions/{id}")
    public Map<String, Object> get(@PathVariable String id) {
        return loop.snapshot(sessions.get(id));
    }

    @GetMapping(value = "/sessions/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String id,
                             @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
                             @RequestParam(value = "last_event_id", required = false) String query) {
        sessions.get(id);
        return hub.open(id, lastEventId != null ? lastEventId : query);
    }

    @PostMapping("/sessions/{id}/message")
    public Map<String, Object> message(@PathVariable String id, @RequestBody Map<String, Object> body) {
        List<String> images = body.get("images") instanceof List<?> l
                ? l.stream().map(String::valueOf).toList() : List.of();
        boolean high = "HIGH".equalsIgnoreCase(str(body.get("priority"))) || Boolean.TRUE.equals(body.get("steer"));
        return sessions.submit(id, str(body.get("text")), high, images);
    }

    @PostMapping("/sessions/{id}/interrupt")
    public Map<String, Object> interrupt(@PathVariable String id) {
        sessions.interrupt(id);
        return Map.of("session_id", id, "interrupted", true,
                "note", "已请求中断；挂起审批按拒绝处理，后台进程需 DELETE 会话才强杀");
    }

    @DeleteMapping("/sessions/{id}")
    public Map<String, Object> cancel(@PathVariable String id) {
        sessions.cancel(id);
        hub.detach(id);
        return Map.of("session_id", id, "cancelled", true);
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
        m.put("soft_cost", s.softCost);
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
        if (body.containsKey("soft_cost")) {
            s.softCost = Double.parseDouble(String.valueOf(body.get("soft_cost")));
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

    @GetMapping("/models")
    public Map<String, Object> modelList() {
        return Map.of("models", models.describe(), "key_dir", models.keyDir().toString(),
                "note", "Key 只从 " + models.keyDir() + "/<name>.key 或环境变量读取，仓库内不存任何凭据");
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
        Path base = s.workspace;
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