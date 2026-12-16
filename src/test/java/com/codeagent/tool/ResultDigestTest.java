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

    @Test
    void ansiEscapesCarriageOverwritesAndProgressLinesAreCleaned() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 200; i++) {
            sb.append("\u001B[31mnoise line ").append(i).append(' ').append("x".repeat(30))
                    .append("\u001B[0m\n");
        }
        sb.append("download 10%\rdownload 60%\rdownload 100% done\n");
        sb.append(" 42%\n");
        sb.append("====================\n");
        sb.append("[##########]\n");
        sb.append("final error line\n");
        String out = ResultDigest.bash(sb.toString());
        assertFalse(out.contains("\u001B["), "ANSI 转义序列必须剥离");
        assertTrue(out.contains("noise line 1"), out);
        assertTrue(out.contains("download 100% done"), "含 \\r 的行只保留最后一个 \\r 之后的内容");
        assertFalse(out.contains("download 10%"), "\\r 之前被覆盖的内容应丢弃");
        assertFalse(out.contains(" 42%"), "纯百分比进度行应丢弃");
        assertFalse(out.contains("===================="), "纯进度条行应丢弃");
        assertFalse(out.contains("[##########]"), "带括号的纯进度条行应丢弃");
        assertTrue(out.contains("输出摘要：原"), out);
        assertTrue(out.contains("完整输出请重跑并重定向到文件后分段读取"), out);
        assertTrue(out.contains("可复现命令"), "摘要应给出可复现命令提示：" + out);
    }

    @Test
    void consecutiveDuplicateLinesAreFoldedButBlankLinesAreNot() {
        String blanks = "a\n\n\n\nb\n";
        assertEquals(blanks, ResultDigest.bash(blanks), "空行不折叠");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5; i++) {
            sb.append("same error line\n");
        }
        for (int i = 1; i <= 300; i++) {
            sb.append("noise ").append(i).append(' ').append("y".repeat(40)).append('\n');
        }
        String out = ResultDigest.bash(sb.toString());
        assertTrue(out.contains("same error line（重复 5 次）"), out);
        assertFalse(out.contains("same error line\nsame error line"), "连续重复行只保留一行");
        assertTrue(out.contains("输出摘要：原 305 行"), out);
        assertTrue(out.length() < sb.length());
    }

    @Test
    void shortToolOutputUntouchedAndBashFailureNeverTruncates() {
        String small = "ok：任务已更新\n";
        assertEquals(small, ResultDigest.digestToolOutput("TaskUpdate", small));
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 300; i++) {
            sb.append("error line ").append(i).append(' ').append("z".repeat(40)).append('\n');
        }
        String kept = ResultDigest.bashFailure(sb.toString());
        assertTrue(kept.contains("error line 1 "));
        assertTrue(kept.contains("error line 300 "), "失败输出只清洗不截断，完整错误集合保留");
        assertFalse(kept.contains("输出摘要"));
    }

    @Test
    void digestToolOutputCompressesTaskUpdateAndKeepsKeyLines() {
        StringBuilder sb = new StringBuilder("台账 rev=7，共 100 项：\n");
        for (int i = 1; i <= 100; i++) {
            if (i == 55) {
                sb.append("- t_0055 [pending] 未完成：迁移脚本尚未执行\n");
            } else if (i == 77) {
                sb.append("- t_0077 failed: acceptance 未通过\n");
            } else {
                sb.append("- t_").append(String.format("%04d", i)).append(" [completed] ")
                        .append("x".repeat(40)).append('\n');
            }
        }
        sb.append("尾部：下一步请先完成 t_0055\n");
        String text = sb.toString();
        String out = ResultDigest.digestToolOutput("TaskUpdate", text);
        assertTrue(out.startsWith("台账 rev=7"), out);
        assertTrue(out.contains("未完成：迁移脚本尚未执行"), "未完成关键行必须保留");
        assertTrue(out.contains("t_0077 failed"), "失败关键行必须保留");
        assertTrue(out.contains("尾部：下一步请先完成 t_0055"), "尾部必须保留");
        assertTrue(out.contains("省略"), "应给出省略计数");
        assertTrue(out.contains("输出摘要（TaskUpdate）：原 "), out);
        assertTrue(out.contains(text.length() + " 字符"), "应标明原长度");
        assertTrue(out.contains("重新调用 TaskUpdate 查询或直接读取台账文件"), "应标明可重取方式");
        assertTrue(out.length() < text.length() / 2, "长输出应显著变短");
    }

    @Test
    void digestToolOutputCompressesVerifyItemKeepingHeadTailAndFailures() {
        StringBuilder sb = new StringBuilder();
        sb.append("验收未通过，证据已记录：任务 t_0001 · mvn -q -Dtest=FooTest test\n");
        sb.append("--- 验收输出 ---\n");
        for (int i = 1; i <= 80; i++) {
            if (i == 50) {
                sb.append("ERROR: expected:<1> but was:<2> AssertionFailedError\n");
            } else {
                sb.append("test step ").append(i).append(' ').append("w".repeat(40)).append('\n');
            }
        }
        sb.append("请修复后重新验收；若判断无法完成，用 drop 写明 reason。\n");
        String text = sb.toString();
        String out = ResultDigest.digestToolOutput("VerifyItem", text);
        assertTrue(out.startsWith("验收未通过，证据已记录"), out);
        assertTrue(out.contains("AssertionFailedError"), "失败信息必须保留");
        assertTrue(out.contains("请修复后重新验收"), "尾部结论必须保留");
        assertTrue(out.contains("输出摘要（VerifyItem）：原 "), out);
        assertTrue(out.length() < text.length() / 2, "长输出应显著变短");
    }
}
