package com.codeagent.web;

import com.codeagent.agent.SessionManager;
import com.codeagent.config.AppProps;
import com.codeagent.mcp.McpManager;
import com.codeagent.subagent.WorktreeManager;
import com.codeagent.team.TeamRunner;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 工作区状态/基线初始化、团队列表与健康检查。 */
@RestController
@RequestMapping("/api")
public class WorkspaceController {

    private final SessionManager sessions;
    private final AppProps props;
    private final WorktreeManager worktrees;
    private final TeamRunner teams;
    private final McpManager mcp;

    public WorkspaceController(SessionManager sessions, AppProps props, WorktreeManager worktrees,
                               TeamRunner teams, McpManager mcp) {
        this.sessions = sessions;
        this.props = props;
        this.worktrees = worktrees;
        this.teams = teams;
        this.mcp = mcp;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("ok", true, "home", props.getHome(), "workspace", props.getWorkspace(),
                "default_model", props.getModel(), "sessions", sessions.all().size(),
                "mcp_servers", mcp.serverNames());
    }

    @GetMapping("/teams")
    public List<Map<String, Object>> teamList() {
        return teams.status();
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
        WorktreeManager.SessionRepoProbe probe = worktrees.probe(ws);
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

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
