package com.codeagent.lsp;

import com.codeagent.config.SettingsStore;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * LSP 服务进程池：按 settings.json 的 lsp.servers 懒启动，每个 (工作区, 服务) 复用一条连接。
 * 未配置时给出可操作的配置提示，不静默降级。
 */
@Component
public class LspManager {

    private static final Logger log = LoggerFactory.getLogger(LspManager.class);
    private static final long INIT_TIMEOUT_MS = envLong("CA_LSP_INIT_TIMEOUT_MS", 20_000);

    public record Server(String name, List<String> command, Set<String> extensions) {
        boolean matches(Path file) {
            String n = file.getFileName().toString();
            int dot = n.lastIndexOf('.');
            String ext = dot < 0 ? "" : n.substring(dot + 1).toLowerCase();
            return extensions.contains(ext) || extensions.contains("." + ext);
        }
    }

    private final SettingsStore settings;
    private final Map<String, LspClient> clients = new ConcurrentHashMap<>();

    public LspManager(SettingsStore settings) {
        this.settings = settings;
    }

    @SuppressWarnings("unchecked")
    public List<Server> servers(Path workspace) {
        Map<String, Object> lsp = settings.section(workspace, "lsp");
        Object raw = lsp.get("servers");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Server> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                continue;
            }
            Map<String, Object> s = (Map<String, Object>) m;
            Object name = s.get("name");
            Object cmd = s.get("command");
            Object exts = s.get("extensions");
            List<String> command = new ArrayList<>();
            if (cmd instanceof List<?> cl) {
                for (Object c : cl) {
                    if (c != null && !String.valueOf(c).isBlank()) {
                        command.add(String.valueOf(c));
                    }
                }
            } else if (cmd instanceof String str && !str.isBlank()) {
                for (String part : str.trim().split("\\s+")) {
                    command.add(part);
                }
            }
            Set<String> extensions = new LinkedHashSet<>();
            if (exts instanceof List<?> el) {
                for (Object e : el) {
                    if (e != null) {
                        extensions.add(String.valueOf(e).toLowerCase());
                    }
                }
            } else if (exts instanceof String str && !str.isBlank()) {
                for (String e : str.split("[,\\s]+")) {
                    if (!e.isBlank()) {
                        extensions.add(e.toLowerCase());
                    }
                }
            }
            if (name == null || command.isEmpty()) {
                continue;
            }
            out.add(new Server(String.valueOf(name), command, extensions));
        }
        return out;
    }

    /** 为文件找匹配服务并返回连接；未配置/不匹配/启动失败都抛 IOException 带可执行提示。 */
    public LspClient clientFor(Path workspace, Path file) throws Exception {
        List<Server> all = servers(workspace);
        if (all.isEmpty()) {
            throw new java.io.IOException("未配置 LSP 服务。在 settings.json 增加 "
                    + "\"lsp\": {\"servers\": [{\"name\": \"jdtls\", \"command\": [\"jdtls\"], "
                    + "\"extensions\": [\"java\"]}]} 后重试。");
        }
        Server picked = null;
        for (Server s : all) {
            if (s.matches(file)) {
                picked = s;
                break;
            }
        }
        if (picked == null) {
            throw new java.io.IOException("没有匹配该文件扩展名的 LSP 服务（已配置："
                    + all.stream().map(Server::name).toList() + "）。可在 lsp.servers 里补 extensions。");
        }
        Path root = workspace.toAbsolutePath().normalize();
        String key = root + "|" + picked.name();
        LspClient existing = clients.get(key);
        if (existing != null && existing.alive()) {
            return existing;
        }
        if (existing != null) {
            clients.remove(key);
            existing.close();
        }
        synchronized (clients) {
            existing = clients.get(key);
            if (existing != null && existing.alive()) {
                return existing;
            }
            log.info("lsp start name={} workspace={} command={}", picked.name(), root, picked.command());
            LspClient client = new LspClient(picked.name(), picked.command(), root);
            try {
                client.start(INIT_TIMEOUT_MS);
            } catch (Exception e) {
                client.close();
                throw new java.io.IOException("LSP 服务 " + picked.name() + " 启动失败：" + e.getMessage());
            }
            clients.put(key, client);
            return client;
        }
    }

    /** 文件被写后同步连接：已打开的文档推 didChange（未打开的不动，下次 open 自然带最新全文）。 */
    public void invalidate(Path workspace, Path file) {
        if (workspace == null || file == null) {
            return;
        }
        Path root = workspace.toAbsolutePath().normalize();
        for (Map.Entry<String, LspClient> e : clients.entrySet()) {
            if (e.getKey().startsWith(root + "|")) {
                e.getValue().changed(file);
            }
        }
    }

    @PreDestroy
    public void close() {
        for (LspClient c : clients.values()) {
            c.close();
        }
        clients.clear();
    }

    private static long envLong(String key, long def) {
        try {
            String v = System.getenv(key);
            return v == null || v.isBlank() ? def : Math.max(1_000L, Long.parseLong(v.trim()));
        } catch (Exception e) {
            return def;
        }
    }
}
