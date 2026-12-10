package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentSession;
import com.codeagent.checkpoint.CheckpointService;
import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.lsp.LspManager;
import com.codeagent.team.TeamOwnership;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RenameSymbolToolTest {

    @TempDir
    Path temp;

    private Path ws;
    private ToolContext ctx;
    private RenameSymbolTool tool;
    private TeamOwnership ownership;

    @BeforeEach
    void setUp() throws Exception {
        AppProps props = new AppProps();
        props.setHome(temp.resolve("home").toString());
        Files.createDirectories(temp.resolve("home"));
        ws = Files.createDirectories(temp.resolve("ws"));
        AgentSession session = new AgentSession("s_rename", ws, "local-stub");
        ctx = new ToolContext(session, ws, List.of());
        ownership = new TeamOwnership();
        LspManager lsp = new LspManager(new SettingsStore(props));
        tool = new RenameSymbolTool(new CheckpointService(props), ownership, lsp);
    }

    @Test
    void dryRunListsEditsAndWritesNothing() throws Exception {
        Path a = ws.resolve("A.java");
        Files.writeString(a, "class A {\n  int calc = 1;\n  int scalc = 2;\n  // calc 注释\n}\n");
        Path b = ws.resolve("B.java");
        Files.writeString(b, "class B { void f() { new A().calc = 3; } }\n");
        String before = Files.readString(a);

        ToolResult r = tool.execute(ctx, Map.of("symbol", "calc", "new_name", "compute"));
        assertTrue(r.ok, r.text);
        assertTrue(r.text.contains("dry-run"));
        assertTrue(r.text.contains("A.java"));
        assertTrue(r.text.contains("B.java"));
        assertEquals(before, Files.readString(a), "dry-run 不得改文件");
    }

    @Test
    void confirmAppliesWholeWordAcrossFiles() throws Exception {
        Path a = ws.resolve("A.java");
        Files.writeString(a, "class A {\n  int calc = 1;\n  int scalc = 2;\n}\n");
        Path b = ws.resolve("B.java");
        Files.writeString(b, "class B { int calc = 0; void f() { calc++; } }\n");

        ToolResult r = tool.execute(ctx, Map.of("symbol", "calc", "new_name", "compute", "confirm", true));
        assertTrue(r.ok, r.text);
        String afterA = Files.readString(a);
        assertTrue(afterA.contains("int compute = 1;"));
        assertTrue(afterA.contains("int scalc = 2;"), "scalc 不应被替换");
        assertTrue(Files.readString(b).contains("int compute = 0;"));
        assertEquals(2, r.changes.size());
        assertEquals("A.java", r.change.get("path"));
    }

    @Test
    void rejectsOverLimitAndSuggestsScope() throws Exception {
        Path big = ws.resolve("Big.java");
        Files.writeString(big, "x ".repeat(0) + ("calc ".repeat(201)));
        ToolResult r = tool.execute(ctx, Map.of("symbol", "calc", "new_name", "compute", "confirm", true));
        assertFalse(r.ok);
        assertTrue(r.text.contains("超过单次上限"));
        assertTrue(r.text.contains("scope"));
    }

    @Test
    void scopeNarrowsScan() throws Exception {
        Files.createDirectories(ws.resolve("sub"));
        Path top = ws.resolve("Top.java");
        Files.writeString(top, "int calc = 1;\n");
        Path sub = ws.resolve("sub/Sub.java");
        Files.writeString(sub, "int calc = 2;\n");

        ToolResult r = tool.execute(ctx, Map.of("symbol", "calc", "new_name", "compute", "scope", "sub"));
        assertTrue(r.ok, r.text);
        assertTrue(r.text.contains("Sub.java"));
        assertFalse(r.text.contains("Top.java"));
    }

    @Test
    void teamMemberCannotRenameOutsideOwns() throws Exception {
        ownership.register("t1", "lead", Map.of("m1", List.of("sub")));
        ctx.session.teamId = "t1";
        ctx.session.memberName = "m1";
        Files.createDirectories(ws.resolve("sub"));
        Files.writeString(ws.resolve("sub/In.java"), "int calc = 1;\n");
        Files.writeString(ws.resolve("Out.java"), "int calc = 2;\n");

        ToolResult r = tool.execute(ctx, Map.of("symbol", "calc", "new_name", "compute"));
        assertFalse(r.ok);
        assertTrue(r.text.contains("不属于本成员"));
        assertTrue(r.text.contains("Out.java"));
    }
}
