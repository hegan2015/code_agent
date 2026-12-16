package com.codeagent.agent;

import com.codeagent.index.FileIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    // ==================== P2-7 证据锚点复用 ====================

    @SuppressWarnings("unchecked")
    private static List<String> stale(Map<String, Object> out) {
        return (List<String>) out.get("stale");
    }

    /** 与 ContextManager.shortHash / CitationVerifier.shortHash 同算法：前 64KB SHA-256 前 4 字节。 */
    private static String hash(Path file) throws Exception {
        byte[] head;
        try (var in = Files.newInputStream(file)) {
            head = in.readNBytes(64 * 1024);
        }
        byte[] d = MessageDigest.getInstance("SHA-256").digest(head);
        StringBuilder sb = new StringBuilder("#");
        for (int i = 0; i < 4; i++) {
            sb.append(String.format("%02x", d[i]));
        }
        return sb.toString();
    }

    @Test
    void anchorHashMatchesCurrentFileIsVerified() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("anch_ok"));
        Path f = ws.resolve("Foo.java");
        Files.writeString(f, "class Foo { int x = 1; }\n");
        AgentSession s = new AgentSession("s_a1", ws, "local-stub");
        s.extra.put("evidence_anchors", List.of("Foo.java:1 " + hash(f)));

        Map<String, Object> out = new CitationVerifier(index).summary(s, "入口在 Foo.java:1");

        assertEquals(1, out.get("verified"));
        assertTrue(missing(out).isEmpty());
        assertTrue(stale(out).isEmpty(), "哈希一致时不进 stale");
    }

    @Test
    void anchorHashMismatchAfterFileChangedIsStaleNotMissingOrVerified() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("anch_stale"));
        Path f = ws.resolve("Foo.java");
        Files.writeString(f, "class Foo {}\n");
        String oldHash = hash(f);
        // 证据采集后文件被改动
        Files.writeString(f, "class Foo {}\n// edited\n");
        AgentSession s = new AgentSession("s_a2", ws, "local-stub");
        s.extra.put("evidence_anchors", List.of("Foo.java:1 " + oldHash));

        Map<String, Object> out = new CitationVerifier(index).summary(s, "入口在 Foo.java:1");

        assertEquals(0, out.get("verified"), "已失效引用不计 verified");
        assertTrue(missing(out).isEmpty(), "已失效引用不进 missing（不触发 citationFixNudge）");
        List<String> st = stale(out);
        assertEquals(1, st.size());
        assertTrue(st.get(0).contains("Foo.java:1"), "stale 元素须包含原始 key：" + st.get(0));
        assertTrue(st.get(0).contains("已变更"), "stale 元素须带简短说明：" + st.get(0));
    }

    @Test
    void anchoredFileDeletedStillCountsAsMissing() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("anch_gone"));
        when(index.search(any(), anyString(), anyInt())).thenReturn(List.of());
        AgentSession s = new AgentSession("s_a3", ws, "local-stub");
        s.extra.put("evidence_anchors", List.of("Gone.java:1 #deadbeef"));

        Map<String, Object> out = new CitationVerifier(index).summary(s, "入口在 Gone.java:1");

        assertEquals(List.of("Gone.java:1"), missing(out), "文件已不存在仍按 missing 处理");
        assertTrue(stale(out).isEmpty());
        assertEquals(0, out.get("verified"));
    }

    @Test
    void questionMarkAnchorIsIgnoredFallsBackToNormalCheck() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("anch_q"));
        Files.writeString(ws.resolve("Foo.java"), "class Foo {}\n");
        AgentSession s = new AgentSession("s_a4", ws, "local-stub");
        s.extra.put("evidence_anchors", List.of("Foo.java:1 #?"));

        Map<String, Object> out = new CitationVerifier(index).summary(s, "入口在 Foo.java:1");

        assertEquals(1, out.get("verified"), "#? 无法比对，退回原有校验");
        assertTrue(stale(out).isEmpty());
        assertTrue(missing(out).isEmpty());
    }

    @Test
    void firstValidAnchorForPathWinsOverQuestionMark() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("anch_first"));
        Path f = ws.resolve("Foo.java");
        Files.writeString(f, "class Foo {}\n");
        String oldHash = hash(f);
        Files.writeString(f, "class Foo {}\n// edited\n");
        AgentSession s = new AgentSession("s_a5", ws, "local-stub");
        // 同 path 的 #? 锚点被忽略，取后一条有效锚点（采集时点哈希）
        s.extra.put("evidence_anchors", List.of("Foo.java:1 #?", "Foo.java:1 " + oldHash));

        Map<String, Object> out = new CitationVerifier(index).summary(s, "入口在 Foo.java:1");

        assertEquals(1, stale(out).size());
        assertTrue(missing(out).isEmpty());
        assertEquals(0, out.get("verified"));
    }

    @Test
    void noAnchorsKeepsLegacyBehaviorAndEmptyStaleList() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("anch_none"));
        Files.writeString(ws.resolve("Foo.java"), "line1\nline2\n");
        when(index.search(any(), anyString(), anyInt())).thenReturn(List.of());
        AgentSession s = new AgentSession("s_a6", ws, "local-stub");

        Map<String, Object> out = new CitationVerifier(index).summary(s, "入口在 Foo.java:2，另一处 Foo.java:9");

        assertEquals(2, out.get("total"));
        assertEquals(1, out.get("verified"));
        assertEquals(List.of("Foo.java:9"), missing(out));
        assertTrue(out.containsKey("stale"), "无锚点时也返回 stale 空列表");
        assertFalse(((List<?>) out.get("stale")).iterator().hasNext());
    }
}