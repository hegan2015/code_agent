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
}
