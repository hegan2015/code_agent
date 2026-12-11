package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScratchRunToolTest {

    @TempDir
    Path temp;

    @Test
    void compilesAndRunsProbeWithArgs() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        AgentSession s = new AgentSession("s", ws, "local-stub");
        ToolContext c = new ToolContext(s, ws, s.additionalDirectories);

        String src = """
                package scratchpkg;
                public class Hello {
                    public static void main(String[] args) {
                        System.out.println("probe-says=" + (args.length == 0 ? "" : args[0]));
                    }
                }
                """;
        ToolResult r = new ScratchRunTool().execute(c, Map.of(
                "files", List.of(Map.of("path", "scratchpkg/Hello.java", "content", src)),
                "main_class", "scratchpkg.Hello",
                "args", List.of("lift-up")));

        assertTrue(r.ok, r.text);
        assertTrue(r.text.contains("probe-says=lift-up"), r.text);
        assertTrue(r.text.contains("exit_code=0"), r.text);
        assertTrue(Files.isDirectory(ws.resolve(".tmp/scratch")), "探针产物应留在工作区 .tmp 下");
    }

    @Test
    void compileFailureKeepsSourceAndFails() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        AgentSession s = new AgentSession("s", ws, "local-stub");
        ToolContext c = new ToolContext(s, ws, s.additionalDirectories);

        ToolResult r = new ScratchRunTool().execute(c, Map.of(
                "files", List.of(Map.of("path", "bad/Broken.java", "content", "package bad; class Broken {")),
                "main_class", "bad.Broken"));

        assertFalse(r.ok);
        assertTrue(r.text.contains("探针编译失败"), r.text);
    }

    @Test
    void rejectsPathEscape() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        AgentSession s = new AgentSession("s", ws, "local-stub");
        ToolContext c = new ToolContext(s, ws, s.additionalDirectories);
        ScratchRunTool tool = new ScratchRunTool();

        ToolResult escape = tool.execute(c, Map.of(
                "files", List.of(Map.of("path", "../evil/Evil.java", "content", "class Evil {}")),
                "main_class", "Evil"));
        assertFalse(escape.ok);
        assertTrue(escape.text.contains("越出"), escape.text);

        ToolResult badMain = tool.execute(c, Map.of(
                "files", List.of(Map.of("path", "ok/Ok.java", "content", "class Ok {}")),
                "main_class", "ok.Ok; rm -rf /"));
        assertFalse(badMain.ok);
        assertTrue(badMain.text.contains("main_class"), badMain.text);
    }
}
