package com.codeagent.mcp;

import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.util.Json;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** MCP 装配与生命周期。单个 server 失败不拖垮会话（详细设计 §9.3）。 */
@Component
public class McpManager {

    private static final Logger log = LoggerFactory.getLogger(McpManager.class);

    private static final int LAZY_THRESHOLD = 20;

    private final AppProps props;
    private final SettingsStore settings;
    private final Map<String, McpServerConfig> configs = new LinkedHashMap<>();
    private final Map<String, McpClient> clients = new ConcurrentHashMap<>();
    private final Map<String, List<Map<String, Object>>> tools = new ConcurrentHashMap<>();
    private final Map<String, String> states = new ConcurrentHashMap<>();
    private final Map<String, String> errors = new ConcurrentHashMap<>();
    private final Map<String, Integer> failures = new ConcurrentHashMap<>();
    private final List<String> startupWarnings = new ArrayList<>();

    public McpManager(AppProps props, SettingsStore settings) {
        this.props = props;
        this.settings = settings;
    }

    @PostConstruct
    @SuppressWarnings("unchecked")
    public void init() {
        Map<String, Object> section = settings.section(Path.of(props.getWorkspace()), "mcpServers");
        for (Map.Entry<String, Object> e : section.entrySet()) {
            if (!(e.getValue() instanceof Map<?, ?> raw)) {
                startupWarnings.add("MCP 条目 " + e.getKey() + " 不是对象，已跳过");
                continue;
            }
            try {
                McpServerConfig c = McpServerConfig.parse(e.getKey(), (Map<String, Object>) raw);
                if (configs.putIfAbsent(c.name(), c) != null) {
                    throw new IllegalStateException("MCP server 重名：" + c.name());
                }
            } catch (RuntimeException ex) {
                startupWarnings.add("MCP 配置非法：" + e.getKey() + "，" + ex.getMessage());
                states.put(e.getKey(), "invalid");
                errors.put(e.getKey(), ex.getMessage());
            }
        }
        for (McpServerConfig c : configs.values()) {
            if (c.disabled()) {
                states.put(c.name(), "disabled");
                continue;
            }
            connect(c);
        }
        long connected = states.values().stream().filter("connected"::equals).count();
        log.info("mcp init servers={} connected={} failed={} startup_warnings={}",
                configs.size(), connected, errors.size(), startupWarnings.size());
    }

    private void connect(McpServerConfig c) {
        McpClient client = new McpClient(c);
        try {
            client.connect();
            List<Map<String, Object>> list = client.listTools();
            clients.put(c.name(), client);
            tools.put(c.name(), list);
            states.put(c.name(), "connected");
            errors.remove(c.name());
            failures.put(c.name(), 0);
            log.info("mcp connected name={} transport={} tools={}", c.name(), c.transport(), list.size());
        } catch (Exception e) {
            client.close();
            states.put(c.name(), "unavailable");
            errors.put(c.name(), String.valueOf(e.getMessage()));
            log.warn("mcp connect fail name={} transport={} msg={}", c.name(), c.transport(), e.getMessage());
        }
    }

    public String reconnect(String name) {
        McpServerConfig c = configs.get(name);
        if (c == null) {
            return "无此 server：" + name + "。已配置：" + configs.keySet();
        }
        McpClient old = clients.remove(name);
        if (old != null) {
            old.close();
        }
        tools.remove(name);
        connect(c);
        log.info("mcp reconnect name={} state={} tools={}", name, states.get(name), toolCount(name));
        return "server " + name + " 状态：" + states.get(name)
                + (errors.containsKey(name) ? "，错误：" + errors.get(name) : "，工具 " + toolCount(name) + " 个");
    }

    /** 界面化增改：写用户级 mcpServers 段并热加载（reconnect 只用缓存配置，故此处同步 configs）。 */
    public synchronized Map<String, Object> upsertServer(String name, Map<String, Object> raw) {
        if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")) {
            throw new IllegalArgumentException("server 名非法：须字母数字开头，仅字母数字_-，≤64 字符");
        }
        McpServerConfig c = McpServerConfig.parse(name, raw);
        Map<String, Object> user = userMcpSection();
        user.put(name, raw);
        settings.updateUserSection("mcpServers", user);
        configs.put(name, c);
        if (c.disabled()) {
            McpClient old = clients.remove(name);
            if (old != null) {
                old.close();
            }
            tools.remove(name);
            states.put(name, "disabled");
            errors.remove(name);
        } else {
            reconnect(name);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("server", name);
        out.put("state", states.get(name));
        out.put("tool_count", toolCount(name));
        if (errors.containsKey(name)) {
            out.put("error", errors.get(name));
        }
        return out;
    }

