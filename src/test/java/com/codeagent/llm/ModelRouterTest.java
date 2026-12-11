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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ModelRouterTest {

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
                 "models":{"cheap":{"input":1,"output":2},"mid":{"input":2,"output":4},"strong":{"input":10,"output":30}}}
                """.formatted(LocalDate.now()));
        cost = new CostAccountant(new PricingTable(props));
        catalog = mock(ModelCatalog.class);
        when(catalog.strongDefault()).thenReturn("strong");
        router = new ModelRouter(catalog, cost, props, new ModelHealth(), new ModelProfile(props));
    }

    private static ModelRouter.Candidate cand(String name, double est, Integer measured) {
        return new ModelRouter.Candidate(name, 128000, est, measured == null ? null : measured.doubleValue());
    }

    @Test
    void emptyPoolKeepsDefaultStrongModel() {
        ModelRouter.Decision d = ModelRouter.decide(List.of(), "strong");

        assertThat(d.model()).isNull();
        assertThat(d.reason()).contains("无可用候选");
        assertThat(d.fallbacks()).isEmpty();
    }

    @Test
    void readOnlyRequestUsesCapabilityModelNotCheapest() {
        AgentSession s = new AgentSession("s7", temp, ModelCatalog.AUTO);
        when(catalog.describe()).thenReturn(List.of(
                model("cheap", 128000, true, 1, 2),
                model("strong", 128000, true, 10, 30)));
        when(catalog.strongModel()).thenReturn("strong");

        ModelRouter.Decision d = router.routeReadOnly(s, 1000, Set.of());

        assertThat(d.model()).isEqualTo("strong");
        assertThat(d.reason()).contains("只读定位请求").contains("名义估算");
    }

    @Test
    void workRequestStartsFromCheapestWithStrongAsFallback() {
        List<ModelRouter.Candidate> pool = List.of(cand("cheap", 0.01, null),
                cand("mid", 0.05, null), cand("strong", 0.2, null));

        ModelRouter.Decision d = ModelRouter.decide(pool, "strong");
        assertThat(d.model()).isEqualTo("cheap");
        assertThat(d.reason()).contains("便宜档起步").contains("验收失败下轮升 strong");
        assertThat(d.fallbacks()).containsExactly("mid", "strong");
    }

    @Test
    void unavailableStrongModelFallsBackToCheapest() {
        ModelRouter.Decision d = ModelRouter.decide(
                List.of(cand("cheap", 0.01, null), cand("mid", 0.05, null)), "strong");

        assertThat(d.model()).isEqualTo("cheap");
        assertThat(d.reason()).contains("最便宜可用");
    }

    @Test
    void fallbacksAreCheapestFirstAndExcludeChosen() {
        ModelRouter.Decision d = ModelRouter.decide(List.of(cand("cheap", 0.01, null),
                cand("mid", 0.05, null), cand("strong", 0.2, null), cand("extra", 0.9, null)),
                "strong");

        assertThat(d.model()).isEqualTo("cheap");
        assertThat(d.fallbacks()).containsExactly("mid", "strong", "extra");
    }

    @Test
    void thinkingRequestUsesConfiguredStrongModel() {
        AgentSession s = new AgentSession("s5", temp, ModelCatalog.AUTO);
        when(catalog.describe()).thenReturn(List.of(
                model("cheap", 128000, true, 1, 2),
                model("mid", 128000, true, 2, 4),
                model("strong", 128000, true, 10, 30)));
        when(catalog.strongModel()).thenReturn("strong");

        ModelRouter.Decision d = router.routeStrong(s, 1000, Set.of());

        assertThat(d.model()).isEqualTo("strong");
        assertThat(d.reason()).contains("规划/探索请求").contains("强模型");
    }

    @Test
    void thinkingRequestFallsBackToPriciestUsableCandidate() {
        AgentSession s = new AgentSession("s6", temp, ModelCatalog.AUTO);
        when(catalog.describe()).thenReturn(List.of(
                model("cheap", 8000, true, 1, 2),
                model("strong", 128000, true, 10, 30)));
        when(catalog.strongModel()).thenReturn("missing");

        assertThat(router.routeStrong(s, 1000, Set.of()).model()).isEqualTo("strong");
        /* 窗口筛掉便宜档后，仍然落在能力档 */
        assertThat(router.routeStrong(s, 10000, Set.of()).model()).isEqualTo("strong");
    }

    @Test
    void candidatesFilterKeyPriceWindowAndExclusions() {
        AgentSession s = new AgentSession("s1", temp, ModelCatalog.AUTO);
        when(catalog.describe()).thenReturn(List.of(
                model("cheap", 128000, true, 1, 2),
                model("mid", 128000, true, 2, 4),
                model("no-key", 128000, false, 1, 1),
                model("no-price", 128000, true, null, null),
                model("tiny", 8000, true, 10, 30)));

        assertThat(router.candidates(s, 1000, Set.of())).extracting(ModelRouter.Candidate::name)
                .containsExactly("cheap", "mid", "tiny");
        /* 窗口需容得下当前占用 ×1.2：10000×1.2=12000，8000 窗口的 tiny 出局 */
        assertThat(router.candidates(s, 10000, Set.of())).extracting(ModelRouter.Candidate::name)
                .containsExactly("cheap", "mid");
        assertThat(router.candidates(s, 1000, Set.of("cheap"))).extracting(ModelRouter.Candidate::name)
                .containsExactly("mid", "tiny");
        assertThat(router.candidates(s, 1000, Set.of()).get(0).nominalPerCall())
                .isEqualTo(3 * 8000 / 1_000_000d);
    }

    @Test
    void measuredCostReordersNominalRanking() {
        AgentSession s = new AgentSession("s2", temp, ModelCatalog.AUTO);
        when(catalog.describe()).thenReturn(List.of(
                model("cheap", 128000, true, 1, 2),
                model("mid", 128000, true, 2, 4)));
        /* cheap 名义更便宜，但实测每次都在缓存未命中上吃亏 → 实测优先于挂牌价 */
        for (int i = 0; i < 3; i++) {
            cost.record(s, "cheap", new Usage(60000, 4000, 0, 60000, true), "turn");
            cost.record(s, "mid", new Usage(20000, 1000, 18000, 2000, true), "turn");
        }

        List<ModelRouter.Candidate> pool = router.candidates(s, 1000, Set.of());

        assertThat(pool.get(0).name()).isEqualTo("mid");
        assertThat(pool.get(0).measuredPerCall()).isNotNull();
        assertThat(ModelRouter.decide(pool, "strong").reason()).contains("实测均次");
        assertThat(router.auxModel(s, 1000, "strong", Set.of())).isEqualTo("mid");
    }

    @Test
    void auxModelFallsBackWhenNoCandidate() {
        AgentSession s = new AgentSession("s3", temp, ModelCatalog.AUTO);
        when(catalog.describe()).thenReturn(List.of(model("no-price", 128000, true, null, null)));

        assertThat(router.auxModel(s, 1000, "strong", Set.of())).isEqualTo("strong");
    }

    @Test
    void measuredCostPerCallNeedsThreeTurnSamplesOfSameModel() {
        AgentSession s = new AgentSession("s4", temp, ModelCatalog.AUTO);

        assertThat(cost.measuredCostPerCall(s, "cheap")).isNull();
        cost.record(s, "cheap", new Usage(1000, 100, 0, 1000, true), "turn");
        cost.record(s, "cheap", new Usage(1000, 100, 0, 1000, true), "turn");
        assertThat(cost.measuredCostPerCall(s, "cheap")).isNull();
        cost.record(s, "cheap", new Usage(1000, 100, 0, 1000, true), "turn");
        cost.record(s, "mid", new Usage(9000, 900, 0, 9000, true), "turn");

        double perCall = cost.record(s, "cheap", new Usage(1000, 100, 0, 1000, true), "turn").delta();
        assertThat(cost.measuredCostPerCall(s, "cheap")).isCloseTo(perCall, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(cost.measuredCostPerCall(s, "unknown")).isNull();

        /* 压缩调用不反映主循环成本，不参与均次 */
        cost.record(s, "cheap", new Usage(90000, 500, 0, 90000, true), "compact");
        assertThat(cost.measuredCostPerCall(s, "cheap")).isCloseTo(perCall, org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void lightRequestTakesCheapestUsableCandidate() {
        AgentSession s = new AgentSession("s8", temp, ModelCatalog.AUTO);
        when(catalog.describe()).thenReturn(List.of(
                model("cheap", 128000, true, 1, 2),
                model("strong", 128000, true, 10, 30)));

        ModelRouter.Decision d = router.routeLight(s, 1000, Set.of());

        assertThat(d.model()).isEqualTo("cheap");
        assertThat(d.reason()).contains("问答/汇报请求").contains("成本优先");
    }

    @Test
    void profilePassRateOutranksConfiguredStrongModel() throws Exception {
        AgentSession s = new AgentSession("s9", temp, ModelCatalog.AUTO);
        when(catalog.describe()).thenReturn(List.of(
                model("cheap", 128000, true, 1, 2),
                model("mid", 128000, true, 5, 10),
                model("strong", 128000, true, 10, 30)));
        when(catalog.strongModel()).thenReturn("strong");
        Files.writeString(temp.resolve("model-profile.json"), """
                {"locate":{"mid":{"pass":9,"n":10},"strong":{"pass":3,"n":10}}}
                """);

        ModelRouter.Decision d = router.routeReadOnly(s, 1000, Set.of());

        assertThat(d.model()).isEqualTo("mid");
        assertThat(d.reason()).contains("实测通过率最优").contains("90");
    }

    @Test
    void strongRouteReadsEditProfileWrittenByBench() throws Exception {
        AgentSession s = new AgentSession("s9b", temp, ModelCatalog.AUTO);
        when(catalog.describe()).thenReturn(List.of(
                model("cheap", 128000, true, 1, 2),
                model("mid", 128000, true, 5, 10),
                model("strong", 128000, true, 10, 30)));
        when(catalog.strongModel()).thenReturn("strong");
        Files.writeString(temp.resolve("model-profile.json"), """
                {"edit":{"mid":{"pass":9,"n":10},"strong":{"pass":3,"n":10}}}
                """);

        ModelRouter.Decision d = router.routeStrong(s, 1000, Set.of());

        assertThat(d.model()).isEqualTo("mid");
        assertThat(d.reason()).contains("实测通过率最优");
        assertThat(router.routeRepair(s, 1000, Set.of()).model()).isEqualTo("mid");
    }

    @Test
    void capabilityRouteAlsoDowngradesAfterAutoDowngradeLine() {
        AgentSession s = new AgentSession("s11", temp, ModelCatalog.AUTO);
        when(catalog.describe()).thenReturn(List.of(
                model("cheap", 128000, true, 1, 2),
                model("strong", 128000, true, 100, 300)));
        when(catalog.strongModel()).thenReturn("strong");
        props.setAutoDowngradeCost(0.01);
        cost.record(s, "strong", new Usage(100000, 1000, 0, 100000, true), "turn");

        ModelRouter.Decision d = router.routeReadOnly(s, 1000, Set.of());

        assertThat(d.model()).isEqualTo("cheap");
        assertThat(d.reason()).contains("自动降档线").contains("只读定位");
    }

    @Test
    void rejectedModelIsCooledImmediately() {
        AgentSession s = new AgentSession("s12", temp, ModelCatalog.AUTO);
        when(catalog.describe()).thenReturn(List.of(
                model("cheap", 128000, true, 1, 2),
                model("strong", 128000, true, 10, 30)));

        router.health().reject("cheap");

        assertThat(router.routeLight(s, 1000, Set.of()).model()).isEqualTo("strong");
    }

    @Test
    void unhealthyModelIsSkippedUntilCooldownRecovers() {
        AgentSession s = new AgentSession("s10", temp, ModelCatalog.AUTO);
        when(catalog.describe()).thenReturn(List.of(
                model("cheap", 128000, true, 1, 2),
                model("strong", 128000, true, 10, 30)));
        when(catalog.strongModel()).thenReturn("strong");
        for (int i = 0; i < 6; i++) {
            router.health().record("cheap", false);
        }

        assertThat(router.routeLight(s, 1000, Set.of()).model()).isEqualTo("strong");

        router.health().record("cheap", true);
        assertThat(router.routeLight(s, 1000, Set.of()).model()).isEqualTo("cheap");
    }

    private static Map<String, Object> model(String name, int window, boolean key, Integer input, Integer output) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("context_window", window);
        m.put("key_configured", key);
        if (input != null) {
            m.put("input_price", input);
            m.put("output_price", output);
            m.put("price_currency", "CNY");
        }
        return m;
    }
}
