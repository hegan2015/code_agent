package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.distill.DistillStore;
import com.codeagent.index.SymbolIndex;
import com.codeagent.index.VectorIndex;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 文件级多样性：单文件垄断场景下工具结果仍含 ≥2 个文件，且每文件展示不超过 3 条。 */
class SemanticSearchFileDiversityTest {

    @TempDir
    Path temp;

    private SemanticSearchTool tool(Path home) {
        AppProps props = new AppProps();
        props.setHome(home.toString());
        SymbolIndex symbols = new SymbolIndex();
        return new SemanticSearchTool(new VectorIndex(props, new SettingsStore(props), symbols),
                symbols, new DistillStore());
    }

    private ToolContext ctx(Path ws) {
        AgentSession s = new AgentSession("s_div", ws, "local-stub");
        return new ToolContext(s, ws, s.additionalDirectories);
    }

    @Test
    void monopolyFileDoesNotCrowdOutOtherFiles() throws Exception {
        Path ws = temp.resolve("ws");
        Path big = ws.resolve("src/demo/Big.java");
        Files.createDirectories(big.getParent());
        StringBuilder java = new StringBuilder("class Big {\n");
        for (int i = 1; i <= 6; i++) {
            java.append("    String m").append(i).append("() { return \"zebraMarker case").append(i).append("\"; }\n");
        }
        java.append("}\n");
        Files.writeString(big, java.toString());
        Files.writeString(ws.resolve("src/demo/Small.java"),
                "class Small {\n    String s1() { return \"zebraMarker\"; }\n}\n");

        ToolResult r = tool(temp.resolve("home")).execute(ctx(ws),
                Map.of("query", "zebraMarker", "max_results", 6));
        assertTrue(r.ok);
        assertTrue(r.text.contains("Big.java:"), "垄断文件应有命中：\n" + r.text);
        assertTrue(r.text.contains("Small.java:"), "单文件垄断时结果应含其他文件：\n" + r.text);
        long bigEntries = r.text.lines().filter(l -> l.matches("\\d+\\. .*Big\\.java:.*")).count();
        assertTrue(bigEntries <= 3, "每文件展示不应超过 3 条，实际 " + bigEntries + "：\n" + r.text);
    }
}