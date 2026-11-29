package com.codeagent.store;

import com.codeagent.config.AppProps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionStoreTest {

    @TempDir
    Path temp;

    @Test
    void restartPreservesSessionUntilExplicitArchive() throws Exception {
        Path workspace = temp.resolve("workspace");
        Files.createDirectories(workspace);
        AppProps props = new AppProps();
        props.setHome(temp.resolve("home").toString());
        props.setWorkspace(workspace.toString());
        SessionStore layout = new SessionStore(props);
        Path project = layout.projectDir(workspace.toString());
        Files.createDirectories(project);
        String id = "s_restart0001";
        Path trajectory = project.resolve(id + ".jsonl");
        Files.writeString(trajectory, "{\"event\":\"session_start\",\"seq\":1,\"session_id\":\""
                + id + "\",\"workspace\":\"" + workspace + "\",\"mode\":\"ASK\",\"model\":\"local-stub\"}\n");

        SessionStore restarted = new SessionStore(props);

        assertTrue(Files.exists(trajectory));
        assertTrue(restarted.list().stream().anyMatch(row -> id.equals(row.get("session_id"))));
        assertTrue(restarted.listArchived().isEmpty());

        restarted.archive(id);

        assertFalse(Files.exists(trajectory));
        assertTrue(Files.exists(project.resolve("archive").resolve(id + ".jsonl")));
        assertEquals(id, restarted.listArchived().getFirst().get("session_id"));
    }
}
