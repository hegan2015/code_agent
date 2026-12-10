package com.codeagent.context;

import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SystemPrompts;
import com.codeagent.llm.ChatMessage;
import com.codeagent.llm.ToolCall;
import com.codeagent.tool.ToolContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContextTokenSavingTest {

    @TempDir
    Path temp;

    private static ChatMessage assistantWith(String tool, Map<String, Object> args) {
        ChatMessage m = ChatMessage.assistant("");
        m.toolCalls.add(new ToolCall("tu_1", tool, args));
        return m;
    }

    @Test
    void writeBodyStubbedButPathAndIdentityKept() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("path", "src/A.java");
        args.put("content", "x".repeat(5000));
        ChatMessage m = assistantWith("WriteFile", args);

        assertTrue(ContextManager.stubWriteArgs(m));
        assertEquals("src/A.java", m.toolCalls.get(0).arguments.get("path"));
        assertEquals(ContextManager.ARG_STUB, m.toolCalls.get(0).arguments.get("content"));
        assertEquals("tu_1", m.toolCalls.get(0).id);
        assertEquals("WriteFile", m.toolCalls.get(0).name);
        assertFalse(ContextManager.stubWriteArgs(m), "重复淘汰必须幂等");
    }

    @Test
    void editBodiesStubbedAndReadToolsUntouched() {
        Map<String, Object> edit = new LinkedHashMap<>();
        edit.put("path", "src/B.java");
        edit.put("old_string", "old body");
        edit.put("new_string", "new body");
        ChatMessage em = assistantWith("EditFile", edit);
        assertTrue(ContextManager.stubWriteArgs(em));
        assertEquals(ContextManager.ARG_STUB, em.toolCalls.get(0).arguments.get("old_string"));
        assertEquals(ContextManager.ARG_STUB, em.toolCalls.get(0).arguments.get("new_string"));

        Map<String, Object> grep = new LinkedHashMap<>();
        grep.put("pattern", "some-pattern");
        ChatMessage gm = assistantWith("Grep", grep);
        assertFalse(ContextManager.stubWriteArgs(gm));
        assertEquals("some-pattern", gm.toolCalls.get(0).arguments.get("pattern"));
    }

    @Test
    void bashTruncationReachesFixedPoint() {
        String long1 = "line-".repeat(40) + "\n";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            sb.append(i).append("-").append(long1);
        }
        String once = ContextManager.truncateBashOutput(sb.toString());
        assertTrue(once.contains("[中间省略 "));
        assertTrue(once.length() < sb.length());
        assertEquals(once, ContextManager.truncateBashOutput(once), "重复淘汰必须幂等，否则每轮都发压缩卡");
    }

    @Test
    void repeatedEvictOnSameHistoryReportsNoChange() throws Exception {
        Path ws = temp.resolve("ws2");
        AgentSession s = new AgentSession("s2", ws, "local-stub");
        ChatMessage call = ChatMessage.assistant("");
        call.toolCalls.add(new ToolCall("tu_9", "Bash", new LinkedHashMap<>(Map.of("command", "ls"))));
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            out.append(i).append('-').append("x".repeat(200)).append('\n');
        }
        s.history.add(call);
        s.history.add(ChatMessage.tool("tu_9", out.toString()));

        ContextManager cm = new ContextManager(new com.codeagent.config.AppProps(), null, null, null, null);
        java.lang.reflect.Method ev = ContextManager.class.getDeclaredMethod("evict", AgentSession.class);
        ev.setAccessible(true);
        assertEquals(Boolean.TRUE, ev.invoke(cm, s), "首次淘汰应截断长 Bash 输出");
        assertEquals(Boolean.FALSE, ev.invoke(cm, s), "同一历史再次淘汰必须无变更，否则每轮都发「节省 0」压缩卡");
    }

    @Test
    void evictingReadFileResultInvalidatesReadState() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws3"));
        Files.writeString(ws.resolve("a.txt"), "l1\nl2\n");
        AgentSession s = new AgentSession("s3", ws, "local-stub");
        s.readState.put("a.txt", new AgentSession.ReadState(1L, "h", true));
        ChatMessage call = ChatMessage.assistant("");
        call.toolCalls.add(new ToolCall("tu_r", "ReadFile", new LinkedHashMap<>(Map.of("path", "a.txt"))));
        s.history.add(call);
        s.history.add(ChatMessage.tool("tu_r", "1\tl1\n2\tl2\n"));
        for (int i = 0; i < 8; i++) {
            s.history.add(ChatMessage.user("filler " + i));
        }

        ContextManager cm = new ContextManager(new com.codeagent.config.AppProps(), null, null, null, null);
        java.lang.reflect.Method ev = ContextManager.class.getDeclaredMethod("evict", AgentSession.class);
        ev.setAccessible(true);
        assertEquals(Boolean.TRUE, ev.invoke(cm, s));
        assertFalse(s.readState.containsKey("a.txt"),
                "正文被占位后读状态必须失效，否则重读会被误判「未变更」拿不到内容");
    }

    @Test
    void compressionKeepsEvidenceAnchors() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws4"));
        Files.createDirectories(ws.resolve("src"));
        Files.writeString(ws.resolve("src/A.java"), "class A {}\n");
        AgentSession s = new AgentSession("s4", ws, "local-stub");
        ChatMessage call = ChatMessage.assistant("");
        call.toolCalls.add(new ToolCall("tu_a", "ReadFile", new LinkedHashMap<>(Map.of("path", "src/A.java"))));
        s.history.add(call);
        s.history.add(ChatMessage.tool("tu_a", "1\tclass A {}\n"));

        ContextManager cm = new ContextManager(new com.codeagent.config.AppProps(), null, null, null, null);
        java.lang.reflect.Method cap = ContextManager.class.getDeclaredMethod(
                "captureAnchors", AgentSession.class, ToolContext.class);
        cap.setAccessible(true);
        cap.invoke(cm, s, new ToolContext(s, ws, s.additionalDirectories));

        var anchors = ContextManager.anchors(s);
        assertTrue(anchors.stream().anyMatch(a -> a.startsWith("src/A.java:1 #")), anchors.toString());
        String tail = ContextManager.hostTail(s);
        assertTrue(tail.contains("[证据锚点]"));
        assertTrue(tail.contains("src/A.java:1"));
        assertTrue(ContextManager.shortHash(ws.resolve("src/A.java")).startsWith("#"));
    }

    @Test
    void hostTailInjectedOnlyWhenNeeded() {
        assertTrue(ContextManager.shouldInjectHostTail(true, false, false), "本轮首轮必须注入");
        assertFalse(ContextManager.shouldInjectHostTail(false, false, false), "内容未变且非首轮不重复注入");
        assertTrue(ContextManager.shouldInjectHostTail(false, false, true), "内容变化必须注入");
        assertTrue(ContextManager.shouldInjectHostTail(false, true, false), "摘要压缩丢失历史后必须重注入");
    }

    @Test
    void ledgerAndStepsGoToHostTailNotSystemPrompt() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        Files.createDirectories(ws.resolve(".codeagent/tasks"));
        Files.writeString(ws.resolve(".codeagent/tasks/s1.json"),
                "{\"version\":1,\"rev\":3,\"tasks\":[{\"id\":\"t_1\",\"content\":\"任务乙\",\"status\":\"pending\"}]}");
        Files.createDirectories(ws.resolve(".codeagent/todos"));
        Files.writeString(ws.resolve(".codeagent/todos/s1.json"),
                "[{\"content\":\"步骤甲\",\"status\":\"in_progress\"}]");
        AgentSession s = new AgentSession("s1", ws, "local-stub");

        String tail = ContextManager.hostTail(s);
        assertTrue(tail.startsWith("[宿主注入]"));
        assertTrue(tail.contains("- [pending] 任务乙（t_1）"), "台账必须注入宿主尾");
        assertTrue(tail.contains("[本轮执行步骤]"));
        assertTrue(tail.contains("- [in_progress] 步骤甲"), "本轮步骤必须注入宿主尾");

        ToolContext ctx = new ToolContext(s, ws, s.additionalDirectories);
        assertFalse(SystemPrompts.main(s, ctx, "", "").contains("步骤甲"),
                "系统提示不得再携带待办，否则 prompt cache 前缀每轮失效");

        Files.delete(ws.resolve(".codeagent/todos/s1.json"));
        String onlyLedger = ContextManager.hostTail(s);
        assertTrue(onlyLedger.contains("任务乙"), "步骤清空后仍注入台账");
        assertFalse(onlyLedger.contains("[本轮执行步骤]"), "无步骤时不得出现空步骤段");
    }
}
