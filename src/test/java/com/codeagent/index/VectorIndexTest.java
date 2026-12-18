package com.codeagent.index;

import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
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
        assertTrue(meta.contains("\"format\":\"v6\""));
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
        assertTrue(hits.stream().anyMatch(h -> h.snippet().startsWith("[sym] Demo.second")),
                "方法体应单独成块并带符号头，而不是混进类级滑窗：" + hits);
        assertTrue(hits.stream().noneMatch(h -> h.snippet().contains("String first()")
                        && h.snippet().contains("String second()")),
                "两个方法不应被同一滑窗合并：" + hits);

        // 超长方法按字符预算切段：首段仍落在声明行，中段行号覆盖不丢（旧实现 cap 500 会整段丢行）
        assertTrue(index.search(ws, "String second", 5).stream()
                        .anyMatch(h -> h.line() == 6 && h.snippet().contains("String second()")),
                "首段必须从方法声明行起：" + index.search(ws, "String second", 5));
        assertTrue(index.search(ws, "println 25", 5).stream()
                        .anyMatch(h -> h.line() <= 32 && h.endLine() >= 32 && h.snippet().contains("println(\"25\")")),
                "方法中段的行必须被某个 chunk 覆盖：" + index.search(ws, "println 25", 5));
    }

    @Test
    void structuralChunksCoverPythonGoRustAndKotlin() throws Exception {
        Path home = temp.resolve("home");
        Path ws = temp.resolve("ws");
        Path src = ws.resolve("src");
        Files.createDirectories(src);
        Files.writeString(src.resolve("app.py"), """
                def alpha():
                    print("alphaPyMarker")
                    return 1


                def beta():
                    print("betaPyMarker")
                    return 2
                """);
        Files.writeString(src.resolve("main.go"), """
                package main

                func Alpha() string {
                	return "alphaGoMarker"
                }

                func Beta() string {
                	return "betaGoMarker"
                }
                """);
        Files.writeString(src.resolve("lib.rs"), """
                pub fn alpha() -> String {
                    String::from("alphaRsMarker")
                }

                pub fn beta() -> String {
                    String::from("betaRsMarker")
                }
                """);
        Files.writeString(src.resolve("Main.kt"), """
                fun alpha(): String {
                    return "alphaKtMarker"
                }

                fun beta(): String {
                    return "betaKtMarker"
                }
                """);
        VectorIndex index = index(home);
        VectorIndex.Status st = index.refresh(ws);
        assertEquals(4, st.files());
        assertTrue(st.chunks() > 0);

        assertSymChunk(index, ws, "alphaPyMarker", "[sym] alpha");
        assertSymChunk(index, ws, "betaPyMarker", "[sym] beta");
        assertSymChunk(index, ws, "alphaGoMarker", "[sym] Alpha");
        assertSymChunk(index, ws, "betaGoMarker", "[sym] Beta");
        assertSymChunk(index, ws, "alphaRsMarker", "[sym] alpha");
        assertSymChunk(index, ws, "betaRsMarker", "[sym] beta");
        assertSymChunk(index, ws, "alphaKtMarker", "[sym] alpha");
        assertSymChunk(index, ws, "betaKtMarker", "[sym] beta");

        String meta = Files.readString(home.resolve("index").resolve(VectorIndex.wsHash(ws)).resolve("meta.json"));
        assertTrue(meta.contains("\"format\":\"v6\""));
    }

    @Test
    void structuralChunksCoverCFunctionsAndMethods() throws Exception {
        Path home = temp.resolve("home");
        Path ws = temp.resolve("ws");
        Path src = ws.resolve("native");
        Files.createDirectories(src);
        Files.writeString(src.resolve("alpha.c"), """
                int alpha_fn(int x) {
                    int y = x + 1;
                    return y;
                }

                int beta_fn(int x) {
                    return x * 2;
                }
                """);
        Files.writeString(src.resolve("router.cpp"), """
                int Router::gamma(int x) const {
                    return x + 3;
                }

                void Router::delta() {
                    int unused = 4;
                }
                """);
        VectorIndex index = index(home);
        VectorIndex.Status st = index.refresh(ws);
        assertEquals(2, st.files());
        assertSymChunk(index, ws, "alpha_fn", "[sym] alpha_fn");
        assertSymChunk(index, ws, "beta_fn", "[sym] beta_fn");
        assertSymChunk(index, ws, "Router::gamma", "[sym] Router.gamma");
        assertSymChunk(index, ws, "Router::delta", "[sym] Router.delta");
    }

    @Test
    void fileChangeBypassesRefreshTtl() throws Exception {
        Path home = temp.resolve("home");
        Path ws = temp.resolve("ws");
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("a.txt"), "alpha original\n");
        VectorIndex index = index(home);
        index.refresh(ws);
        Files.writeString(ws.resolve("b.txt"), "betaFreshMarker document\n");
        AtomicReference<List<VectorIndex.Hit>> hits =
                new AtomicReference<>(List.of());
        Awaitility.await().atMost(Duration.ofSeconds(8))
                .pollInterval(Duration.ofMillis(100))
                .until(() -> {
                    index.refresh(ws);
                    hits.set(index.search(ws, "betaFreshMarker", 5));
                    return hits.get().stream().anyMatch(h -> h.path().equals("b.txt"));
                });
        assertTrue(hits.get().stream().anyMatch(h -> h.path().equals("b.txt")),
                "工作区新增文件后应绕过 TTL 立即刷新：" + hits.get());
    }

    private static void assertSymChunk(VectorIndex index, Path ws, String marker, String header) {
        List<VectorIndex.Hit> hits = index.search(ws, marker, 10);
        assertTrue(hits.stream().anyMatch(h -> h.snippet().startsWith(header) && h.snippet().contains(marker)),
                "应命中带结构符号头的独立方法 chunk：" + marker + " -> " + hits);
    }

    @Test
    void capDoesNotSplitSurrogatePairs() throws Exception {
        Method m = VectorIndex.class.getDeclaredMethod("cap", String.class, int.class);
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
        Files.writeString(dir.resolve("meta.json"), meta.replace("\"format\":\"v6\"", "\"format\":\"v1\""));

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
        Field byHashField = VectorIndex.class.getDeclaredField("byHash");
        byHashField.setAccessible(true);
        Map<String, Object> byHash = castMap(byHashField.get(index));
        Object wsState = byHash.get(VectorIndex.wsHash(ws));
        Field lockField = wsState.getClass().getDeclaredField("lock");
        lockField.setAccessible(true);
        Object lock = lockField.get(wsState);

        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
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
            assertTrue(held.await(2, TimeUnit.SECONDS), "辅助线程应已持锁");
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
    private static Map<String, Object> castMap(Object o) {
        return (Map<String, Object>) o;
    }
}
