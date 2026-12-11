package com.codeagent.distill;

import com.codeagent.agent.AgentSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DistillStoreTest {

    @TempDir
    Path tmp;

    private DistillStore store = new DistillStore();

    @Test
    void recordsFailureThenSuccessAndDedupes() throws Exception {
        Path ws = Files.createDirectory(tmp.resolve("ws"));
        AgentSession s = new AgentSession("s_distill", ws, "local-stub");
        List<DistillStore.Observed> log = List.of(
                new DistillStore.Observed("Bash", Map.of("command", "mvn test"), false,
                        "BUILD FAILURE: Foo.java:12 cannot find symbol"),
                new DistillStore.Observed("Bash", Map.of("command", "mvn test -DskipTests=false"), true,
                        "BUILD SUCCESS"));

        assertEquals(1, store.observe(s, log));
        assertEquals(0, store.observe(s, log), "同一修复对幂等：压缩前/轮末重复观察不重复计数");

        Path f = store.file(ws);
        assertTrue(Files.isRegularFile(f));
        List<String> lines = Files.readAllLines(f);
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("\"count\":1"));
        assertTrue(lines.get(0).contains("BUILD FAILURE"));
    }

    @Test
    void hintsPickRelevantEntriesOnly() throws Exception {
        Path ws = Files.createDirectory(tmp.resolve("ws2"));
        AgentSession s = new AgentSession("s_distill2", ws, "local-stub");
        store.observe(s, List.of(
                new DistillStore.Observed("Bash", Map.of("command", "mvn test"), false,
                        "BUILD FAILURE: Foo.java:12 cannot find symbol"),
                new DistillStore.Observed("Bash", Map.of("command", "mvn test"), true,
                        "BUILD SUCCESS")));

        String hit = store.hints(ws, "帮忙修一下 mvn 编译报错 Foo.java 的符号找不到");
        assertTrue(hit.contains("蒸馏经验"));
        assertTrue(hit.contains("mvn test"));

        String miss = store.hints(ws, "写一段介绍项目背景的 README");
        assertEquals("", miss);
    }

    @Test
    void noPairMeansNoEntry() throws Exception {
        Path ws = Files.createDirectory(tmp.resolve("ws3"));
        AgentSession s = new AgentSession("s_distill3", ws, "local-stub");
        assertEquals(0, store.observe(s, List.of(
                new DistillStore.Observed("ReadFile", Map.of("path", "A.java"), false, "文件不存在"))));
        assertFalse(Files.exists(store.file(ws)));
    }
}
