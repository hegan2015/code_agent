package com.codeagent.index;

import com.codeagent.config.SettingsStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 回退→恢复路径：remote 临时失败降级 local 期间保留旧 remote 快照，恢复后配置未变则增量复用，不整库付费重嵌。 */
class VectorIndexFallbackRecoveryTest {

    @TempDir
    Path temp;

    @Test
    void recoveryReusesRemoteVectorsWhenConfigUnchanged() throws Exception {
        Path ws = temp.resolve("ws");
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("a.txt"), "alpha one\nalpha two\n");
        Files.writeString(ws.resolve("b.txt"), "beta one\nbeta two\n");

        AtomicBoolean remoteUp = new AtomicBoolean(true);
        VectorIndexTestSupport.CountingEmbedder remote =
                new VectorIndexTestSupport.CountingEmbedder("remote:stub-model");
        AtomicReference<Embedder> currentRemote = new AtomicReference<>(remote);
        var props = VectorIndexTestSupport.props(temp.resolve("home"));
        VectorIndex index = new VectorIndex(props, new SettingsStore(props), new SymbolIndex()) {
            @Override
            Resolved resolveEmbedder(Path workspace) {
                return remoteUp.get()
                        ? new Resolved(currentRemote.get(), "")
                        : new Resolved(new LocalTfidfEmbedder(), "remote 不可用，已回退 local");
            }
        };

        // 1) 正常 remote 建索引
        VectorIndex.Status st1 = index.refresh(ws);
        assertEquals("remote:stub-model", st1.embedder());
        int remoteEmbeds = remote.embeds.get();
        assertEquals(2, remoteEmbeds);

        // 2) remote 临时不可用 → 回退 local
        remoteUp.set(false);
        VectorIndexTestSupport.resetThrottle(index, ws);
        VectorIndex.Status st2 = index.refresh(ws);
        assertEquals("local-tfidf-256", st2.embedder());

        // 3) 恢复且配置指纹未变 → 复用旧 remote 向量，零重嵌
        remoteUp.set(true);
        VectorIndexTestSupport.resetThrottle(index, ws);
        VectorIndex.Status st3 = index.refresh(ws);
        assertEquals("remote:stub-model", st3.embedder());
        assertEquals(remoteEmbeds, remote.embeds.get(), "恢复后不应整库重嵌");
        assertEquals(st1.chunks(), st3.chunks());

        // 4) 恢复后仅变更文件增量补嵌
        Files.writeString(ws.resolve("a.txt"), "alpha one\nalpha two\nalpha three\n");
        VectorIndexTestSupport.resetThrottle(index, ws);
        index.refresh(ws);
        assertEquals(remoteEmbeds + 1, remote.embeds.get(), "只应补嵌变更文件的 chunk");

        // 5) 配置指纹变化（换模型）→ 仍应整体重建，不能误复用
        VectorIndexTestSupport.CountingEmbedder other =
                new VectorIndexTestSupport.CountingEmbedder("remote:other-model");
        currentRemote.set(other);
        VectorIndexTestSupport.resetThrottle(index, ws);
        VectorIndex.Status st5 = index.refresh(ws);
        assertEquals("remote:other-model", st5.embedder());
        assertTrue(other.embeds.get() >= 2, "配置变化应整体重建");
    }
}