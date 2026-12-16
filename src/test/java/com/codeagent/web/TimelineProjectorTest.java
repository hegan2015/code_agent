package com.codeagent.web;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TimelineProjectorTest {

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    private static List<Map<String, Object>> ofType(TimelineProjector p, String type) {
        return p.snapshotBlocks().stream().filter(b -> type.equals(b.get("type"))).collect(Collectors.toList());
    }

    @Test
    void pureTextTurnProducesSingleFinalBlock() {
        TimelineProjector p = new TimelineProjector();
        TimelineProjector.Patch p1 = p.apply("user_message", map("text", "你好"), 1000, 1);
        assertFalse(p1.isEmpty());
        p.apply("message", map("role", "assistant", "content", "你好，有什么可以帮你的？"), 1500, 2);
        p.apply("result", map("status", "success", "stop_reason", "stop", "turn_rounds", 1,
                "tool_calls", 0), 1600, 3);

        List<Map<String, Object>> users = ofType(p, "user");
        assertEquals(1, users.size());
        assertEquals("你好", users.get(0).get("text"));
        assertEquals("user-t1-1", users.get(0).get("id"));

        // 纯文本助手消息只在 final 中呈现一次
        assertTrue(ofType(p, "assistant_text").isEmpty());
        List<Map<String, Object>> finals = ofType(p, "final");
        assertEquals(1, finals.size());
        assertEquals("你好，有什么可以帮你的？", finals.get(0).get("final_text"));
        assertEquals("final-t1", finals.get(0).get("id"));
        assertEquals("success", finals.get(0).get("status"));

        // 本轮详情元信息块
        assertEquals(1, ofType(p, "meta").size());
        assertEquals(3, p.lastSeq());
        assertEquals(3, p.snapshotBlocks().size());
    }

    @Test
    void thinkingToolAndChangeProjectIntoStableBlocks() {
        TimelineProjector p = new TimelineProjector();
        p.apply("user_message", map("text", "改一下 A.java"), 1000, 1);
        p.apply("thinking", map("message_id", "m1", "delta", "先读文件"), 1100, 2);
        p.apply("thinking", map("message_id", "m1", "delta", "再决定改哪行"), 1200, 3);
        p.apply("message", map("role", "assistant", "message_id", "m1", "content", "我先看一下文件",
                "thinking", "先读文件再决定改哪行", "thinking_ms", 1200, "tool_calls", List.of(map("id", "u1"))),
                1300, 4);
        p.apply("tool_call", map("tool_use_id", "u1", "name", "ReadFile", "round", 1,
                "args", map("path", "src/A.java")), 1400, 5);
        p.apply("tool_result", map("tool_use_id", "u1", "ok", true, "duration_ms", 35,
                "text", "file content"), 1500, 6);
        p.apply("tool_call", map("tool_use_id", "u2", "name", "EditFile", "round", 2,
                "args", map("path", "src/A.java")), 1600, 7);
        p.apply("tool_result", map("tool_use_id", "u2", "ok", true, "duration_ms", 12,
                "text", "edited",
                "change", map("path", "src/A.java", "kind", "modified",
                        "before", "line1\nold\n", "after", "line1\nnew\n")), 1700, 8);
        p.apply("notice_dummy", map(), 1800, 9);
        p.apply("verify_run", map("command", "mvn test", "ok", true, "duration_ms", 2100), 1900, 10);
        p.apply("result", map("status", "success", "stop_reason", "stop", "turn_rounds", 2,
                "tool_calls", 2, "models_used", List.of("m1")), 2000, 11);

        List<Map<String, Object>> thinks = ofType(p, "thinking");
        assertEquals(1, thinks.size());
        assertEquals("done", thinks.get(0).get("state"));
        assertEquals("先读文件再决定改哪行", thinks.get(0).get("text"));
        assertNotNull(thinks.get(0).get("duration_ms"));
        assertFalse(((String) thinks.get(0).get("summary")).isEmpty());

        List<Map<String, Object>> texts = ofType(p, "assistant_text");
        assertEquals(1, texts.size());
        assertTrue(texts.get(0).get("text").toString().contains("我先看一下文件"));

        List<Map<String, Object>> tools = ofType(p, "tool");
        assertEquals(2, tools.size());
        Map<String, Object> edit = tools.stream().filter(b -> "EditFile".equals(b.get("name"))).findFirst().orElseThrow();
        assertEquals("src/A.java", edit.get("path"));
        assertEquals("ok", edit.get("state"));
        assertEquals(1, edit.get("add"));
        assertEquals(1, edit.get("del"));
        assertEquals("src/A.java", ((Map<?, ?>) edit.get("change")).get("path"));

        List<Map<String, Object>> finals = ofType(p, "final");
        assertEquals(1, finals.size());
        List<?> changed = (List<?>) finals.get(0).get("changed_files");
        assertEquals(1, changed.size());
        assertEquals("src/A.java", ((Map<?, ?>) changed.get(0)).get("path"));
        assertEquals(List.of("m1"), ((Map<?, ?>) finals.get(0).get("metrics")).get("models_used"));

        // verify 通知进默认详情范围；未识别事件保留为 detail 通知，供前端聚合进「本轮详情」
        List<Map<String, Object>> notices = ofType(p, "notice");
        assertEquals(2, notices.size());
        Map<String, Object> verify = notices.stream().filter(b -> "verify".equals(b.get("category"))).findFirst().orElseThrow();
        assertEquals("detail", verify.get("scope"));
        assertTrue(notices.stream().anyMatch(b -> "notice_dummy".equals(b.get("title"))
                && "detail".equals(b.get("scope"))));
        assertEquals(2, ofType(p, "meta").get(0).get("detail_count"));
    }

    @Test
    void multiTurnIdsStayDistinctAndErrorsMerge() {
        TimelineProjector p = new TimelineProjector();
        p.apply("user_message", map("text", "第一轮"), 1000, 1);
        p.apply("error", map("code", "E_X", "message", "boom"), 1100, 2);
        p.apply("error", map("code", "E_X", "message", "boom"), 1200, 3);
        p.apply("result", map("status", "failed", "stop_reason", "error"), 1300, 4);
        p.apply("user_message", map("text", "第二轮"), 2000, 5);
        p.apply("result", map("status", "success", "stop_reason", "stop", "final_text", "好了"), 2100, 6);

        List<Map<String, Object>> users = ofType(p, "user");
        assertEquals(2, users.size());
        assertEquals("user-t1-1", users.get(0).get("id"));
        assertEquals("user-t5-5", users.get(1).get("id"));

        List<Map<String, Object>> errors = ofType(p, "error");
        assertEquals(1, errors.size());
        assertEquals(2, errors.get(0).get("count"));
        assertEquals("failed", errors.get(0).get("state"));

        List<Map<String, Object>> finals = ofType(p, "final");
        assertEquals(2, finals.size());
        assertEquals("final-t1", finals.get(0).get("id"));
        assertEquals("final-t5", finals.get(1).get("id"));
        assertEquals("好了", finals.get(1).get("final_text"));
    }

    @Test
    void questionApprovalAndBlockedStatesAreProjected() {
        TimelineProjector p = new TimelineProjector();
        p.apply("user_message", map("text", "需要我选吗"), 1000, 1);
        p.apply("question_ask", map("request_id", "q-1", "questions",
                List.of(map("question", "选哪个？", "options", List.of(map("label", "A"))))), 1100, 2);
        p.apply("question_result", map("request_id", "q-1", "status", "answered",
                "answers", List.of(map("question", "选哪个？", "selected", List.of("A")))), 1200, 3);
        p.apply("permission_ask", map("request_id", "ap-1", "tool", "Bash", "reason", "要执行命令",
                "detail", "echo hi", "args", map("command", "echo hi")), 1300, 4);
        p.apply("permission_result", map("request_id", "ap-1", "decision", "deny", "by", "user"), 1400, 5);
        p.apply("result", map("status", "blocked", "stop_reason", "blocked",
                "blocked_reason", "等待确认", "blocked", true), 1500, 6);

        List<Map<String, Object>> qs = ofType(p, "question");
        assertEquals(1, qs.size());
        assertEquals("q-1", qs.get(0).get("request_id"));
        assertEquals("done", qs.get(0).get("state"));
        assertNotNull(qs.get(0).get("result"));
        assertEquals("answered", qs.get(0).get("result_status"));

        List<Map<String, Object>> approvals = ofType(p, "approval");
        assertEquals(1, approvals.size());
        assertEquals("denied", approvals.get(0).get("state"));
        assertEquals("deny", approvals.get(0).get("decision"));
        assertEquals("Bash", approvals.get(0).get("tool"));

        Map<String, Object> fin = ofType(p, "final").get(0);
        assertEquals("blocked", fin.get("state"));
        assertEquals(true, fin.get("blocked"));
        assertEquals("等待确认", fin.get("blocked_reason"));
        assertEquals("blocked", fin.get("stop_reason"));
    }

    @Test
    void answeredQuestionRemovalAndPatchCarriesOnlyChangedBlocks() {
        TimelineProjector p = new TimelineProjector();
        p.apply("user_message", map("text", "hi"), 1000, 1);
        p.apply("thinking", map("message_id", "m", "delta", "想一想"), 1100, 2);
        TimelineProjector.Patch patch = p.apply("message", map("role", "assistant", "message_id", "m",
                "content", "带工具答复", "tool_calls", List.of(map("id", "u"))), 1200, 3);
        assertTrue(patch.upserts().stream().anyMatch(b -> "assistant_text".equals(b.get("type"))));
        TimelineProjector.Patch r = p.apply("result", map("status", "success", "stop_reason", "stop"), 1300, 4);
        // 带工具消息的说明文本是已完结块，不随 result 清除
        assertTrue(r.removes().isEmpty());
        assertEquals(1, ofType(p, "assistant_text").size());
        // 此次 message 有 tool_calls，无纯文本候选
        assertEquals("", ofType(p, "final").get(0).get("final_text"));
    }

    @Test
    void streamingTextIsRemovedWhenFinalArrives() {
        TimelineProjector p = new TimelineProjector();
        p.apply("user_message", map("text", "hi"), 1000, 1);
        p.apply("token", map("message_id", "s", "delta", "最终"), 1100, 2);
        p.apply("token", map("message_id", "s", "delta", "答复"), 1200, 3);
        TimelineProjector.Patch r = p.apply("result", map("status", "success", "stop_reason", "stop",
                "final_text", "最终答复"), 1300, 4);
        assertTrue(r.removes().stream().anyMatch(id -> id.startsWith("text-")));
        assertTrue(ofType(p, "assistant_text").isEmpty());
        assertEquals("最终答复", ofType(p, "final").get(0).get("final_text"));
    }
}
