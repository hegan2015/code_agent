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
    void todosGoToHostTailNotSystemPrompt() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        Files.createDirectories(ws.resolve(".codeagent"));
        Files.writeString(ws.resolve(".codeagent/todos.json"),
                "[{\"content\":\"步骤甲\",\"status\":\"in_progress\"}]");
        AgentSession s = new AgentSession("s1", ws, "local-stub");

        String tail = ContextManager.hostTodos(s);
        assertTrue(tail.startsWith("[宿主注入]"));
        assertTrue(tail.contains("- [in_progress] 步骤甲"));

        ToolContext ctx = new ToolContext(s, ws, s.additionalDirectories);
        assertFalse(SystemPrompts.main(s, ctx, "", "").contains("步骤甲"),
                "系统提示不得再携带待办，否则 prompt cache 前缀每轮失效");

        Files.delete(ws.resolve(".codeagent/todos.json"));
        assertEquals("", ContextManager.hostTodos(s));
    }
}
