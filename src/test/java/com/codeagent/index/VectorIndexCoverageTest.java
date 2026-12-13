package com.codeagent.index;

import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 索引盲区修复：字符预算连续切块后，任意行至少落入一个 chunk 的 [line,endLine] 区间。 */
class VectorIndexCoverageTest {

    @TempDir
    Path temp;

    private VectorIndex index(Path home) {
        AppProps props = new AppProps();
        props.setHome(home.toString());
        return new VectorIndex(props, new SettingsStore(props), new SymbolIndex());
    }

    @Test
    void everyLineOf60LineFileCoveredBySomeChunk() throws Exception {
        Path ws = temp.resolve("ws");
        Files.createDirectories(ws);
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 60; i++) {
            sb.append("line ").append(i).append(" payload marker value\n");
        }
        Files.writeString(ws.resolve("notes.txt"), sb.toString());

        VectorIndex index = index(temp.resolve("home"));
        index.refresh(ws);
        List<VectorIndex.Chunk> chunks = index.chunks(ws);
        assertFalse(chunks.isEmpty());
        assertTrue(chunks.size() >= 3, "60 行按 500 字符预算应切出多块，而不是两个被截断的滑窗：" + chunks.size());
        for (int line = 1; line <= 60; line++) {
            int l = line;
            assertTrue(chunks.stream().anyMatch(c -> c.line() <= l && l <= c.endLine()),
                    "第 " + line + " 行未被任何 chunk 覆盖：" + chunks.stream()
                            .map(c -> c.line() + "-" + c.endLine()).toList());
        }
        for (VectorIndex.Chunk c : chunks) {
            assertTrue(c.text().length() <= 500, "chunk 文本不应超出字符预算：" + c.text().length());
            assertTrue(c.endLine() >= c.line());
        }
    }

    @Test
    void longMethodBodySplitByCharBudgetWithoutLosingLines() throws Exception {
        Path ws = temp.resolve("ws");
        Path file = ws.resolve("src/demo/Cov.java");
        Files.createDirectories(file.getParent());
        StringBuilder java = new StringBuilder("class Cov {\n");
        java.append("    String big() {\n");
        for (int i = 0; i < 80; i++) {
            java.append("        System.out.println(\"row ").append(i).append("\");\n");
        }
        java.append("        return \"done\";\n    }\n}\n");
        Files.writeString(file, java.toString());

        VectorIndex index = index(temp.resolve("home"));
        index.refresh(ws);
        List<VectorIndex.Chunk> chunks = index.chunks(ws);
        // 方法体（第 2-84 行）超 STRUCT_TEXT_CAP，应按预算切段且行覆盖无缝隙
        long methodChunks = chunks.stream().filter(c -> c.text().startsWith("[sym] Cov.big")).count();
        assertTrue(methodChunks >= 2, "超长方法体应切多段而不是截断：" + methodChunks);
        for (int line = 2; line <= 84; line++) {
            int l = line;
            assertTrue(chunks.stream().anyMatch(c -> c.line() <= l && l <= c.endLine()),
                    "方法体第 " + line + " 行未被覆盖");
        }
        for (VectorIndex.Chunk c : chunks) {
            assertTrue(c.text().length() <= 1400 + 64, "结构块文本不应大幅超出预算：" + c.text().length());
        }
    }
}