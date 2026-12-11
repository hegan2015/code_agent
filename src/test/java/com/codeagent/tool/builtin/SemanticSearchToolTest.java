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

class SemanticSearchToolTest {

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
        AgentSession s = new AgentSession("s1", ws, "local-stub");
        return new ToolContext(s, ws, s.additionalDirectories);
    }

    @Test
    void sameFileMultipleChunksRankIndependently() throws Exception {
        Path ws = temp.resolve("ws");
        Path file = ws.resolve("src/demo/Demo.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                class Demo {
                    String first() {
                        return "alphaMarker";
                    }

                    String second() {
                        return "betaMarker";
                    }
                }
                """);
        ToolResult r = tool(temp.resolve("home")).execute(ctx(ws),
                Map.of("query", "alphaMarker betaMarker", "max_results", 10));
        assertTrue(r.ok);
        assertTrue(r.text.contains("chunk 级 RRF 融合"), "头注应标明 chunk 级融合：" + r.text);
        long entries = r.text.lines().filter(l -> l.contains("src/demo/Demo.java:")).count();
        assertTrue(entries >= 2, "同文件两个相关方法应各自成条，实际：\n" + r.text);
    }

    @Test
    void vectorHitCarriesChunkLineRange() throws Exception {
        Path ws = temp.resolve("ws");
        Path file = ws.resolve("src/demo/Range.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                class Range {
                    String locate() {
                        String step1 = "rangeMarker";
                        return step1;
                    }
                }
                """);
        ToolResult r = tool(temp.resolve("home")).execute(ctx(ws),
                Map.of("query", "rangeMarker", "max_results", 5));
        assertTrue(r.ok);
        assertTrue(r.text.matches("(?s).*src/demo/Range\\.java:\\d+-\\d+.*"),
                "向量命中应给出 chunk 行范围 path:start-end：\n" + r.text);
    }
}