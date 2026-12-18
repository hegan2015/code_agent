package com.codeagent.store;

import com.codeagent.config.AppProps;
import java.math.BigDecimal;
import java.util.List;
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

    @Test
    void restoreStreamsSummaryBaselineAndKeepsWarnings() throws Exception {
        Path workspace = temp.resolve("workspace");
        Files.createDirectories(workspace);
        AppProps props = new AppProps();
        props.setHome(temp.resolve("home").toString());
        props.setWorkspace(workspace.toString());
        SessionStore store = new SessionStore(props);
        String id = "s_restore0002";
        Path project = store.projectDir(workspace.toString());
        Files.createDirectories(project);
        String body = String.join("\n",
                "{\"seq\":1,\"event\":\"session_start\",\"workspace\":\"" + workspace + "\",\"mode\":\"ASK\",\"model\":\"m\"}",
                "{\"seq\":2,\"event\":\"message\",\"role\":\"user\",\"content\":\"before\"}",
                "{\"seq\":3,\"event\":\"compressed\",\"kind\":\"summary\",\"summary\":\"old-sum\"}",
                "{\"seq\":4,\"event\":\"message\",\"role\":\"user\",\"content\":\"before-new\"}",
                "{\"seq\":5,\"event\":\"compressed\",\"kind\":\"summary\",\"summary\":\"new-sum\"}",
                "{\"seq\":6,\"event\":\"message\",\"role\":\"assistant\",\"content\":\"after\"}",
                "{\"seq\":7,\"event\":\"tool_call\",\"name\":\"LoadSkill\",\"args\":{\"skill\":\"demo\"}}",
                "{\"seq\":8,\"event\":\"result\",\"prompt_tokens\":10,\"completion_tokens\":3,\"cache_hit_tokens\":2,"
                        + "\"cache_miss_tokens\":8,\"cost_total\":1.5,\"currency\":\"CNY\",\"active_ms\":1200,\"rounds\":2}",
                "{\"seq\":10,\"event\":\"permission_ask\",\"request_id\":\"r2\"}",
                "{\"seq\":11,\"event\":\"message\",\"role\":\"user\",\"content\":\"tail\"}",
                "{\"seq\":12,\"event\":\"message\",\"role\":\"assistant");
        Files.writeString(project.resolve(id + ".jsonl"), body);

        SessionStore.Restored r = store.restore(id);

        assertEquals(3, r.history().size());
        assertEquals("[早前会话摘要] new-sum", r.history().get(0).content);
        assertEquals("after", r.history().get(1).content);
        assertEquals("tail", r.history().get(2).content);
        assertEquals(10, r.promptTokens());
        assertEquals(3, r.completionTokens());
        assertEquals(0, new BigDecimal("1.5").compareTo(r.cost()));
        assertEquals(1200, r.activeMs());
        assertEquals(2, r.rounds());
        assertEquals("CNY", r.costCurrency());
        assertEquals("ASK", r.mode());
        assertEquals("m", r.model());
        assertEquals(List.of("demo"), r.loadedSkills());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("seq 不连续：期望 9 实际 10")));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("末尾半截行已丢弃")));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("r2")));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("未收尾")));
        assertTrue(!r.warnings().stream().anyMatch(w -> w.contains("before") || w.contains("old-sum")));
    }
}
