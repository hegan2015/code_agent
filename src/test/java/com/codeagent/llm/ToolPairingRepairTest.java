package com.codeagent.llm;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class ToolPairingRepairTest {

    private static ChatMessage assistantWithCalls(String... ids) {
        ChatMessage m = ChatMessage.assistant("");
        for (String id : ids) {
            ToolCall tc = new ToolCall();
            tc.id = id;
            tc.name = "ReadFile";
            tc.arguments = Map.of("path", "a.txt");
            m.toolCalls.add(tc);
        }
        return m;
    }

    @Test
    void pendingCallGetsSyntheticToolMessageBeforeNextNonTool() {
        ChatMessage a = assistantWithCalls("c1");
        ChatMessage u = ChatMessage.user("继续");
        List<ChatMessage> out = OpenAiCompatChatModel.repairToolPairing(List.of(a, u));
        assertEquals(3, out.size());
        assertSame(a, out.get(0));
        assertEquals("tool", out.get(1).role);
        assertEquals("c1", out.get(1).toolUseId);
        assertSame(u, out.get(2));
    }

    @Test
    void partiallyAnsweredParallelCallsFillOnlyMissing() {
        ChatMessage a = assistantWithCalls("c1", "c2");
        ChatMessage t1 = ChatMessage.tool("c1", "ok");
        ChatMessage u = ChatMessage.user("继续");
        List<ChatMessage> out = OpenAiCompatChatModel.repairToolPairing(List.of(a, t1, u));
        assertEquals(4, out.size());
        assertSame(t1, out.get(1));
        assertEquals("tool", out.get(2).role);
        assertEquals("c2", out.get(2).toolUseId);
        assertSame(u, out.get(3));
    }

    @Test
    void orphanToolMessageDropped() {
        ChatMessage t = ChatMessage.tool("ghost", "stale");
        ChatMessage u = ChatMessage.user("hi");
        List<ChatMessage> out = OpenAiCompatChatModel.repairToolPairing(List.of(t, u));
        assertEquals(1, out.size());
        assertSame(u, out.get(0));
    }

    @Test
    void wellFormedHistoryUntouched() {
        ChatMessage a = assistantWithCalls("c1");
        ChatMessage t = ChatMessage.tool("c1", "ok");
        ChatMessage u = ChatMessage.user("下一步");
        List<ChatMessage> out = OpenAiCompatChatModel.repairToolPairing(List.of(a, t, u));
        assertEquals(3, out.size());
        assertSame(a, out.get(0));
        assertSame(t, out.get(1));
        assertSame(u, out.get(2));
    }

    @Test
    void trailingPendingFlushedAtEnd() {
        ChatMessage a = assistantWithCalls("c1");
        List<ChatMessage> out = OpenAiCompatChatModel.repairToolPairing(List.of(a));
        assertEquals(2, out.size());
        assertEquals("c1", out.get(1).toolUseId);
    }
}
