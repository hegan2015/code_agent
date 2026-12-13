package com.codeagent.index;

import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 检索文件级多样性：单文件垄断场景下 topK 仍含多个文件，且每文件不超过上限。 */
class VectorIndexSearchDiversityTest {

    @TempDir
    Path temp;

    private VectorIndex index(Path home) {
        AppProps props = new AppProps();
        props.setHome(home.toString());
        return new VectorIndex(props, new SettingsStore(props), new SymbolIndex());
    }

    @Test
    void monopolyFileCappedAndOtherFilesSurface() throws Exception {
        Path ws = temp.resolve("ws");
        Path big = ws.resolve("src/demo/Big.java");
        Files.createDirectories(big.getParent());
        StringBuilder java = new StringBuilder("class Big {\n");
        for (int i = 1; i <= 6; i++) {
            java.append("    String m").append(i).append("() { return \"zebraMarker case").append(i).append("\"; }\n");
        }
        java.append("}\n");
        Files.writeString(big, java.toString());
        Path small = ws.resolve("src/demo/Small.java");
        Files.writeString(small, "class Small {\n    String s1() { return \"zebraMarker\"; }\n}\n");

        VectorIndex index = index(temp.resolve("home"));
        index.refresh(ws);
        List<VectorIndex.Hit> hits = index.search(ws, "zebraMarker", 6);
        assertTrue(hits.size() >= 2, "应有命中：" + hits.size());
        Map<String, Long> perFile = hits.stream().collect(Collectors.groupingBy(VectorIndex.Hit::path, Collectors.counting()));
        assertTrue(perFile.keySet().size() >= 2, "单文件垄断时结果应含 ≥2 个文件：" + perFile);
        assertTrue(perFile.values().stream().allMatch(n -> n <= 3), "每文件不超过 3 条：" + perFile);
    }

    @Test
    void hitCarriesChunkLineRange() throws Exception {
        Path ws = temp.resolve("ws");
        Path f = ws.resolve("src/demo/Range.java");
        Files.createDirectories(f.getParent());
        Files.writeString(f, """
                class Range {
                    String locate() {
                        String step1 = "rangeMarker";
                        return step1;
                    }
                }
                """);
        VectorIndex index = index(temp.resolve("home"));
        index.refresh(ws);
        List<VectorIndex.Hit> hits = index.search(ws, "rangeMarker", 5);
        assertTrue(hits.stream().anyMatch(h -> h.line() == 2 && h.endLine() == 5),
                "Hit 应携带 chunk 行区间：" + hits);
    }
}