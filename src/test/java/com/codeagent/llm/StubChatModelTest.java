package com.codeagent.llm;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StubChatModelTest {

    private final StubChatModel model = new StubChatModel();

    @Test
    void scriptWinsOverTrailingHostNudge() {
        List<ChatMessage> messages = List.of(
                ChatMessage.system("sys"),
                ChatMessage.user("<script>[{\"name\":\"Glob\",\"args\":{\"pattern\":\"**/*.java\"}}]</script>"),
                ChatMessage.user("[宿主指令] 这是多文件任务，动手前先探索。"));
        ChatResponse r = model.call(messages, List.of(Map.of("name", "Glob")), null);
        assertEquals(1, r.toolCalls.size());
        assertEquals("Glob", r.toolCalls.get(0).name);
    }

    @Test
    void latestUserTextUsedWhenNoScript() {
        List<ChatMessage> messages = List.of(
                ChatMessage.system("sys"),
                ChatMessage.user("普通请求"),
                ChatMessage.user("[宿主指令] 收尾轮只做汇报。"));
        ChatResponse r = model.call(messages, List.of(Map.of("name", "Glob")), null);
        assertTrue(r.toolCalls.isEmpty());
        assertTrue(r.text.contains("[宿主指令]"));
    }
}
