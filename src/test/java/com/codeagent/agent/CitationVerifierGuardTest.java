package com.codeagent.agent;

import com.codeagent.index.FileIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 引用校验：裸文件名须索引唯一命中；行号须落在非空且与上下文代码词相容的行上。 */
class CitationVerifierGuardTest {

    @TempDir
    Path temp;

    private final FileIndex index = mock(FileIndex.class);

    private static Map<String, Object> hit(String path) {
        return Map.of("path", path, "dir", false);
    }

    @SuppressWarnings("unchecked")
    private static List<String> missing(Map<String, Object> out) {
        return (List<String>) out.get("missing");
    }

    @Test
    void ambiguousBareNameIsMissing() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("dup"));
        Files.createDirectories(ws.resolve("a"));
        Files.createDirectories(ws.resolve("b"));
        Files.writeString(ws.resolve("a/Util.java"), "class Util {}");
        Files.writeString(ws.resolve("b/Util.java"), "class Util {}");
        when(index.search(any(), anyString(), anyInt()))
                .thenReturn(List.of(hit("a/Util.java"), hit("b/Util.java")));

        Map<String, Object> out = new CitationVerifier(index)
                .summary(new AgentSession("s_c1", ws, "local-stub"), "见 Util.java 的实现");

        assertEquals(List.of("Util.java"), missing(out), "重名文件裸引用无法确定目标，须按 missing 处理");
    }

    @Test
    void uniqueBareNameIsVerified() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("uniq"));
        Files.createDirectories(ws.resolve("a"));
        Files.writeString(ws.resolve("a/Util.java"), "class Util {}");
        when(index.search(any(), anyString(), anyInt())).thenReturn(List.of(hit("a/Util.java")));

        Map<String, Object> out = new CitationVerifier(index)
                .summary(new AgentSession("s_c2", ws, "local-stub"), "见 Util.java 的实现");

        assertEquals(1, out.get("verified"));
        assertTrue(missing(out).isEmpty());
    }

    @Test
    void outOfRangeLineIsMissing() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("range"));
        Files.writeString(ws.resolve("Foo.java"), "line1\nline2\nline3\n");
        when(index.search(any(), anyString(), anyInt())).thenReturn(List.of());

        Map<String, Object> out = new CitationVerifier(index)
                .summary(new AgentSession("s_c3", ws, "local-stub"), "入口在 Foo.java:99");

        assertEquals(List.of("Foo.java:99"), missing(out));
    }

    @Test
    void blankLineIsMissing() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("blank"));
        Files.writeString(ws.resolve("Foo.java"), "line1\n\nline3\n");
        when(index.search(any(), anyString(), anyInt())).thenReturn(List.of());

        Map<String, Object> out = new CitationVerifier(index)
                .summary(new AgentSession("s_c4", ws, "local-stub"), "入口在 Foo.java:2");

        assertEquals(List.of("Foo.java:2"), missing(out), "空行当不了证据锚点");
    }

    @Test
    void lineMustBeCompatibleWithContextCodeWords() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("kw"));
        Files.writeString(ws.resolve("Foo.java"), "public void handleRequest() {}\n");
        when(index.search(any(), anyString(), anyInt())).thenReturn(List.of());
        CitationVerifier v = new CitationVerifier(index);

        Map<String, Object> ok = v.summary(new AgentSession("s_c5", ws, "local-stub"),
                "handleRequest 在 Foo.java:1");
        assertEquals(1, ok.get("verified"));

        Map<String, Object> bad = v.summary(new AgentSession("s_c6", ws, "local-stub"),
                "handleMissing 在 Foo.java:1");
        assertEquals(List.of("Foo.java:1"), missing(bad), "该行与引用上下文代码词不相容");
    }
}