    /** 界面化删除：仅允许删用户级条目；项目级配置请到项目 settings.json 修改。 */
    public synchronized Map<String, Object> removeServer(String name) {
        Map<String, Object> user = userMcpSection();
        if (!user.containsKey(name)) {
            throw new IllegalArgumentException("用户级配置中无此 server：" + name + "（项目级配置不可在界面删除）");
        }
        user.remove(name);
        settings.updateUserSection("mcpServers", user);
        McpClient old = clients.remove(name);
        if (old != null) {
            old.close();
        }
        configs.remove(name);
        tools.remove(name);
        states.remove(name);
        errors.remove(name);
        failures.remove(name);
        return Map.of("deleted", name);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> userMcpSection() {
        Object o = settings.read(settings.userSettings()).get("mcpServers");
        return o instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
    }

    public int lazyThreshold() {
        return LAZY_THRESHOLD;
    }

    public int toolCount() {
        return tools.values().stream().mapToInt(List::size).sum();
    }

    public int toolCount(String server) {
        return tools.getOrDefault(server, List.of()).size();
    }

    public boolean lazy() {
        return toolCount() > LAZY_THRESHOLD;
    }

    public List<String> serverNames() {
        return new ArrayList<>(configs.keySet());
    }

    /** 全限定名 mcp__server__tool → {server, tool}。 */
    public String[] split(String qualified) {
        if (!qualified.startsWith("mcp__")) {
            return null;
        }
        String rest = qualified.substring(5);
        int i = rest.indexOf("__");
        if (i < 0) {
            return null;
        }
        return new String[]{rest.substring(0, i), rest.substring(i + 2)};
    }

    public Map<String, Object> findTool(String qualified) {
        String[] parts = split(qualified);
        if (parts == null) {
            return null;
        }
        for (Map<String, Object> t : tools.getOrDefault(parts[0], List.of())) {
            if (parts[1].equals(t.get("name"))) {
                return t;
            }
        }
        return null;
    }

    public List<Map<String, Object>> allTools() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> e : tools.entrySet()) {
            for (Map<String, Object> t : e.getValue()) {
                Map<String, Object> copy = new LinkedHashMap<>(t);
                copy.put("server", e.getKey());
                copy.put("qualified", "mcp__" + e.getKey() + "__" + t.get("name"));
                out.add(copy);
            }
        }
        return out;
    }

    public String serverSummary() {
        StringBuilder sb = new StringBuilder();
        for (String name : configs.keySet()) {
            sb.append(name).append("(").append(states.getOrDefault(name, "unknown"))
                    .append(", ").append(toolCount(name)).append(" 工具) ");
        }
        return sb.toString().trim();
    }

    /** 调用失败回原文，连续失败标 degraded。 */
    public String call(String qualified, Map<String, Object> args) {
        String[] parts = split(qualified);
        if (parts == null) {
            return "工具名格式非法：" + qualified + "，应为 mcp__server__tool";
        }
        McpClient client = clients.get(parts[0]);
        if (client == null) {
            return "server 不可用（E_MCP_UNAVAILABLE）：" + parts[0] + "，状态 "
                    + states.getOrDefault(parts[0], "未配置") + "，错误 " + errors.get(parts[0]);
        }
        try {
            Map<String, Object> result = client.callTool(parts[1], args);
            failures.put(parts[0], 0);
            states.put(parts[0], "connected");
            return render(result);
        } catch (Exception e) {
            int n = failures.merge(parts[0], 1, Integer::sum);
            errors.put(parts[0], String.valueOf(e.getMessage()));
            if (n >= 3) {
                states.put(parts[0], "degraded");
                log.warn("mcp degraded name={} failures={} msg={}", parts[0], n, e.getMessage());
            } else {
                log.warn("mcp call fail name={} tool={} failures={} msg={}",
                        parts[0], parts[1], n, e.getMessage());
            }
            return "MCP 调用失败（原文返回，不抛异常）：" + e.getMessage();
        }
    }

    @SuppressWarnings("unchecked")
    private String render(Map<String, Object> result) {
        StringBuilder sb = new StringBuilder();
        if (Boolean.TRUE.equals(result.get("isError"))) {
            sb.append("[MCP 报告 isError=true]\n");
        }
        if (result.get("content") instanceof List<?> content) {
            for (Object o : content) {
                if (o instanceof Map<?, ?> mm) {
                    Map<String, Object> block = (Map<String, Object>) mm;
                    if ("text".equals(block.get("type"))) {
                        sb.append(block.get("text")).append('\n');
                    } else {
                        sb.append('[').append(block.get("type")).append(" 块，非文本内容已省略]\n");
                    }
                }
            }
        }
        if (sb.length() == 0) {
            sb.append(Json.write(result));
        }
        return sb.toString();
    }

    public List<Map<String, Object>> status() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, McpServerConfig> e : configs.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", e.getKey());
            m.put("transport", e.getValue().transport());
            m.put("state", states.getOrDefault(e.getKey(), "unknown"));
            m.put("tools", toolCount(e.getKey()));
            m.put("lazy", lazy());
            McpClient c = clients.get(e.getKey());
            m.put("protocol_version", c == null ? null : c.protocolVersion());
            m.put("error", errors.get(e.getKey()));
            out.add(m);
        }
        return out;
    }

    public List<String> warnings() {
        return new ArrayList<>(startupWarnings);
    }

    @PreDestroy
    public void shutdown() {
        clients.values().forEach(McpClient::close);
    }
}