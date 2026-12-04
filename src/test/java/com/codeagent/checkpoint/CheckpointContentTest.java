package com.codeagent.checkpoint;

import com.codeagent.config.AppProps;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CheckpointContentTest {

    @TempDir
    Path temp;

    private CheckpointService service;

    @BeforeEach
    void setUp() throws Exception {
        AppProps props = new AppProps();
        props.setHome(temp.toString());
        service = new CheckpointService(props);
        Path dir = Files.createDirectories(temp.resolve("checkpoints").resolve("s_test1").resolve("r7"));
        String b64 = Base64.getEncoder().encodeToString("old content\n".getBytes(StandardCharsets.UTF_8));
        Files.writeString(dir.resolve("0000000000000000001-000001.json"),
                "{\"path\":\"src/A.java\",\"round\":7,\"created_at\":1,\"existed\":true,"
                        + "\"bytes\":12,\"content_b64\":\"" + b64 + "\"}");
        Files.writeString(dir.resolve("0000000000000000002-000002.json"),
                "{\"path\":\"src/new.java\",\"round\":7,\"created_at\":2,\"existed\":false}");
    }

    @Test
    void returnsSnapshotContentForExistingFile() {
        Map<String, Object> m = service.content("s_test1", 7, "src/A.java");
        assertEquals("src/A.java", m.get("path"));
        assertEquals(true, m.get("existed"));
        assertEquals("old content\n", m.get("content"));
    }

    @Test
    void missingFileSnapshotReportsExistedFalseWithoutContent() {
        Map<String, Object> m = service.content("s_test1", 7, "src/new.java");
        assertEquals(false, m.get("existed"));
        assertEquals(null, m.get("content"));
    }

    @Test
    void rejectsUnknownPathRoundAndSession() {
        assertThrows(IllegalArgumentException.class, () -> service.content("s_test1", 7, "nope.java"));
        assertThrows(IllegalArgumentException.class, () -> service.content("s_test1", 9, "src/A.java"));
        assertThrows(IllegalArgumentException.class, () -> service.content("s_test1", 0, "src/A.java"));
        assertThrows(IllegalArgumentException.class, () -> service.content("../x", 7, "src/A.java"));
    }
}
