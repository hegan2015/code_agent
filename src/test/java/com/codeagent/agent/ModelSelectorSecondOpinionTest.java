package com.codeagent.agent;

import com.codeagent.config.AppProps;
import com.codeagent.context.CostAccountant;
import com.codeagent.context.PricingTable;
import com.codeagent.llm.ChatModel;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.llm.ModelHealth;
import com.codeagent.llm.ModelProfile;
import com.codeagent.llm.ModelRouter;
import com.codeagent.tool.builtin.Requirements;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 第二意见：AUTO 下验证连续失败/回答含糊时强制切到能力档模型并发出 second_opinion 事件。 */
class ModelSelectorSecondOpinionTest {

    @TempDir
    Path temp;

    private ModelSelector selector;

    @BeforeEach
    void setUp() throws Exception {
        AppProps props = new AppProps();
        props.setHome(temp.toString());
        props.setWorkspace(temp.toString());
        Files.writeString(temp.resolve("pricing.json"), """
                {"currency":"CNY","unit":"per_million_tokens","source":"test","fetched_at":"%s","legacy_currency":"CNY",
                 "models":{"cheap":{"input":1,"output":2},"strong":{"input":10,"output":30}}}
                """.formatted(LocalDate.now()));
        ModelCatalog catalog = mock(ModelCatalog.class);
        when(catalog.strongDefault()).thenReturn("strong");
        when(catalog.strongModel()).thenReturn("strong");
        when(catalog.describe()).thenReturn(List.of(model("cheap", 1, 2), model("strong", 10, 30)));
        ChatModel strongChat = mock(ChatModel.class);
        when(strongChat.name()).thenReturn("strong");
        when(strongChat.contextWindow()).thenReturn(128000);
        when(catalog.get("strong")).thenReturn(strongChat);
        ModelRouter router = new ModelRouter(catalog, new CostAccountant(new PricingTable(props)),
                new ModelHealth(), new ModelProfile(props));
        selector = new ModelSelector(catalog, router);
    }

    private AgentSession session(String id, String userText) throws Exception {
        Path ws = Files.createDirectory(temp.resolve(id));
        AgentSession s = new AgentSession(id, ws, ModelCatalog.AUTO);
        Requirements.record(ws, id, 0, userText);
        return s;
    }

    @Test
    void pendingSecondOpinionEscalatesToStrongOnce() throws Exception {
        AgentSession s = session("s_opinion", "修复 Foo.java 里的一个笔误");
        assertEquals("cheap", selector.resolveModel(s, (event, payload) -> {
        }, 1000));

        List<String> events = new ArrayList<>();
        List<Map<String, Object>> payloads = new ArrayList<>();
        AgentEventListener out = (event, payload) -> {
            events.add(event);
            payloads.add(payload);
        };
        s.extra.put("second_opinion_pending", "验证连续失败");
        String picked = selector.resolveModel(s, out, 1000);
        assertEquals("strong", picked);
        assertFalse(s.extra.containsKey("second_opinion_pending"), "第二意见标记只消费一次");
        assertTrue(events.contains("second_opinion"), events.toString());
        Map<String, Object> ev = payloads.get(events.indexOf("second_opinion"));
        assertEquals("strong", ev.get("to"));
        assertEquals("cheap", ev.get("from"));
        assertEquals("验证连续失败", ev.get("trigger"));
        assertEquals(Boolean.TRUE, ev.get("changed"));
        assertTrue(String.valueOf(ev.get("reason")).contains("第二意见"));

        String next = selector.resolveModel(s, out, 1000);
        assertEquals("strong", next, "本轮固定为能力档模型");
    }

    @Test
    void secondOpinionDoesNotChangeNonAutoSession() throws Exception {
        AgentSession s = session("s_fixed", "修复 Foo.java 里的一个笔误");
        s.modelName = "deepseek-flash";
        List<String> events = new ArrayList<>();
        s.extra.put("second_opinion_pending", "验证连续失败");
        String picked = selector.resolveModel(s, (event, payload) -> events.add(event), 1000);
        assertEquals("deepseek-flash", picked);
        assertTrue(events.isEmpty());
        assertTrue(s.extra.containsKey("second_opinion_pending"));
    }

    @Test
    void missingPendingKeepsNormalCostFirstRouting() throws Exception {
        AgentSession s = session("s_normal", "修复 Foo.java 里的一个笔误");
        String picked = selector.resolveModel(s, (event, payload) -> {
        }, 1000);
        assertEquals("cheap", picked);
        assertFalse(s.extra.containsKey("second_opinion_pending"));
    }

    private static Map<String, Object> model(String name, int input, int output) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("context_window", 128000);
        m.put("key_configured", true);
        m.put("input_price", input);
        m.put("output_price", output);
        m.put("price_currency", "CNY");
        return m;
    }
}
