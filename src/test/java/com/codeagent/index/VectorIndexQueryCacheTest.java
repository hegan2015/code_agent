package com.codeagent.index;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** query→vector LRU 缓存：同 query 二次检索不再调用 embedder（预取/查询改写双发同样受益）。 */
class VectorIndexQueryCacheTest {

    @TempDir
    Path temp;

    @Test
    void sameQuerySecondSearchDoesNotEmbedAgain() throws Exception {
        Path ws = temp.resolve("ws");
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("a.txt"), "alpha marker one\nalpha marker two\n");
        VectorIndexTestSupport.CountingEmbedder stub =
                new VectorIndexTestSupport.CountingEmbedder("counting-stub");
        VectorIndex index = VectorIndexTestSupport.stubIndex(temp.resolve("home"), stub);
        index.refresh(ws);
        stub.embeds.set(0);

        index.search(ws, "alpha marker", 5);
        assertEquals(1, stub.embeds.get(), "首次检索应 embed 一次");
        index.search(ws, "alpha marker", 5);
        assertEquals(1, stub.embeds.get(), "同 query 二次检索不应再 embed");
        index.search(ws, "alpha marker", 8);
        assertEquals(1, stub.embeds.get(), "不同 k 同 query 仍命中缓存");
        index.search(ws, "beta other", 5);
        assertEquals(2, stub.embeds.get(), "不同 query 应各 embed 一次");
    }

    @Test
    void cacheInvalidatedAfterCorpusRebuild() throws Exception {
        Path ws = temp.resolve("ws");
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("a.txt"), "alpha marker one\n");
        VectorIndexTestSupport.CountingEmbedder stub =
                new VectorIndexTestSupport.CountingEmbedder("counting-stub");
        VectorIndex index = VectorIndexTestSupport.stubIndex(temp.resolve("home"), stub);
        index.refresh(ws);
        index.search(ws, "alpha marker", 5);
        stub.embeds.set(0);

        // 语料重建（builtAt 变化）后缓存失效：本地 tfidf 词表随语料变化，旧 query 向量不可信
        Files.writeString(ws.resolve("a.txt"), "alpha marker one\nalpha marker two\n");
        VectorIndexTestSupport.resetThrottle(index, ws);
        index.refresh(ws);
        stub.embeds.set(0);
        index.search(ws, "alpha marker", 5);
        assertTrue(stub.embeds.get() >= 1, "重建后同 query 应重新 embed");
    }
}