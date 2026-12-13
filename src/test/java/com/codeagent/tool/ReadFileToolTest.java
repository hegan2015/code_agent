package com.codeagent.tool;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.builtin.ReadFileTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReadFileToolTest {

    @TempDir
    Path temp;

    private static ToolContext ctx(AgentSession s) {
        return new ToolContext(s, s.workspace, s.additionalDirectories);
    }

    @Test
    void unchangedFullReadReturnsShortMarker() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        Files.writeString(ws.resolve("a.txt"), "line-1\nline-2\n");
        AgentSession s = new AgentSession("s", ws, "local-stub");
        ReadFileTool tool = new ReadFileTool();
        ToolContext c = ctx(s);

        ToolResult first = tool.execute(c, Map.of("path", "a.txt"));
        assertTrue(first.ok);
        assertTrue(first.text.contains("1\tline-1"), "首次读取必须带正文");

        ToolResult second = tool.execute(c, Map.of("path", "a.txt"));
        assertTrue(second.ok);
        assertTrue(second.text.startsWith("[未变更]"), second.text);
        assertTrue(second.text.contains("force=true"), "必须告诉模型如何强制重读：" + second.text);
        assertTrue(second.text.length() < 120, "未变更回执必须是短消息：" + second.text);
        assertFalse(second.text.contains("line-1"), "未变更时不得重发正文");
        assertFalse(second.truncated, "未变更回执不算截断");
    }

    @Test
    void changedFileIsResentInFull() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        Path f = ws.resolve("a.txt");
        Files.writeString(f, "line-1\n");
        AgentSession s = new AgentSession("s", ws, "local-stub");
        ReadFileTool tool = new ReadFileTool();
        ToolContext c = ctx(s);

        assertTrue(tool.execute(c, Map.of("path", "a.txt")).text.contains("line-1"));
        Files.writeString(f, "line-1\nline-3\n");
        ToolResult again = tool.execute(c, Map.of("path", "a.txt"));
        assertTrue(again.text.contains("line-3"), "内容变化后必须重发全文：" + again.text);
    }

    @Test
    void rangeReadAndForceBypassDedupe() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        Files.writeString(ws.resolve("a.txt"), "l1\nl2\nl3\n");
        AgentSession s = new AgentSession("s", ws, "local-stub");
        ReadFileTool tool = new ReadFileTool();
        ToolContext c = ctx(s);

        assertTrue(tool.execute(c, Map.of("path", "a.txt")).text.contains("1\tl1"));

        ToolResult range = tool.execute(c, Map.of("path", "a.txt", "offset", 2, "limit", 1));
        assertTrue(range.text.contains("2\tl2"), "分段读取必须返回正文：" + range.text);

        ToolResult forced = tool.execute(c, Map.of("path", "a.txt", "force", true));
        assertTrue(forced.text.contains("1\tl1"), "force=true 必须返回正文：" + forced.text);
    }

    @Test
    void partialReadDoesNotClaimFullContentKnown() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        Files.writeString(ws.resolve("a.txt"), "l1\nl2\nl3\n");
        AgentSession s = new AgentSession("s", ws, "local-stub");
        ReadFileTool tool = new ReadFileTool();
        ToolContext c = ctx(s);

        ToolResult partial = tool.execute(c, Map.of("path", "a.txt", "limit", 1));
        assertTrue(partial.text.contains("1\tl1"));
        assertFalse(partial.text.contains("3\tl3"), "limit=1 只能给第一行");

        ToolResult full = tool.execute(c, Map.of("path", "a.txt"));
        assertTrue(full.text.contains("3\tl3"),
                "上次只读了部分，本次整读必须返回全文而不是未变更标记：" + full.text);
    }

    @Test
    void budgetTruncatedReadKeepsContinuationHintAndDoesNotClaimFull() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        StringBuilder body = new StringBuilder();
        for (int i = 1; i <= 400; i++) {
            body.append("line-").append(i).append("-").append("x".repeat(60)).append('\n');
        }
        Files.writeString(ws.resolve("big.txt"), body.toString());
        AgentSession s = new AgentSession("s", ws, "local-stub");
        ReadFileTool tool = new ReadFileTool();
        ToolContext c = ctx(s);

        ToolResult first = tool.execute(c, Map.of("path", "big.txt"));
        assertTrue(first.ok);
        assertTrue(first.truncated, "超预算必须标截断");
        assertTrue(first.text.length() <= tool.resultLimit(), "交付不得超过工具上限");
        assertTrue(first.text.contains("用 offset="), "必须给出续读入口：" + first.text.substring(first.text.length() - 120));
        assertFalse(first.text.contains("line-400-"), "预算外的行不应出现");
        assertFalse(s.readState.get("big.txt").full(), "只交付了前半篇不得记 full=true");

        ToolResult second = tool.execute(c, Map.of("path", "big.txt"));
        assertTrue(second.text.contains("line-1-"),
                "上次未整篇交付，本次整读必须重发正文而不是回「未变更」：" + second.text.substring(0, Math.min(80, second.text.length())));
    }
}
