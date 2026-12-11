package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class GrepToolTest {

    @TempDir
    Path temp;

    private ToolContext ctx(Path ws) {
        AgentSession s = new AgentSession("s1", ws, "local-stub");
        return new ToolContext(s, ws, s.additionalDirectories);
    }

    private Path sampleWs() throws Exception {
        Path ws = temp.resolve("ws");
        Files.createDirectories(ws.resolve("src"));
        Files.writeString(ws.resolve("src/A.java"), "line one\nneedle here\nplain\nneedle again\n");
        Files.writeString(ws.resolve("src/B.txt"), "nothing\nNEEDLE upper\n");
        return ws;
    }

    @Test
    void contentModeCarriesFileLine() throws Exception {
        Path ws = sampleWs();
        ToolResult r = new GrepTool().execute(ctx(ws),
                Map.of("pattern", "needle", "output_mode", "content", "glob", "*.java"));
        assertTrue(r.ok);
        assertTrue(r.text.contains("src/A.java:2:needle here"), r.text);
        assertTrue(r.text.contains("src/A.java:4:needle again"), r.text);
    }

    @Test
    void countAndCaseInsensitive() throws Exception {
        Path ws = sampleWs();
        ToolResult r = new GrepTool().execute(ctx(ws),
                Map.of("pattern", "needle", "output_mode", "count", "-i", true));
        assertTrue(r.ok);
        assertTrue(r.text.contains("src/A.java:2"), r.text);
        assertTrue(r.text.contains("src/B.txt:1"), r.text);
    }

    @Test
    void headLimitTruncates() throws Exception {
        Path ws = sampleWs();
        ToolResult r = new GrepTool().execute(ctx(ws),
                Map.of("pattern", "needle", "output_mode", "content", "head_limit", 1));
        assertTrue(r.ok);
        assertTrue(r.text.contains("head_limit=1"), r.text);
    }

    @Test
    void multilineStaysOnJavaEngine() throws Exception {
        Path ws = temp.resolve("ws");
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("M.java"), "foo start\nmiddle\nbar end\n");
        ToolResult r = new GrepTool().execute(ctx(ws),
                Map.of("pattern", "foo.*bar", "output_mode", "content", "multiline", true));
        assertTrue(r.ok);
        assertTrue(r.text.contains("M.java:1:"), r.text);
    }

    @Test
    void ripgrepFastPathMatchesJavaSemantics() throws Exception {
        String rg = discoverRg();
        assumeTrue(rg != null, "本机无 ripgrep，跳过 rg 快路径对照");
        System.setProperty("codeagent.rg", rg);
        GrepTool.resetRgCache();
        try {
            Path ws = sampleWs();
            ToolResult r = new GrepTool().execute(ctx(ws),
                    Map.of("pattern", "needle", "output_mode", "content", "glob", "*.java"));
            assertTrue(r.ok);
            assertTrue(r.text.contains("src/A.java:2:needle here"), r.text);
            assertTrue(r.text.contains("src/A.java:4:needle again"), r.text);
            ToolResult files = new GrepTool().execute(ctx(ws),
                    Map.of("pattern", "needle", "output_mode", "files_with_matches"));
            assertTrue(files.text.contains("src/A.java"), files.text);
            ToolResult count = new GrepTool().execute(ctx(ws),
                    Map.of("pattern", "needle", "output_mode", "count"));
            assertTrue(count.text.contains("src/A.java:2"), count.text);
        } finally {
            System.clearProperty("codeagent.rg");
            GrepTool.resetRgCache();
        }
    }

    private static String discoverRg() {
        String prop = System.getProperty("codeagent.rg");
        if (prop != null && Files.isExecutable(Path.of(prop))) {
            return prop;
        }
        String env = System.getenv("CODEAGENT_RG");
        if (env != null && Files.isExecutable(Path.of(env))) {
            return env;
        }
        for (String p : new String[]{"/opt/homebrew/bin/rg", "/usr/local/bin/rg", "/usr/bin/rg"}) {
            if (Files.isExecutable(Path.of(p))) {
                return p;
            }
        }
        return null;
    }
}