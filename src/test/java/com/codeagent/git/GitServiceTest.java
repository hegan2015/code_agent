package com.codeagent.git;

import java.util.HashMap;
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

    @Test
    void diffReportsPerFileBeforeAfterAndSkipsUnsafeContent() throws Exception {
        Files.writeString(ws.resolve("a.txt"), "old-a\n");
        Files.writeString(ws.resolve("b.txt"), "old-b\n");
        run("git", "add", "-A");
        run("git", "commit", "-q", "-m", "init");

        Files.writeString(ws.resolve("a.txt"), "new-a\n");
        Files.delete(ws.resolve("b.txt"));
        Files.writeString(ws.resolve("c.md"), "# new\n");
        Files.writeString(ws.resolve(".env"), "SECRET=1\n");
        Files.write(ws.resolve("pic.png"), new byte[]{1, 0, 2});

        Map<String, Object> d = git.diff(ws, null);
        assertEquals(true, d.get("is_repo"));
        Map<String, Map<String, Object>> byPath = new HashMap<>();
        for (Object o : (List<?>) d.get("files")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> f = (Map<String, Object>) o;
            byPath.put(String.valueOf(f.get("path")), f);
        }
        assertTrue(byPath.containsKey("a.txt"), "keys=" + byPath.keySet() + " raw=" + d.get("files"));
        Map<String, Object> a = byPath.get("a.txt");
        assertEquals("modified", a.get("status"));
        assertEquals("old-a\n", a.get("before"));
        assertEquals("new-a\n", a.get("after"));
        assertEquals("deleted", byPath.get("b.txt").get("status"));
        assertEquals(null, byPath.get("b.txt").get("after"));
        assertEquals("untracked", byPath.get("c.md").get("status"));
        assertEquals("敏感路径，不读取内容", byPath.get(".env").get("skipped"));
        assertEquals(true, byPath.get("pic.png").get("binary"));
    }

    @Test
    void diffOnNonRepoSaysSoWithoutFiles() throws Exception {
        Path plain = Files.createDirectories(temp.resolve("plain"));
        Map<String, Object> d = git.diff(plain, null);
        assertEquals(false, d.get("is_repo"));
        assertEquals(List.of(), d.get("files"));
        assertTrue(String.valueOf(d.get("note")).contains("git"));
    }

    @Test
    void diffPathFilterLimitsResultsAndRejectsEscape() throws Exception {
        Files.writeString(ws.resolve("a.txt"), "1\n");
        Files.writeString(ws.resolve("keep.txt"), "x\n");
        run("git", "add", "-A");
        run("git", "commit", "-q", "-m", "init");
        Files.writeString(ws.resolve("a.txt"), "2\n");
        Files.writeString(ws.resolve("keep.txt"), "y\n");

        Map<String, Object> d = git.diff(ws, "a.txt");
        assertEquals(1, d.get("count"));
        assertThrows(IllegalArgumentException.class, () -> git.diff(ws, "../escape"));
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
