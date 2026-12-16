package com.codeagent.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RollbackAdvisorTest {

    @TempDir
    Path temp;

    @Test
    void quotesUnsafePathsAndFiltersTraversal() {
        List<String> commands = RollbackAdvisor.gitRestoreCommands(
                List.of("src/A.java", "a b.txt", "/abs/x", "../evil.txt", "./a'b.txt"), true);
        assertEquals(1, commands.size());
        String cmd = commands.get(0);
        assertTrue(cmd.startsWith("git checkout -- src/A.java 'a b.txt' "), cmd);
        assertTrue(cmd.contains("'a'\"'\"'b.txt'"), cmd);
        assertFalse(cmd.contains("evil"), cmd);
        assertFalse(cmd.contains("/abs/x"), cmd);
        assertTrue(RollbackAdvisor.gitRestoreCommands(List.of("A.java"), false).isEmpty());
    }

    @Test
    void gitSuggestionPointsToRestoreAndUntrackedWarning() throws Exception {
        Files.createDirectories(temp.resolve(".git"));
        RollbackAdvisor.Suggestion s = RollbackAdvisor.suggest(
                temp, "s1", List.of("src/A.java"), null, false);
        assertEquals(List.of("git checkout -- src/A.java"), s.commands());
        assertTrue(s.summary().contains("git checkout -- src/A.java"));
        assertTrue(s.summary().contains("未跟踪"));
        assertTrue(s.note().contains("不会自动执行"));
        assertTrue(s.toMap().containsKey("summary"));
        assertFalse(s.toMap().containsKey("checkpoint_round"));

        RollbackAdvisor.Suggestion withCp = RollbackAdvisor.suggest(
                temp, "s1", List.of("src/A.java"), 5, false);
        assertTrue(withCp.toMap().containsKey("checkpoint_round"));
    }

    @Test
    void nonGitFallsBackToCheckpointOrManualList() {
        RollbackAdvisor.Suggestion cp = RollbackAdvisor.suggest(
                temp, "s2", List.of("src/A.java"), 3, false);
        assertTrue(cp.commands().isEmpty());
        assertTrue(cp.summary().contains("第 3 轮检查点"));
        assertEquals(3, cp.toMap().get("checkpoint_round"));

        Path other = temp.resolve("no-git");
        RollbackAdvisor.Suggestion manual = RollbackAdvisor.suggest(
                other, "s3", List.of("src/A.java"), null, false);
        assertTrue(manual.commands().isEmpty());
        assertTrue(manual.summary().contains("src/A.java"));
        assertTrue(manual.summary().contains("手动恢复"));

        RollbackAdvisor.Suggestion none = RollbackAdvisor.suggest(other, "s4", List.of(), null, false);
        assertTrue(none.summary().contains("无需回滚"));
    }

    @Test
    void gitFlagOverrideWorks() {
        Map<String, Object> map = RollbackAdvisor.suggest(
                temp, "s5", List.of("A.java"), null, true).toMap();
        assertEquals(List.of("git checkout -- A.java"), map.get("commands"));
    }
}
