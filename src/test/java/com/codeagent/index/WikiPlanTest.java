package com.codeagent.index;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WikiPlanTest {

    @TempDir
    Path ws;

    private void plan(String json) throws Exception {
        Path f = ws.resolve(WikiPlan.FILE);
        Files.createDirectories(f.getParent());
        Files.writeString(f, json);
    }

    @Test
    void missingOrBrokenPlanFallsBackToNone() throws Exception {
        assertTrue(WikiPlan.load(ws).empty());
        plan("{broken json");
        assertTrue(WikiPlan.load(ws).empty(), "解析失败按无计划放行，不拖住生成");
        assertEquals("", WikiPlan.factsBlock(ws));
    }

    @Test
    void loadsFactsOutlineModulesAndNotes() throws Exception {
        plan("""
                {"outline":["web","server"],
                 "modules":{"server":{"description":"后端服务"}},
                 "facts":["默认模型 deepseek-flash","密钥在仓库外"],
                 "notes":"作者备注"}
                """);
        WikiPlan.Plan p = WikiPlan.load(ws);
        assertEquals(List.of("web", "server"), p.outline());
        assertEquals("后端服务", p.modules().get("server").description());
        assertEquals(2, p.facts().size());
        assertEquals("作者备注", p.notes());
        String block = WikiPlan.factsBlock(ws);
        assertTrue(block.contains("默认模型 deepseek-flash"));
        assertTrue(block.contains(WikiPlan.FILE));
    }

    @Test
    void factCapsBoundInjectionSize() throws Exception {
        String longFact = "x".repeat(900);
        StringBuilder facts = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            facts.append('"').append(longFact).append("\",");
        }
        plan("{\"facts\":[" + facts.substring(0, facts.length() - 1) + "]}");
        WikiPlan.Plan p = WikiPlan.load(ws);
        assertTrue(p.facts().get(0).length() <= 501, "单条事实截断到上限");
        int total = p.facts().stream().mapToInt(String::length).sum();
        assertTrue(total <= 4000, "事实总量不超注入上限，实际 " + total);
    }

    @Test
    void outlineOrdersCardsAndKeepsTheRest() {
        List<ModuleIndex.Card> cards = List.of(
                card("server"), card("web"), card("native"));
        WikiPlan.Plan p = new WikiPlan.Plan(List.of("web", "ghost"), Map.of(), List.of(), "");
        List<ModuleIndex.Card> ordered = WikiPlan.order(cards, p);
        assertEquals(List.of("web", "server", "native"),
                ordered.stream().map(ModuleIndex.Card::name).toList());
    }

    @Test
    void templateIsEditableJsonWithCurrentModules() throws Exception {
        String tpl = WikiPlan.template(List.of(card("server"), card("web")));
        Path f = ws.resolve(WikiPlan.FILE);
        Files.createDirectories(f.getParent());
        Files.writeString(f, tpl);
        WikiPlan.Plan p = WikiPlan.load(ws);
        assertEquals(List.of("server", "web"), p.outline());
        assertTrue(p.empty() || p.outline().size() == 2);
    }

    private static ModuleIndex.Card card(String name) {
        return new ModuleIndex.Card(name, 3, 1, Map.of("java", 3), List.of(), List.of());
    }
}