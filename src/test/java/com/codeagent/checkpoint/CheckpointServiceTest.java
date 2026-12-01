package com.codeagent.checkpoint;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.tool.ToolContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CheckpointServiceTest {

    @TempDir
    Path temp;

    private CheckpointService service;
    private AgentSession session;
    private ToolContext ctx;
    private Path ws;

    @BeforeEach
    void setUp() throws Exception {
        AppProps props = new AppProps();
        props.setHome(temp.resolve("home").toString());
        service = new CheckpointService(props);
        ws = Files.createDirectories(temp.resolve("ws"));
        session = new AgentSession("s_test", ws, "local-stub");
        ctx = new ToolContext(session, ws, List.of());
    }

    @Test
    void revertRestoresBeforeImageAndDeletesCreatedFiles() throws Exception {
        Path file = ws.resolve("a.txt");
        Files.writeString(file, "v1\n");
        assertEquals(1, service.capture(ctx, Map.of("path", "a.txt"), 1));
        Files.writeString(file, "v2\n");

        Path created = ws.resolve("new.txt");
        service.capture(ctx, Map.of("path", "new.txt"), 2);
        Files.writeString(created, "created\n");
        service.capture(ctx, Map.of("path", "new.txt"), 3);
        Files.writeString(created, "created v2\n");

        Map<String, Object> out = service.revert(session, 1);

        assertEquals("v1\n", Files.readString(file));
        assertFalse(Files.exists(created));
        assertEquals(3, ((List<?>) out.get("rounds")).size());
        assertTrue(((List<?>) out.get("errors")).isEmpty());
    }

    @Test
    void revertIsIdempotentAndKeepsSnapshots() throws Exception {
        Path file = ws.resolve("b.txt");
        Files.writeString(file, "one");
        service.capture(ctx, Map.of("path", "b.txt"), 1);
        Files.writeString(file, "two");

        service.revert(session, 1);
        assertEquals("one", Files.readString(file));
        service.revert(session, 1);
        assertEquals("one", Files.readString(file));
        assertEquals(1, service.list(session.id).size());
    }

    @Test
    void captureOutsideWorkspaceIsIgnored() {
        Path outside = temp.resolve("outside.txt");
        assertNull(service.capture(ctx, Map.of("path", outside.toString()), 1));
        assertNull(service.capture(ctx, Map.of("path", "../outside.txt"), 1));
        assertTrue(service.list(session.id).isEmpty());
    }

    @Test
    void revertRejectsSymlinkEscape() throws Exception {
        Path outside = Files.createDirectories(temp.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "original\n");
        Files.createSymbolicLink(ws.resolve("link"), outside);

        Path rdir = temp.resolve("home").resolve("checkpoints").resolve(session.id).resolve("r1");
        Files.createDirectories(rdir);
        Files.writeString(rdir.resolve("0000000000000000001-000001.json"),
                "{\"path\":\"link/secret.txt\",\"round\":1,\"created_at\":1,\"existed\":true,\"bytes\":7,"
                        + "\"content_b64\":\"" + Base64.getEncoder().encodeToString("hacked\n".getBytes()) + "\"}");
        Files.writeString(rdir.resolve("0000000000000000002-000002.json"),
                "{\"path\":\"link/new.txt\",\"round\":1,\"created_at\":2,\"existed\":false}");

        Map<String, Object> out = service.revert(session, 1);

        assertEquals("original\n", Files.readString(outside.resolve("secret.txt")));
        assertFalse(Files.exists(outside.resolve("new.txt")));
        assertFalse(((List<?>) out.get("errors")).isEmpty());
        assertTrue(((List<?>) out.get("restored")).isEmpty());
    }
}
