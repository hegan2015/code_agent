package com.codeagent.web;

import com.codeagent.mcp.McpManager;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** MCP 状态与用户级 server 配置增删。 */
@RestController
@RequestMapping("/api/mcp")
public class McpController {

    private final McpManager mcp;

    public McpController(McpManager mcp) {
        this.mcp = mcp;
    }

    @GetMapping
    public Map<String, Object> mcpStatus() {
        return Map.of("servers", mcp.status(), "warnings", mcp.warnings(),
                "lazy", mcp.lazy(), "tool_count", mcp.toolCount(), "lazy_threshold", mcp.lazyThreshold());
    }

    @PostMapping("/{server}/reconnect")
    public Map<String, Object> reconnect(@PathVariable String server) {
        return Map.of("server", server, "result", mcp.reconnect(server));
    }

    /** 界面化增改 MCP server：写用户级 settings 并热加载。 */
    @PostMapping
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

    @DeleteMapping("/{server}")
    public Map<String, Object> deleteMcp(@PathVariable String server) {
        return mcp.removeServer(server);
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
