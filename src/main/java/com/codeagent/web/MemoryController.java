package com.codeagent.web;

import com.codeagent.agent.SessionManager;
import com.codeagent.config.AppProps;
import com.codeagent.memory.MemoryService;
import com.codeagent.store.SessionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 记忆治理面：查看 / 新建 / 编辑 / 删除用户级与项目级记忆（与 MemoryService 注入同源）。 */
@RestController
@RequestMapping("/api")
public class MemoryController {

    private static final Logger log = LoggerFactory.getLogger(MemoryController.class);

    private final SessionManager sessions;
    private final SessionStore store;
    private final AppProps props;
    private final MemoryService memory;

    public MemoryController(SessionManager sessions, SessionStore store, AppProps props, MemoryService memory) {
        this.sessions = sessions;
        this.store = store;
        this.props = props;
        this.memory = memory;
    }

    @GetMapping("/memory")
    public Map<String, Object> list(@RequestParam(value = "session_id", required = false) String sessionId,
                                    @RequestParam(value = "workspace", required = false) String workspace,
                                    @RequestParam(value = "scope", required = false) String scope,
                                    @RequestParam(value = "q", required = false) String q) {
        if (scope != null && !scope.isBlank() && !"user".equals(scope) && !"project".equals(scope)) {
            throw new IllegalArgumentException("scope 仅支持 user / project");
        }
        Path ws = workspaceOf(sessionId, workspace);
        List<Map<String, Object>> entries = new ArrayList<>();
        for (MemoryService.Entry e : memory.entries(ws, scope)) {
            if (q != null && !q.isBlank() && !matches(e, q)) {
                continue;
            }
            entries.add(e.toMap(false));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("workspace", ws.toString());
        out.put("user_dir", memory.userDir().toString());
        out.put("project_dir", memory.projectDir(ws).toString());
        out.put("count", entries.size());
        out.put("entries", entries);
        return out;
    }

    @GetMapping("/memory/{scope}/{name:.+}")
    public Map<String, Object> get(@PathVariable String scope, @PathVariable String name,
                                   @RequestParam(value = "session_id", required = false) String sessionId,
                                   @RequestParam(value = "workspace", required = false) String workspace) {
        return memory.read(workspaceOf(sessionId, workspace), scope, name).toMap(true);
    }

    @PutMapping("/memory/{scope}/{name:.+}")
    public Map<String, Object> update(@PathVariable String scope, @PathVariable String name,
                                      @RequestBody Map<String, Object> body) throws Exception {
        Path ws = workspaceOf(str(body.get("session_id")), str(body.get("workspace")));
        if (body.get("body") == null) {
            throw new IllegalArgumentException("缺少 body 字段");
        }
        return memory.write(ws, scope, name, str(body.get("title")), str(body.get("type")),
                str(body.get("body"))).toMap(true);
    }

    @PostMapping("/memory")
    public Map<String, Object> create(@RequestBody Map<String, Object> body) throws Exception {
        String scope = str(body.get("scope"));
        if (scope == null || scope.isBlank()) {
            scope = "project";
        }
        String title = str(body.get("title"));
        String text = str(body.get("body"));
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("记忆标题不能为空");
        }
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("记忆正文不能为空");
        }
        Path ws = workspaceOf(str(body.get("session_id")), str(body.get("workspace")));
        return memory.write(ws, scope, null, title, str(body.get("type")), text).toMap(true);
    }

    @DeleteMapping("/memory/{scope}/{name:.+}")
    public Map<String, Object> delete(@PathVariable String scope, @PathVariable String name,
                                      @RequestParam(value = "session_id", required = false) String sessionId,
                                      @RequestParam(value = "workspace", required = false) String workspace)
            throws Exception {
        Path ws = workspaceOf(sessionId, workspace);
        if (!memory.delete(ws, scope, name)) {
            throw new IllegalArgumentException("记忆不存在：" + scope + "/" + name);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", true);
        out.put("scope", scope);
        out.put("name", name);
        return out;
    }

    private Path workspaceOf(String sessionId, String workspace) {
        if (workspace != null && !workspace.isBlank()) {
            return Path.of(workspace).toAbsolutePath().normalize();
        }
        if (sessionId != null && !sessionId.isBlank()) {
            try {
                return sessions.get(sessionId).root().toAbsolutePath().normalize();
            } catch (Exception e) {
                log.debug("workspace lookup fail session={} msg={}", sessionId, e.getMessage());
            }
            String persistedRoot = store.rootOf(sessionId);
            if (persistedRoot != null && !persistedRoot.isBlank()) {
                return Path.of(persistedRoot).toAbsolutePath().normalize();
            }
        }
        return Path.of(props.getWorkspace()).toAbsolutePath().normalize();
    }

    private static boolean matches(MemoryService.Entry e, String q) {
        String needle = q.toLowerCase(Locale.ROOT);
        return e.title().toLowerCase(Locale.ROOT).contains(needle)
                || e.type().toLowerCase(Locale.ROOT).contains(needle)
                || e.name().toLowerCase(Locale.ROOT).contains(needle)
                || e.body().toLowerCase(Locale.ROOT).contains(needle);
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
