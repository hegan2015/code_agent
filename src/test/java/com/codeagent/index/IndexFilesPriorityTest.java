package com.codeagent.index;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 文件上限修复：先按价值排序再截断，超限时保留 src/main 实现而不是遍历序碰运气。 */
class IndexFilesPriorityTest {

    @TempDir
    Path temp;

    private void write(String rel, String content) throws Exception {
        Path f = temp.resolve(rel);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    private void seed() throws Exception {
        write("docs/guide.md", "# guide\n");
        write("README.md", "# readme\n");
        write("src/test/java/demo/UtilTest.java", "package demo;\nclass UtilTest {}\n");
        write("lib/util.py", "def util():\n    return 1\n");
        write("misc/extra.js", "export const extra = 1;\n");
        write("src/main/java/demo/Core.java", "package demo;\nclass Core {}\n");
    }

    @Test
    void maxFilesRaisedTo8000() {
        assertEquals(8000, IndexFiles.MAX_FILES);
    }

    @Test
    void truncationKeepsHighPriorityFiles() throws Exception {
        seed();
        List<Path> kept = IndexFiles.collect(temp, 3);
        assertEquals(3, kept.size());
        assertTrue(kept.contains(temp.resolve("src/main/java/demo/Core.java")), "src/main 实现必须保留");
        assertTrue(kept.contains(temp.resolve("lib/util.py")), "其他源码优先于测试/文档");
        assertTrue(kept.contains(temp.resolve("misc/extra.js")));
        assertFalse(kept.contains(temp.resolve("src/test/java/demo/UtilTest.java")), "测试应让位");
        assertFalse(kept.contains(temp.resolve("docs/guide.md")), "文档应让位");
        assertFalse(kept.contains(temp.resolve("README.md")));
    }

    @Test
    void fullCollectIsTierOrderedAndDeterministic() throws Exception {
        seed();
        List<Path> all = IndexFiles.collect(temp);
        assertEquals(6, all.size());
        assertEquals(temp.resolve("src/main/java/demo/Core.java"), all.get(0));
        assertEquals(temp.resolve("lib/util.py"), all.get(1));
        assertEquals(temp.resolve("misc/extra.js"), all.get(2));
        assertEquals(temp.resolve("src/test/java/demo/UtilTest.java"), all.get(3));
        // 文档层内按路径排序保证确定性
        assertEquals(temp.resolve("README.md"), all.get(4));
        assertEquals(temp.resolve("docs/guide.md"), all.get(5));
    }
}