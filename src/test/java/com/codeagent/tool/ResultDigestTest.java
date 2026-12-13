package com.codeagent.tool;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResultDigestTest {

    @Test
    void shortOutputUntouched() {
        String text = "line-1\nline-2\n";
        assertEquals(text, ResultDigest.bash(text));
        assertEquals(null, ResultDigest.bash(null));
    }

    @Test
    void longOutputKeepsHeadTailAndKeyLines() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 500; i++) {
            if (i == 200) {
                sb.append("ERROR: something broke\n");
            } else if (i == 300) {
                sb.append("Exception in thread main\n");
            } else {
                sb.append("noise line ").append(i).append('\n');
            }
        }
        String out = ResultDigest.bash(sb.toString());
        assertTrue(out.startsWith("noise line 1\n"), "必须保留首部");
        assertTrue(out.contains("noise line 30"), "首 30 行保留");
        assertTrue(out.contains("ERROR: something broke"), "关键错误行必须保留");
        assertTrue(out.contains("Exception in thread main"), "异常行必须保留");
        assertTrue(out.contains("noise line 500"), "尾部必须保留");
        assertTrue(out.contains("输出摘要：原 500 行"), out);
        assertTrue(out.length() < sb.length(), "摘要必须显著变短");
    }

    @Test
    void omittedMarkersAccountForAllLines() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 200; i++) {
            sb.append("l").append(i).append('-').append("x".repeat(40)).append('\n');
        }
        String out = ResultDigest.bash(sb.toString());
        assertTrue(out.contains("省略 155 行"), "200-30-15=155 行省略：" + out);
        assertFalse(out.contains("l100-"), "中段普通行应被省略");
    }

    @Test
    void searchDigestKeepsHeadTailHitsAndLineNumbers() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 300; i++) {
            sb.append("src/F").append(i).append(".java:").append(i).append(":命中行 ").append("x".repeat(40)).append('\n');
        }
        String out = ResultDigest.search(sb.toString());
        assertTrue(out.contains("src/F1.java:1:"), "首部命中必须保留");
        assertTrue(out.contains("src/F300.java:300:"), "尾部命中必须保留，否则模型不知道还有哪些文件");
        assertTrue(out.contains("省略 220 行命中"), "300-60-20=220：" + out.substring(out.length() - 200));
        assertTrue(out.contains("收窄 pattern"), "必须给出取余量的办法");
        assertTrue(out.length() < sb.length() / 2);
    }

    @Test
    void smallSearchOutputIsUntouched() {
        String small = "src/A.java:1:foo\nsrc/B.java:2:bar\n";
        assertEquals(small, ResultDigest.search(small));
    }
}
