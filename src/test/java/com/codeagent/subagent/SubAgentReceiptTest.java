package com.codeagent.subagent;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.builtin.Evidence;
import com.codeagent.tool.builtin.TaskLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubAgentReceiptTest {

    @TempDir
    Path temp;

    private static Map<String, Object> changed(String path, String change) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        m.put("change", change);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static List<String> issues(Map<String, Object> check) {
        return (List<String>) check.get("issues");
    }

    @Test
    void passesWhenClaimedFilesExistAndAreFresh() throws Exception {
        Path f = temp.resolve("src/a.txt");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "x");
        long start = System.currentTimeMillis() - 1000;
        Map<String, Object> check = SubAgentRunner.receiptCheck(temp, "task_1", start,
                List.of(changed("src/a.txt", "modified")));
        assertEquals(true, check.get("ok"));
        assertEquals(1, check.get("checked_files"));
    }

    @Test
    void flagsMissingOrStaleOrDeletedClaims() throws Exception {
        Path stale = temp.resolve("old.txt");
        Files.writeString(stale, "x");
        Files.setLastModifiedTime(stale, FileTime.fromMillis(System.currentTimeMillis() - 120_000));
        Files.writeString(temp.resolve("still-here.txt"), "x");
        Map<String, Object> check = SubAgentRunner.receiptCheck(temp, "task_1", System.currentTimeMillis(),
                List.of(changed("missing.txt", "modified"),
                        changed("old.txt", "modified"),
                        changed("still-here.txt", "deleted")));
        assertFalse((Boolean) check.get("ok"));
        List<String> issues = issues(check);
        assertEquals(3, issues.size());
        assertTrue(issues.stream().anyMatch(s -> s.contains("文件不存在：missing.txt")));
        assertTrue(issues.stream().anyMatch(s -> s.contains("早于任务开始：old.txt")));
        assertTrue(issues.stream().anyMatch(s -> s.contains("声明删除但文件仍存在：still-here.txt")));
    }

    @Test
    void validatesCitationsAgainstRealFilesAndLines() throws Exception {
        Path f = temp.resolve("src/Cite.java");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "line1\nline2\nline3\n");

        Map<String, Object> good = new LinkedHashMap<>();
        good.put("file", "src/Cite.java");
        good.put("line", 2);
        good.put("reason", "在这里看到入口");
        Map<String, Object> check = SubAgentRunner.receiptCheck(temp, "task_1", 0, List.of(), List.of(good));
        assertEquals(true, check.get("ok"), issues(check).toString());

        Map<String, Object> ghost = new LinkedHashMap<>();
        ghost.put("file", "src/Ghost.java");
        ghost.put("line", 1);
        Map<String, Object> bad = SubAgentRunner.receiptCheck(temp, "task_1", 0, List.of(), List.of(ghost));
        assertFalse((Boolean) bad.get("ok"));
        assertTrue(issues(bad).stream().anyMatch(s -> s.contains("引用文件不存在：src/Ghost.java")));

        Map<String, Object> tooFar = new LinkedHashMap<>();
        tooFar.put("file", "src/Cite.java");
        tooFar.put("line", 99);
        Map<String, Object> outOfRange = SubAgentRunner.receiptCheck(temp, "task_1", 0, List.of(), List.of(tooFar));
        assertTrue(issues(outOfRange).stream().anyMatch(s -> s.contains("引用行号超出文件长度")));

        Map<String, Object> none = SubAgentRunner.receiptCheck(temp, "task_1", 0, List.of(), List.of());
        assertFalse((Boolean) none.get("ok"));
        assertTrue(issues(none).stream().anyMatch(s -> s.contains("缺少有效 citations")));
    }

    @Test
    void flagsCompletedLedgerItemWithoutEvidence() throws Exception {
        Path ws = temp.resolve("ws");
        Files.createDirectories(ws);
        AgentSession child = new AgentSession("task_1", ws, "local-stub");
        ToolContext ctx = new ToolContext(child, ws, child.additionalDirectories);
        Map<String, Object> add = new LinkedHashMap<>();
        add.put("op", "add");
        add.put("content", "改代码");
        add.put("acceptance", "mvn -q test");
        TaskLedger.Applied applied = TaskLedger.apply(ctx, List.of(add));
        String id = String.valueOf(applied.tasks().get(0).get("id"));
        Evidence.record(ctx, id, "mvn -q test", true, "exit_code=0");
        Map<String, Object> done = new LinkedHashMap<>();
        done.put("op", "update");
        done.put("id", id);
        done.put("status", "completed");
        TaskLedger.apply(ctx, List.of(done));

        Map<String, Object> ok = SubAgentRunner.receiptCheck(ws, "task_1", 0, List.of());
        assertEquals(true, ok.get("ok"));

        Files.delete(Evidence.file(ws, "task_1"));
        Map<String, Object> bad = SubAgentRunner.receiptCheck(ws, "task_1", 0, List.of());
        assertFalse((Boolean) bad.get("ok"));
        assertTrue(issues(bad).stream().anyMatch(s -> s.contains("验收命令无通过证据")));
    }
}
