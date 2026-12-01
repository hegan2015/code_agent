package com.codeagent.git;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitServiceTest {

    @TempDir
    Path temp;

    private final GitService git = new GitService();
    private Path ws;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(hasGit(), "本机无 git，跳过");
        ws = Files.createDirectories(temp.resolve("ws"));
        run("git", "init", "-q");
        run("git", "config", "user.email", "test@example.com");
        run("git", "config", "user.name", "test");
    }

    @Test
    void commitsOnlySelectedFilesAndReportsSha() throws Exception {
        Files.writeString(ws.resolve("a.txt"), "1");
        Files.writeString(ws.resolve("b.txt"), "1");
        run("git", "add", "-A");
        run("git", "commit", "-q", "-m", "init");

        Files.writeString(ws.resolve("a.txt"), "2");
        Files.writeString(ws.resolve("b.txt"), "2");
        Map<String, Object> r = git.commit(ws, List.of("a.txt"), "update a", false);

        assertTrue((Boolean) r.get("ok"));
        assertTrue((Boolean) r.get("committed"));
        assertNotEquals(null, r.get("commit"));
        String status = run("git", "status", "--porcelain");
        assertTrue(status.contains("b.txt"), "未勾选文件应保持未暂存：" + status);
        assertTrue(!status.contains("a.txt"));
    }

    @Test
    void rejectsSensitiveOrEscapingPaths() {
        assertThrows(IllegalArgumentException.class, () -> git.commit(ws, List.of(".env"), "x", false));
        assertThrows(IllegalArgumentException.class, () -> git.commit(ws, List.of("../oops.txt"), "x", false));
        assertThrows(IllegalArgumentException.class, () -> git.commit(ws, List.of("-f"), "x", false));
        assertThrows(IllegalArgumentException.class, () -> git.commit(ws, List.of(), "x", false));
    }

    @Test
    void rejectsBlankMessage() {
        assertThrows(IllegalArgumentException.class, () -> git.commit(ws, List.of("a.txt"), "  ", false));
    }

    @Test
    void emptySelectionOfChangedFilesFailsWithoutCommit() throws Exception {
        Files.writeString(ws.resolve("a.txt"), "1");
        run("git", "add", "-A");
        run("git", "commit", "-q", "-m", "init");
        Map<String, Object> r = git.commit(ws, List.of("a.txt"), "no change", false);
        assertEquals(false, r.get("committed"));
    }

    private boolean hasGit() {
        try {
            return run("git", "--version").contains("git version");
        } catch (Exception e) {
            return false;
        }
    }

    private String run(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(ws != null ? ws.toFile() : temp.toFile())
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        p.waitFor();
        return out;
    }
}
