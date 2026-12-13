package com.codeagent.agent;

import com.codeagent.config.AppProps;
import com.codeagent.context.CostAccountant;
import com.codeagent.context.PricingTable;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 编辑轮选模：多文件/宽泛改动能力优先，单文件小改仍成本优先。 */
class ModelSelectorBroadEditTest {

    @TempDir
    Path temp;

    private ModelSelector selector;
    private final AgentEventListener out = (event, payload) -> {
    };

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
    void broadWordingEditRoutesToCapabilityModel() throws Exception {
        AgentSession s = session("s_broad", "把所有调用点统一替换为新接口");

        assertEquals("strong", selector.resolveModel(s, out, 1000));
    }

    @Test
    void multiFileSnapshotRoutesToCapabilityModel() throws Exception {
        AgentSession s = session("s_multi", "继续完成剩余改动");
        s.turnFiles = List.of(Map.of("path", "A.java"), Map.of("path", "B.java"));

        assertEquals("strong", selector.resolveModel(s, out, 1000));
    }

    @Test
    void singleFileSmallEditStaysCostFirst() throws Exception {
        AgentSession s = session("s_small", "修复 Foo.java 里的一个笔误");

        assertEquals("cheap", selector.resolveModel(s, out, 1000));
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