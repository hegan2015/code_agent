package com.codeagent.subagent;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 自定义子 Agent 类型（详细设计 §10.2）。tools 只能收窄，不能新增父没有的工具。 */
@Component
public class AgentTypeLoader {

    private final AppProps props;

    public AgentTypeLoader(AppProps props) {
        this.props = props;
    }

    public record AgentType(String name, String description, List<String> tools, String rolePrompt, String scope) {
    }

    public Path userDir() {
        return Path.of(props.getHome(), "agents");
    }

    public Path projectDir(AgentSession s) {
        return s.workspace.resolve(".codeagent/agents");
    }

    public Map<String, AgentType> scan(AgentSession s) {
        Map<String, AgentType> out = new LinkedHashMap<>();
        load(userDir(), "user", out);
        load(projectDir(s), "project", out);
        return out;
    }

    private void load(Path dir, String scope, Map<String, AgentType> out) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (var st = Files.list(dir)) {
            for (Path p : st.filter(x -> x.toString().endsWith(".md")).toList()) {
                String base = p.getFileName().toString().replaceFirst("\\.md$", "");
                AgentType t = parse(base, scope, Files.readString(p));
                if (t != null) {
                    out.put(t.name(), t);
                }
            }
        } catch (Exception ignored) {
            // 单个定义读失败不影响其他类型
        }
    }

    private AgentType parse(String fileBase, String scope, String text) {
        if (!text.startsWith("---")) {
            return null;
        }
        int end = text.indexOf("\n---", 3);
        if (end < 0) {
            return null;
        }
        String front = text.substring(3, end);
        String body = text.substring(end + 4).replaceFirst("^\\s*\n", "");
        String name = fileBase;
        String description = null;
        List<String> tools = new ArrayList<>();
        for (String line : front.split("\n")) {
            String t = line.trim();
            if (t.startsWith("name:")) {
                name = t.substring(5).trim();
            } else if (t.startsWith("description:")) {
                description = t.substring(12).trim();
            } else if (t.startsWith("tools:")) {
                for (String x : t.substring(6).trim().replace("[", "").replace("]", "").split(",")) {
                    if (!x.isBlank()) {
                        tools.add(x.trim());
                    }
                }
            }
        }
        if (description == null || !name.equals(fileBase)) {
            return null;
        }
        if (front.contains("executor:")) {
            return null;
        }
        return new AgentType(name, description, tools, body, scope);
    }
}