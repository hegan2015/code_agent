package com.codeagent.index;

import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VectorIndexTest {

    @TempDir
    Path temp;

    private VectorIndex index(Path home) {
        AppProps props = new AppProps();
        props.setHome(home.toString());
        return new VectorIndex(props, new SettingsStore(props), new SymbolIndex());
    }

    @Test
    void chunksCarrySymbolHeaderAndFormatVersion() throws Exception {
        Path home = temp.resolve("home");
        Path ws = temp.resolve("ws");
        Path file = ws.resolve("src/demo/ModelRouter.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                class ModelRouter {
                    Decision routeStrong(AgentSession s) {
                        return decide(s);
                    }

                    Decision decide(AgentSession s) {
                        return null;
                    }
                }
                """);
        VectorIndex index = index(home);
        VectorIndex.Status st = index.refresh(ws);
        assertTrue(st.enabled());
        assertEquals(1, st.files());
        assertTrue(st.chunks() > 0);

        List<VectorIndex.Hit> hits = index.search(ws, "ModelRouter routeStrong decide", 5);
        assertFalse(hits.isEmpty());
        assertTrue(hits.stream().anyMatch(h -> h.snippet().startsWith("[sym] ")));

        String meta = Files.readString(home.resolve("index").resolve(VectorIndex.wsHash(ws)).resolve("meta.json"));
        assertTrue(meta.contains("\"format\":\"v3\""));
        assertTrue(meta.contains("\"embedder\""));
    }

    @Test
    void structuralChunksFollowMethodBodies() throws Exception {
        Path home = temp.resolve("home");
        Path ws = temp.resolve("ws");
        Path file = ws.resolve("src/demo/Demo.java");
        Files.createDirectories(file.getParent());
        StringBuilder java = new StringBuilder("class Demo {\n");
        java.append("    String first() {\n        return \"alphaMarker\";\n    }\n\n");
        java.append("    String second() {\n");
        for (int i = 0; i < 50; i++) {
            java.append("        System.out.println(\"").append(i).append("\");\n");
        }
        java.append("        return \"secondMarker\";\n    }\n}\n");
        Files.writeString(file, java.toString());

        VectorIndex index = index(home);
        index.refresh(ws);
        List<VectorIndex.Hit> hits = index.search(ws, "second second", 5);
        assertFalse(hits.isEmpty());
        assertTrue(hits.stream().anyMatch(h -> h.line() == 6 && h.snippet().startsWith("[sym] Demo.second")),
                "方法体应单独成块并落在声明行，而不是混进类级滑窗：" + hits);
        assertTrue(hits.stream().noneMatch(h -> h.snippet().contains("String first()")
                        && h.snippet().contains("String second()")),
                "两个方法不应被同一滑窗合并：" + hits);
    }

    @Test
    void capDoesNotSplitSurrogatePairs() throws Exception {
        java.lang.reflect.Method m = VectorIndex.class.getDeclaredMethod("cap", String.class, int.class);
        m.setAccessible(true);
        String s = "a".repeat(9) + "\uD83D\uDE00" + "b".repeat(5);
        String out = (String) m.invoke(null, s, 10);
        assertEquals(9, out.length(), "截断点落在代理对中间时应回退一位");
        assertFalse(Character.isHighSurrogate(out.charAt(out.length() - 1)));
    }

    @Test
    void chunksChangeWhenOnlyFormatMismatchOnDisk() throws Exception {
        Path home = temp.resolve("home");
        Path ws = temp.resolve("ws");
        Path file = ws.resolve("app.py");
        Files.createDirectories(ws);
        Files.writeString(file, "def run():\n    return 1\n");

        VectorIndex first = index(home);
        VectorIndex.Status st1 = first.refresh(ws);
        assertTrue(st1.chunks() > 0);

        Path dir = home.resolve("index").resolve(VectorIndex.wsHash(ws));
        String meta = Files.readString(dir.resolve("meta.json"));
        Files.writeString(dir.resolve("meta.json"), meta.replace("\"format\":\"v3\"", "\"format\":\"v1\""));

        VectorIndex second = index(home);
        VectorIndex.Status loaded = second.status(ws);
        assertEquals(0, loaded.files(), "格式版本不符按空索引处理，刷新时整体重建");
        VectorIndex.Status rebuilt = second.refresh(ws);
        assertEquals(1, rebuilt.files());
        assertTrue(rebuilt.chunks() > 0);
    }

    @Test
    void statusDoesNotBlockWhileRefreshHoldsLock() throws Exception {
        Path home = temp.resolve("home");
        Path ws = temp.resolve("ws");
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("app.py"), "def run():\n    return 1\n");
        VectorIndex index = index(home);
        VectorIndex.Status built = index.refresh(ws);

        // 模拟重建持锁（远端 embedding 重建全程 synchronized(ws.lock)）
        java.lang.reflect.Field byHashField = VectorIndex.class.getDeclaredField("byHash");
        byHashField.setAccessible(true);
        java.util.Map<String, Object> byHash = castMap(byHashField.get(index));
        Object wsState = byHash.get(VectorIndex.wsHash(ws));
        java.lang.reflect.Field lockField = wsState.getClass().getDeclaredField("lock");
        lockField.setAccessible(true);
        Object lock = lockField.get(wsState);

        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (lock) {
                held.countDown();
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        holder.start();
        try {
            assertTrue(held.await(2, java.util.concurrent.TimeUnit.SECONDS), "辅助线程应已持锁");
            long t0 = System.nanoTime();
            VectorIndex.Status during = index.status(ws);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(ms < 500, "重建持锁期间 status 不应等锁，实际耗时 " + ms + "ms");
            assertEquals(built.files(), during.files());
            assertEquals(built.chunks(), during.chunks());
        } finally {
            release.countDown();
            holder.join(2000);
        }
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, Object> castMap(Object o) {
        return (java.util.Map<String, Object>) o;
    }
}
