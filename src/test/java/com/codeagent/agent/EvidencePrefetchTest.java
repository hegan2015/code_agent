package com.codeagent.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EvidencePrefetchTest {

    @TempDir
    Path temp;

    @Test
    void focusFilesAddSecondQueryWithPaths() {
        AgentSession s = new AgentSession("s1", temp, "local-stub");
        s.focusFiles.add("src/a/Foo.java");
        List<String> queries = EvidencePrefetch.queries(s, "这个文件做什么");
        assertEquals(2, queries.size());
        assertEquals("这个文件做什么", queries.get(0));
        assertTrue(queries.get(1).contains("src/a/Foo.java"));
        assertTrue(queries.get(1).contains("Foo.java"));

        List<String> once = EvidencePrefetch.queries(s, "解释 src/a/Foo.java 的职责");
        assertEquals(1, once.size());
        assertEquals(1, EvidencePrefetch.queries(new AgentSession("s2", temp, "local-stub"), "问个问题").size());
    }

    @Test
    void mergesAndDeduplicatesBodiesWithBudget() {
        String merged = EvidencePrefetch.mergeSearchBodies(List.of(
                "src/A.java:1 - 第一行\nsrc/A.java:2 - 第二行",
                "src/A.java:1 - 第一行\n  src/B.java:9 - 新增  "));
        assertTrue(merged.contains("src/A.java:1 - 第一行"));
        assertTrue(merged.contains("src/B.java:9 - 新增"));
        assertEquals(1, merged.split("src/A.java:1 - 第一行", -1).length - 1);

        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 600; i++) {
            huge.append("line-").append(i).append("-").append("x".repeat(20)).append('\n');
        }
        String clipped = EvidencePrefetch.mergeSearchBodies(List.of(huge.toString()));
        assertTrue(clipped.contains("按预算截断"));
        assertTrue(clipped.length() < 4500);
        assertEquals("", EvidencePrefetch.mergeSearchBodies(List.of()));
        assertEquals("", EvidencePrefetch.mergeSearchBodies(null));
    }

    @Test
    void focusSnippetsReadsSafeRecentFilesOnly() throws Exception {
        Path src = Files.createDirectories(temp.resolve("src"));
        StringBuilder content = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            content.append("line ").append(i).append('\n');
        }
        Files.writeString(src.resolve("Foo.java"), content.toString());
        Files.writeString(temp.resolve("outside.txt"), "outside");

        String snippet = EvidencePrefetch.focusSnippets(temp,
                List.of("/etc/passwd", "../outside.txt", "src/missing.java", "src/Foo.java"));
        assertTrue(snippet.contains("[焦点文件 src/Foo.java]"));
        assertTrue(snippet.contains("line 0"));
        assertTrue(snippet.contains("line 11"));
        assertFalse(snippet.contains("line 12"));
        assertFalse(snippet.contains("outside"));

        assertEquals("", EvidencePrefetch.focusSnippets(temp, List.of()));
        assertEquals("", EvidencePrefetch.focusSnippets(null, List.of("src/Foo.java")));
    }
}
