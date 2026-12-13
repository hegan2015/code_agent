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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 字面召回内存化：索引就绪时用 chunk 文本匹配；索引禁用时回退全量扫描，降级路径不丢字面召回。 */
class SemanticSearchLexicalMemoryTest {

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
        AgentSession s = new AgentSession("s_lex", ws, "local-stub");
        return new ToolContext(s, ws, s.additionalDirectories);
    }

    private void seed(Path ws) throws Exception {
        Path f = ws.resolve("src/demo/Lex.java");
        Files.createDirectories(f.getParent());
        Files.writeString(f, """
                class Lex {
                    String find() {
                        return "zebraMarker";
                    }
                }
                """);
    }

    @Test
    void lexicalRecallWorksFromIndexChunks() throws Exception {
        Path ws = temp.resolve("ws");
        seed(ws);
        ToolResult r = tool(temp.resolve("home")).execute(ctx(ws),
                Map.of("query", "zebraMarker", "max_results", 5));
        assertTrue(r.ok);
        assertFalse(r.text.contains("字面命中 0"), "索引就绪时字面召回应命中：\n" + r.text);
        assertTrue(r.text.contains("src/demo/Lex.java"), "结果应含命中文件：\n" + r.text);
    }

    @Test
    void disabledIndexFallsBackToFileScan() throws Exception {
        Path ws = temp.resolve("ws");
        seed(ws);
        Path settings = ws.resolve(".codeagent/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, "{\"index\":{\"enabled\":false}}");
        ToolResult r = tool(temp.resolve("home")).execute(ctx(ws),
                Map.of("query", "zebraMarker", "max_results", 5));
        assertTrue(r.ok);
        assertTrue(r.text.contains("仅字面召回"), "禁用索引应标注降级：\n" + r.text);
        assertFalse(r.text.contains("字面命中 0"), "降级路径仍应有字面召回：\n" + r.text);
        assertTrue(r.text.contains("src/demo/Lex.java"), "降级结果应含命中文件：\n" + r.text);
    }
}