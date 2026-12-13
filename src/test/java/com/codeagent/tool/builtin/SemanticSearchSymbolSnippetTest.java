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

/** 结果符号上下文修复：输出保留 [sym] Owner.method 符号头 + chunk 行区间，模型不必整文件重读。 */
class SemanticSearchSymbolSnippetTest {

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
        AgentSession s = new AgentSession("s_sym", ws, "local-stub");
        return new ToolContext(s, ws, s.additionalDirectories);
    }

    @Test
    void vectorResultKeepsSymbolHeaderAndLineRange() throws Exception {
        Path ws = temp.resolve("ws");
        Path file = ws.resolve("src/demo/Demo.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                class Demo {
                    String locate() {
                        String step1 = "rangeMarker";
                        return step1;
                    }
                }
                """);
        ToolResult r = tool(temp.resolve("home")).execute(ctx(ws),
                Map.of("query", "rangeMarker", "max_results", 5));
        assertTrue(r.ok);
        assertTrue(r.text.contains("[sym] Demo.locate"), "输出应保留 Owner.method 符号头：\n" + r.text);
        assertTrue(r.text.matches("(?s).*src/demo/Demo\\.java:\\d+-\\d+.*"),
                "输出应携带 chunk 行区间：\n" + r.text);
    }
}