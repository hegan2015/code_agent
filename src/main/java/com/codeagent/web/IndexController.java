package com.codeagent.web;

import com.codeagent.agent.SessionManager;
import com.codeagent.config.AppProps;
import com.codeagent.index.VectorIndex;
import com.codeagent.lsp.LspManager;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 工作区级只读状态：向量索引、代码库百科、LSP。 */
@RestController
@RequestMapping("/api")
public class IndexController {

    private static final Logger log = LoggerFactory.getLogger(IndexController.class);

    private final SessionManager sessions;
    private final AppProps props;
    private final VectorIndex vectorIndex;
    private final LspManager lsp;

    public IndexController(SessionManager sessions, AppProps props, VectorIndex vectorIndex, LspManager lsp) {
        this.sessions = sessions;
        this.props = props;
        this.vectorIndex = vectorIndex;
        this.lsp = lsp;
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
        m.put("built_at", st.builtAt() == 0 ? null : Instant.ofEpochMilli(st.builtAt()).toString());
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
                m.put("modified_at", Instant.ofEpochMilli(mtime).toString());
                m.put("age_hours", ageHours);
                m.put("hint", ageHours > 24 * 7
                        ? "百科已超过 7 天，结构变化后建议重新调用 CodebaseWiki 刷新"
                        : "百科较新，可直接作为参考；结构大改后再刷新");
            } catch (Exception e) {
                log.debug("wiki stat fail path={} msg={}", file, e.getMessage());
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
            } catch (Exception e) {
                log.debug("workspace lookup fail session={} msg={}", sessionId, e.getMessage());
            }
        }
        return Path.of(props.getWorkspace()).toAbsolutePath().normalize();
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
