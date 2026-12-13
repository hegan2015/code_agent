package com.codeagent.llm;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.context.CostAccountant;
import com.codeagent.context.PricingTable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 金额降档只影响成本优先路由；规划/只读/修复/宽泛编辑的能力档不参与降档（与注释契约一致）。 */
class ModelRouterDowngradeGateTest {

    @TempDir
    Path temp;

    private AppProps props;
    private CostAccountant cost;
    private ModelCatalog catalog;
    private ModelRouter router;

    @BeforeEach
    void setUp() throws Exception {
        props = new AppProps();
        props.setHome(temp.toString());
        props.setWorkspace(temp.toString());
        Files.writeString(temp.resolve("pricing.json"), """
                {"currency":"CNY","unit":"per_million_tokens","source":"test","fetched_at":"%s","legacy_currency":"CNY",
                 "models":{"cheap":{"input":1,"output":2},"strong":{"input":100,"output":300}}}
                """.formatted(LocalDate.now()));
        cost = new CostAccountant(new PricingTable(props));
        catalog = mock(ModelCatalog.class);
        when(catalog.strongDefault()).thenReturn("strong");
        when(catalog.strongModel()).thenReturn("strong");
        when(catalog.describe()).thenReturn(List.of(
                model("cheap", 1, 2), model("strong", 100, 300)));
        router = new ModelRouter(catalog, cost, new ModelHealth(), new ModelProfile(props));
    }

    private AgentSession spentBeyondDowngradeLine(String id) {
        AgentSession s = new AgentSession(id, temp, ModelCatalog.AUTO);
        // strong 单价 100/300：一次调用即产生可观累计金额，能力档仍不得降档
        cost.record(s, "strong", new Usage(100000, 1000, 0, 100000, true), "turn");
        return s;
    }

    @Test
    void repairAndStrongKeepCapabilityModelBeyondDowngradeLine() {
        AgentSession s = spentBeyondDowngradeLine("s_dg1");

        ModelRouter.Decision repair = router.routeRepair(s, 1000, Set.of());
        assertEquals("strong", repair.model(), "修复阶段不参与降档");
        assertEquals("strong", router.routeStrong(s, 1000, Set.of()).model(), "规划/探索不参与降档");
        assertEquals("strong", router.routeReadOnly(s, 1000, Set.of()).model(), "只读定位不参与降档");
        assertEquals("strong", router.routeEdit(s, 1000, Set.of()).model(), "宽泛编辑不参与降档");
    }

    @Test
    void costFirstRouteStillTakesCheapestBeyondDowngradeLine() {
        AgentSession s = spentBeyondDowngradeLine("s_dg2");

        assertEquals("cheap", router.route(s, 1000, Set.of()).model(), "EDIT 成本优先路由保持便宜档");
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