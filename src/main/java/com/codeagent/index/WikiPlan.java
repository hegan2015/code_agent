package com.codeagent.index;

import com.codeagent.util.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * wiki_plan 式知识预干预：用户在 .codeagent/wiki-plan.json 里维护权威事实、模块大纲与备注，
 * 宿主生成代码库百科时按大纲排序、原样保留事实；开轮预取把事实直接注入证据包，
 * 让「用户认定的知识」先于模型自行摸索到达现场。计划是数据不是指令，解析失败一律按无计划放行。
 */
public final class WikiPlan {

    public static final String FILE = ".codeagent/wiki-plan.json";
    private static final int FACT_CAP = 500;
    private static final int FACTS_TOTAL_CAP = 4000;
    private static final int NOTES_CAP = 2000;
    private static final int OUTLINE_CAP = 200;

    public record ModuleNote(String description) {
    }

    public record Plan(List<String> outline, Map<String, ModuleNote> modules, List<String> facts, String notes) {
        public boolean empty() {
            return outline.isEmpty() && modules.isEmpty() && facts.isEmpty() && notes.isBlank();
        }
    }

    private static final Plan NONE = new Plan(List.of(), Map.of(), List.of(), "");

    private WikiPlan() {
    }

    public static Path file(Path workspace) {
        return workspace.resolve(FILE);
    }

    public static Plan load(Path workspace) {
        try {
            Path f = file(workspace);
            if (!Files.isRegularFile(f)) {
                return NONE;
            }
            Map<String, Object> m = Json.readMap(Files.readString(f));
            List<String> outline = new ArrayList<>();
            if (m.get("outline") instanceof List<?> l) {
                for (Object o : l) {
                    if (o instanceof String s && !s.isBlank() && outline.size() < OUTLINE_CAP) {
                        outline.add(s.trim());
                    }
                }
            }
            Map<String, ModuleNote> modules = new LinkedHashMap<>();
            if (m.get("modules") instanceof Map<?, ?> mm) {
                for (Map.Entry<?, ?> e : mm.entrySet()) {
                    if (e.getKey() instanceof String name && e.getValue() instanceof Map<?, ?> vm
                            && vm.get("description") instanceof String d && !d.isBlank()) {
                        modules.put(name, new ModuleNote(d.trim()));
                    }
                }
            }
            List<String> facts = new ArrayList<>();
            int total = 0;
            if (m.get("facts") instanceof List<?> l) {
                for (Object o : l) {
                    if (!(o instanceof String s) || s.isBlank()) {
                        continue;
                    }
                    String fact = s.trim();
                    if (fact.length() > FACT_CAP) {
                        fact = fact.substring(0, FACT_CAP) + "…";
                    }
                    if (total + fact.length() > FACTS_TOTAL_CAP) {
                        break;
                    }
                    facts.add(fact);
                    total += fact.length();
                }
            }
            String notes = m.get("notes") instanceof String n ? n.trim() : "";
            if (notes.length() > NOTES_CAP) {
                notes = notes.substring(0, NOTES_CAP) + "…";
            }
            return new Plan(List.copyOf(outline), Map.copyOf(modules), List.copyOf(facts), notes);
        } catch (Exception e) {
            return NONE;
        }
    }

    /** 证据包用的权威事实块；无计划/无事实返回空串。 */
    public static String factsBlock(Path workspace) {
        List<String> facts = load(workspace).facts();
        if (facts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("[权威事实 | " + FILE + "，用户维护，优先于自行检索结论]\n");
        for (String f : facts) {
            sb.append("- ").append(f).append('\n');
        }
        return sb.toString().stripTrailing();
    }

    /** 按大纲给模块卡排序：大纲点名的在前（按大纲顺序），其余保持索引顺序。 */
    public static List<ModuleIndex.Card> order(List<ModuleIndex.Card> cards, Plan plan) {
        if (plan.outline().isEmpty()) {
            return cards;
        }
        Map<String, ModuleIndex.Card> byName = new LinkedHashMap<>();
        for (ModuleIndex.Card c : cards) {
            byName.put(c.name(), c);
        }
        List<ModuleIndex.Card> out = new ArrayList<>();
        for (String name : plan.outline()) {
            ModuleIndex.Card c = byName.remove(name);
            if (c != null) {
                out.add(c);
            }
        }
        out.addAll(byName.values());
        return out;
    }

    /** 从当前模块索引生成可编辑的计划模板（不覆盖已有计划）。 */
    public static String template(List<ModuleIndex.Card> cards) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<String> outline = new ArrayList<>();
        Map<String, Object> modules = new LinkedHashMap<>();
        for (ModuleIndex.Card c : cards) {
            outline.add(c.name());
            modules.put(c.name(), Map.of("description", ""));
        }
        m.put("outline", outline);
        m.put("modules", modules);
        m.put("facts", List.of());
        m.put("notes", "");
        return Json.writePretty(m);
    }
}