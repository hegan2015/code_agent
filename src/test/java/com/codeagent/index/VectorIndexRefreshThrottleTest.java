package com.codeagent.index;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** refresh 节流/零变更跳过/内容 hash 复用：重复刷新与 touch 不再触发 embedder，也不再重写 vectors.jsonl。 */
class VectorIndexRefreshThrottleTest {

    @TempDir
    Path temp;

    private Path ws;
    private VectorIndexTestSupport.CountingEmbedder stub;
    private VectorIndex index;

    private void setup() throws Exception {
        ws = temp.resolve("ws");
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("a.txt"), "alpha one\nalpha two\n");
        Files.writeString(ws.resolve("b.txt"), "beta one\nbeta two\n");
        stub = new VectorIndexTestSupport.CountingEmbedder("counting-stub");
        index = VectorIndexTestSupport.stubIndex(temp.resolve("home"), stub);
    }

    @Test
    void secondRefreshWithinTtlDoesNotCallEmbedder() throws Exception {
        setup();
        index.refresh(ws);
        int afterFirst = stub.embeds.get();
        assertTrue(afterFirst > 0);
        index.refresh(ws);
        assertEquals(afterFirst, stub.embeds.get(), "TTL 内第二次 refresh 不应触发 embedder");
    }

    @Test
    void zeroChangeRefreshSkipsEmbedAndPersist() throws Exception {
        setup();
        VectorIndex.Status first = index.refresh(ws);
        int afterFirst = stub.embeds.get();
        Path vectors = index.dir(ws).resolve("vectors.jsonl");
        FileTime before = Files.getLastModifiedTime(vectors);

        VectorIndexTestSupport.resetThrottle(index, ws);
        VectorIndex.Status second = index.refresh(ws);
        assertEquals(afterFirst, stub.embeds.get(), "零变更不应重嵌");
        assertEquals(first.builtAt(), second.builtAt(), "零变更应直接返回旧快照");
        assertEquals(before, Files.getLastModifiedTime(vectors), "零变更不应重写 vectors.jsonl");
    }

    @Test
    void touchWithoutContentChangeDoesNotReembed() throws Exception {
        setup();
        VectorIndex.Status first = index.refresh(ws);
        int afterFirst = stub.embeds.get();

        // touch：mtime 变、内容不变 → 内容 hash 相同应复用旧向量
        Files.setLastModifiedTime(ws.resolve("a.txt"), FileTime.from(Instant.now().plusSeconds(5)));
        VectorIndexTestSupport.resetThrottle(index, ws);
        VectorIndex.Status second = index.refresh(ws);
        assertEquals(afterFirst, stub.embeds.get(), "touch 不改内容不应重嵌");
        assertEquals(first.chunks(), second.chunks());
        assertEquals(first.files(), second.files());
    }

    @Test
    void contentChangeReembedsOnlyChangedFile() throws Exception {
        setup();
        index.refresh(ws);
        int afterFirst = stub.embeds.get();
        assertEquals(2, afterFirst, "两个单块文件首次应各嵌一次");

        Files.writeString(ws.resolve("b.txt"), "beta one\nbeta two\nbeta three\n");
        VectorIndexTestSupport.resetThrottle(index, ws);
        index.refresh(ws);
        int delta = stub.embeds.get() - afterFirst;
        assertTrue(delta > 0 && delta < afterFirst, "只应重嵌变更文件的 chunk，实际增量 " + delta);
    }
}