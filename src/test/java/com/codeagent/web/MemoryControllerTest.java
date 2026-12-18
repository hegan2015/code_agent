package com.codeagent.web;

import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionManager;
import com.codeagent.config.AppProps;
import com.codeagent.memory.MemoryService;
import com.codeagent.store.SessionStore;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MemoryControllerTest {

    @TempDir
    Path temp;

    @Test
    void listResolvesPersistedArchivedAndLiveSessionWorkspaces() throws Exception {
        Path defaultWs = temp.resolve("default");
        Path tetris = temp.resolve("tetris");
        Path mario = temp.resolve("mario");
        Path liveWs = temp.resolve("cannon-bee");
        Files.createDirectories(defaultWs);
        Files.createDirectories(tetris);
        Files.createDirectories(mario);
        Files.createDirectories(liveWs);

        AppProps props = new AppProps();
        props.setHome(temp.resolve("home").toString());
        props.setWorkspace(defaultWs.toString());
        SessionStore store = new SessionStore(props);
        MemoryService memory = new MemoryService(props);
        memory.write(defaultWs, "project", null, "默认项目", "经验", "默认项目");
        memory.write(tetris, "project", null, "俄罗斯方块", "经验", "俄罗斯方块");
        memory.write(mario, "project", null, "马里奥", "经验", "马里奥");
        memory.write(liveWs, "project", null, "打蜜蜂", "经验", "打蜜蜂");

        String persistedId = "s_persisted01";
        writeTrajectory(store.projectDir(tetris.toString()).resolve(persistedId + ".jsonl"),
                persistedId, tetris.toString());
        String archivedId = "s_archived02";
        writeTrajectory(store.projectDir(mario.toString()).resolve("archive").resolve(archivedId + ".jsonl"),
                archivedId, mario.toString());

        SessionManager sessions = mock(SessionManager.class);
        String liveId = "s_live03";
        when(sessions.get(liveId)).thenReturn(new AgentSession(liveId, liveWs, "local-stub"));
        when(sessions.get(persistedId)).thenThrow(new IllegalArgumentException("无此会话"));
        when(sessions.get(archivedId)).thenThrow(new IllegalArgumentException("无此会话"));
        MemoryController controller = new MemoryController(sessions, store, props, memory);

        assertListed(controller.list(persistedId, null, null, null), tetris, "俄罗斯方块");
        assertListed(controller.list(archivedId, null, null, null), mario, "马里奥");
        assertListed(controller.list(liveId, null, null, null), liveWs, "打蜜蜂");
        assertListed(controller.list("s_unknown04", null, null, null), defaultWs, "默认项目");
        assertListed(controller.list(null, null, null, null), defaultWs, "默认项目");
        assertListed(controller.list(persistedId, mario.toString(), null, null), mario, "马里奥");
    }

    private void writeTrajectory(Path file, String id, String workspace) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{\"seq\":1,\"event\":\"session_start\",\"session_id\":\"" + id
                + "\",\"workspace\":\"" + workspace + "\",\"mode\":\"ASK\",\"model\":\"local-stub\"}\n");
    }

    @SuppressWarnings("unchecked")
    private static void assertListed(Map<String, Object> out, Path workspace, String expectedBody) {
        assertEquals(workspace.toAbsolutePath().normalize().toString(), out.get("workspace"));
        assertEquals(1, ((Number) out.get("count")).intValue());
        var entries = (List<Map<String, Object>>) out.get("entries");
        assertEquals(1, entries.size());
        assertTrue(String.valueOf(entries.get(0).get("title")).contains(expectedBody));
    }
}
