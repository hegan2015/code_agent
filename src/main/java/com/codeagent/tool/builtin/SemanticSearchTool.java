package com.codeagent.tool.builtin;

import com.codeagent.distill.DistillStore;
import com.codeagent.index.Fusion;
import com.codeagent.index.IndexFiles;
import com.codeagent.index.LocalReranker;
import com.codeagent.index.LocalTfidfEmbedder;
import com.codeagent.index.SymbolIndex;
import com.codeagent.index.VectorIndex;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import java.util.HashMap;
import java.util.Set;
import java.util.function.ToDoubleFunction;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 语义检索：向量召回 + 轻量字面召回混合排序；索引不可用时降级纯字面并标注，不抛裸栈。
 * 融合粒度是 chunk（path#起始行）而不是文件：同文件多个相关方法各自参与排名，
 * 字面/符号命中落在向量 chunk 行范围内时并入该 chunk 记 hybrid，否则自成一条。
 */
@Component
public class SemanticSearchTool implements Tool {

    /** 三路召回的信道权重（RRF 融合时作用在名次上，不要求分数同量纲）。 */
    private static final double VECTOR_WEIGHT = 1.0;
    private static final double LEXICAL_WEIGHT = 0.8;
    private static final double SYMBOL_WEIGHT = 0.5;
    private static final int SNIPPET_CAP = 320;
    /** 字面召回每文件最多保留的行数：同文件多命中点各自成条，但不让单文件刷屏。 */
    private static final int LEXICAL_LINES_PER_FILE = 3;
    /** 最终展示每文件上限：向量/字面/符号多路叠加后仍不让单文件垄断结果。 */
    private static final int FILE_RESULT_CAP = 3;

    private final VectorIndex index;
    private final SymbolIndex symbols;
    private final DistillStore distill;

    public SemanticSearchTool(VectorIndex index, SymbolIndex symbols,
                              DistillStore distill) {
        this.index = index;
        this.symbols = symbols;
        this.distill = distill;
    }

    private record Merged(String key, String path, int line, int endLine, String snippet,
                          double vector, double lexical, double symbol) {

        static String key(String path, int line) {
            return path + "#" + line;
        }

        String source() {
            int channels = (vector > 0 ? 1 : 0) + (lexical > 0 ? 1 : 0) + (symbol > 0 ? 1 : 0);
            if (channels > 1) {
                return "hybrid";
            }
            return vector > 0 ? "vector" : lexical > 0 ? "lexical" : "symbol";
        }

        String location() {
            return endLine > line ? path + ":" + line + "-" + endLine : path + ":" + line;
        }
    }

    @Override
    public String name() {
        return "SemanticSearch";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "语义检索工作区代码/文档：向量 + 字面 + 符号名三路召回按 chunk 混合排序，"
                        + "返回 path:line(-endLine) + 来源(vector/lexical/symbol/hybrid) + snippet。"
                        + "适合按意图找相关实现；已知符号名用 SymbolSearch，精确正则用 Grep。",
                Schemas.props(
                        "query", Schemas.prop("string", "自然语言或关键词查询"),
                        "max_results", Schemas.prop("integer", "返回条数 1~20，默认 8")),
                List.of("query"));
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public long timeoutMs() {
        return 120_000;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object q = args.get("query");
        if (!(q instanceof String query) || query.isBlank()) {
            return ToolResult.fail("缺少参数 query（string）。示例：{\"query\":\"会话持久化如何实现\",\"max_results\":8}");
        }
        int k = Math.max(1, Math.min(20, ReadFileTool.intArg(args, "max_results", 8)));
        Path ws = ctx.workspaceRoot;
        if (!Files.isDirectory(ws)) {
            return ToolResult.fail("工作区不存在：" + ws);
        }
        List<String> notes = new ArrayList<>();
        List<VectorIndex.Hit> vectorHits = List.of();
        String embedder = "none";
        if (index.enabled(ws)) {
            try {
                VectorIndex.Status st = index.refresh(ws);
                embedder = st.embedder();
                if (!st.note().isBlank()) {
                    notes.add(st.note());
                }
                vectorHits = index.search(ws, query, Math.max(k * 2, 16));
                String expanded = expandedQuery(query);
                if (!expanded.isEmpty()) {
                    List<VectorIndex.Hit> more = index.search(ws, expanded, Math.max(k * 2, 16));
                    if (!more.isEmpty()) {
                        List<VectorIndex.Hit> all = new ArrayList<>(vectorHits.size() + more.size());
                        all.addAll(vectorHits);
                        all.addAll(more);
                        vectorHits = all;
                    }
                }
            } catch (Exception e) {
                embedder = "none";
                notes.add("向量召回不可用，已降级纯字面：" + e.getMessage());
            }
        } else {
            notes.add("index.enabled=false，仅字面召回（开启请设用户级 settings 的 index.enabled=true）");
        }
        Map<String, Merged> merged = new LinkedHashMap<>();
        for (VectorIndex.Hit h : vectorHits) {
            double v = Math.max(0, Math.min(1, h.score()));
            String key = Merged.key(h.path(), h.line());
            // 行区间直接取 chunk 元数据（字符预算切块后与嵌入覆盖一致），不再靠 snippet 行数估算
            int endLine = Math.max(h.line(), h.endLine());
            Merged prev = merged.get(key);
            if (prev == null) {
                merged.put(key, new Merged(key, h.path(), h.line(), endLine,
                        snippetOf(h.snippet()), v, 0, 0));
            } else if (v > prev.vector()) {
                merged.put(key, new Merged(key, prev.path(), prev.line(), prev.endLine(),
                        prev.snippet(), v, prev.lexical(), prev.symbol()));
            }
        }
        List<Merged> lexical = lexicalRecall(ws, query);
        for (Merged l : lexical) {
            mergeHit(merged, l);
        }
        List<Merged> symbolHits = symbolRecall(ws, query);
        for (Merged sym : symbolHits) {
            mergeHit(merged, sym);
        }
        Map<String, Double> fused = fuse(merged);
        Map<String, Double> scores = rerank(query, merged, fused, chunkTexts(ws, merged.keySet()));
        List<Merged> ranked = new ArrayList<>(merged.values());
        ranked.sort((a, b) -> {
            int cmp = Double.compare(scores.getOrDefault(b.key(), 0.0), scores.getOrDefault(a.key(), 0.0));
            return cmp != 0 ? cmp : a.key().compareTo(b.key());
        });
        StringBuilder head = new StringBuilder("[SemanticSearch] embedder=").append(embedder)
                .append(" | 向量命中 ").append(vectorHits.size())
                .append(" · 字面命中 ").append(lexical.size())
                .append(" · 符号命中 ").append(symbolHits.size())
                .append(" · 合并 ").append(ranked.size()).append("（chunk 级 RRF 融合 + 本地 rerank）");
        for (String n : notes) {
            head.append('\n').append("[说明] ").append(n);
        }
        /* 会话蒸馏的历史修复经验并进检索结果：同类报错再次出现时先看到上次的解法 */
        String experience = distill.hints(ws, query);
        if (!experience.isBlank()) {
            head.append("\n[历史经验] ").append(experience);
        }
        if (ranked.isEmpty()) {
            return ToolResult.ok(head + "\n[无结果] query=" + query + "。可换关键词、放宽措辞，或用 Grep 做精确正则检索。");
        }
        // 文件级多样性：多路召回叠加后每文件仍限 FILE_RESULT_CAP 条，单文件垄断时让位给其他文件
        List<Merged> diverse = new ArrayList<>();
        Map<String, Integer> perFile = new LinkedHashMap<>();
        for (Merged m : ranked) {
            int c = perFile.getOrDefault(m.path(), 0);
            if (c >= FILE_RESULT_CAP) {
                continue;
            }
            perFile.put(m.path(), c + 1);
            diverse.add(m);
        }
        StringBuilder body = new StringBuilder(head.toString());
        int shown = Math.min(k, diverse.size());
        for (int i = 0; i < shown; i++) {
            Merged m = diverse.get(i);
            body.append('\n').append(i + 1).append(". ").append(m.location())
                    .append(" [").append(m.source()).append("] score=")
                    .append(String.format(Locale.ROOT, "%.2f", scores.getOrDefault(m.key(), 0.0)))
                    .append(" | ").append(m.snippet());
        }
        if (diverse.size() > shown) {
            body.append("\n[合并 ").append(ranked.size()).append(" 条，已显示 ").append(shown)
                    .append(" 条（max_results=").append(k).append("），可调高 max_results（≤20）或收窄 query]");
            return new ToolResult(true, body.toString()).truncated();
        }
        return ToolResult.ok(body.toString());
    }

    /**
     * 字面/符号命中并入：落在某向量 chunk 的行范围内 → 记到该 chunk（hybrid）；
     * 否则按自身 path#行 独立成条，同键取各信道最高分。
     */
    private static void mergeHit(Map<String, Merged> merged, Merged hit) {
        for (Merged m : merged.values()) {
            if (m.vector() > 0 && m.path().equals(hit.path())
                    && hit.line() >= m.line() && hit.line() <= m.endLine()) {
                merged.put(m.key(), new Merged(m.key(), m.path(), m.line(), m.endLine(), m.snippet(),
                        m.vector(), Math.max(m.lexical(), hit.lexical()), Math.max(m.symbol(), hit.symbol())));
                return;
            }
        }
        Merged prev = merged.get(hit.key());
        if (prev == null) {
            merged.put(hit.key(), hit);
        } else {
            merged.put(hit.key(), new Merged(hit.key(), hit.path(), hit.line(), hit.endLine(), hit.snippet(),
                    prev.vector(), Math.max(prev.lexical(), hit.lexical()),
                    Math.max(prev.symbol(), hit.symbol())));
        }
    }

    /** 三路名次融合：各信道内按自身得分降序取 chunk 键，RRF 后归一，再叠加路径偏好。 */
    private static Map<String, Double> fuse(Map<String, Merged> merged) {
        return Fusion.normalize(Fusion.rrf(List.of(
                new Fusion.Channel("vector", VECTOR_WEIGHT, keysByScore(merged, Merged::vector)),
                new Fusion.Channel("lexical", LEXICAL_WEIGHT, keysByScore(merged, Merged::lexical)),
                new Fusion.Channel("symbol", SYMBOL_WEIGHT, keysByScore(merged, Merged::symbol)))));
    }

    private static List<String> keysByScore(Map<String, Merged> in,
                                            ToDoubleFunction<Merged> f) {
        return in.values().stream()
                .filter(m -> f.applyAsDouble(m) > 0)
                .sorted((a, b) -> Double.compare(f.applyAsDouble(b), f.applyAsDouble(a)))
                .map(Merged::key)
                .toList();
    }

    private static double fusedScore(Merged m, Map<String, Double> fused) {
        return fused.getOrDefault(m.key(), 0.0);
    }

    /** 候选 chunk 的完整文本（按 path#line 对齐），供 rerank 做查询词覆盖/短语命中；没有则退回 snippet。 */
    private Map<String, String> chunkTexts(Path ws, Set<String> keys) {
        Map<String, String> out = new HashMap<>();
        for (VectorIndex.Chunk c : index.chunks(ws)) {
            String key = Merged.key(c.path(), c.line());
            if (keys.contains(key)) {
                out.put(key, c.text());
            }
        }
        return out;
    }

    /** 本地特征 rerank：在 RRF 融合名次上叠加查询词覆盖、路径命中、短语、信道一致与符号命中。 */
    private static Map<String, Double> rerank(String query, Map<String, Merged> merged,
                                              Map<String, Double> fused, Map<String, String> texts) {
        Map<String, Double> out = new HashMap<>();
        for (Merged m : merged.values()) {
            String text = texts.getOrDefault(m.key(), m.snippet());
            out.put(m.key(), LocalReranker.score(query, new LocalReranker.Doc(
                    m.path(), text, fusedScore(m, fused), m.vector(), m.lexical(), m.symbol())));
        }
        return out;
    }

    /** 查询改写：分词后用空格拼接做第二次向量检索，缓解自然语言长句与代码词形差异；单 token 不重复检索。 */
    private static String expandedQuery(String query) {
        LinkedHashSet<String> tokens = new LinkedHashSet<>();
        for (String t : LocalTfidfEmbedder.tokenize(query)) {
            if (t.length() >= 2) {
                tokens.add(t);
            }
            if (tokens.size() >= 6) {
                break;
            }
        }
        if (tokens.size() < 2) {
            return "";
        }
        String joined = String.join(" ", tokens);
        return joined.equalsIgnoreCase(query.strip()) ? "" : joined;
    }

    /** 符号召回：query 分词后按名字匹配类型/方法定义，每个定义行独立成条。 */
    private List<Merged> symbolRecall(Path ws, String query) {
        LinkedHashSet<String> terms = new LinkedHashSet<>();
        for (String t : LocalTfidfEmbedder.tokenize(query)) {
            if (t.length() >= 3 && t.chars().anyMatch(c -> c < 0x4E00)) {
                terms.add(t);
            }
            if (terms.size() >= 6) {
                break;
            }
        }
        Map<String, Merged> out = new LinkedHashMap<>();
        for (String term : terms) {
            List<SymbolIndex.Symbol> defs = symbols.find(ws, term, 5);
            for (int i = 0; i < defs.size(); i++) {
                SymbolIndex.Symbol s = defs.get(i);
                double score = Math.max(0.4, 1.0 - i * 0.15);
                String key = Merged.key(s.path(), s.line());
                Merged prev = out.get(key);
                if (prev == null || score > prev.symbol()) {
                    out.put(key, new Merged(key, s.path(), s.line(), s.line(),
                            s.kind() + " " + s.name(), 0, 0, score));
                }
            }
        }
        return new ArrayList<>(out.values());
    }

    private record Raw(String path, int line, String snippet, double raw) {
    }

    private record LineHit(int line, int hits, String text) {
    }

    /**
     * 轻量字面召回：query 分词后做文件名/内容包含匹配，raw 分归一到 [0,1]。
     * 优先用索引内 chunk 文本做内存匹配（避免每次检索全量重读数千文件），打分口径与文件扫描版一致；
     * 索引未就绪/被禁用时回退全量扫描，保证降级路径仍有字面召回。
     */
    private List<Merged> lexicalRecall(Path ws, String query) {
        LinkedHashSet<String> kwSet = new LinkedHashSet<>();
        for (String t : LocalTfidfEmbedder.tokenize(query)) {
            if (t.length() >= 2) {
                kwSet.add(t);
            }
            if (kwSet.size() >= 8) {
                break;
            }
        }
        List<String> kws = kwSet.isEmpty() ? List.of(query.trim().toLowerCase(Locale.ROOT)) : new ArrayList<>(kwSet);
        List<VectorIndex.Chunk> chunks = index.chunks(ws);
        List<Raw> raws = chunks.isEmpty() ? scanRaws(ws, kws) : chunkRaws(chunks, kws);
        double max = 0;
        for (Raw r : raws) {
            max = Math.max(max, r.raw());
        }
        List<Merged> out = new ArrayList<>();
        if (max <= 0) {
            return out;
        }
        for (Raw r : raws) {
            String key = Merged.key(r.path(), r.line());
            out.add(new Merged(key, r.path(), r.line(), r.line(), r.snippet(), 0, r.raw() / max, 0));
        }
        return out;
    }

    /** 内存版：按文件聚合索引 chunk 文本做关键词匹配，行号 = chunk 起始行 + 块内偏移（跳过 [sym] 头）。 */
    private static List<Raw> chunkRaws(List<VectorIndex.Chunk> chunks, List<String> kws) {
        Map<String, List<VectorIndex.Chunk>> byFile = new LinkedHashMap<>();
        for (VectorIndex.Chunk c : chunks) {
            byFile.computeIfAbsent(c.path(), k -> new ArrayList<>()).add(c);
        }
        List<Raw> raws = new ArrayList<>();
        for (Map.Entry<String, List<VectorIndex.Chunk>> e : byFile.entrySet()) {
            String rel = e.getKey();
            String name = rel.replace('\\', '/');
            name = name.substring(name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
            int nameHits = 0;
            for (String kw : kws) {
                if (name.contains(kw)) {
                    nameHits++;
                }
            }
            // 文件级关键词集合 = 各 chunk 命中的并集，与文件扫描版 lower.contains 口径一致
            LinkedHashSet<String> contentKws = new LinkedHashSet<>();
            for (VectorIndex.Chunk c : e.getValue()) {
                String lower = c.text().toLowerCase(Locale.ROOT);
                for (String kw : kws) {
                    if (lower.contains(kw)) {
                        contentKws.add(kw);
                    }
                }
            }
            if (nameHits == 0 && contentKws.isEmpty()) {
                continue;
            }
            double raw = 0.5 * nameHits / kws.size() + 0.5 * contentKws.size() / kws.size();
            List<LineHit> hits = new ArrayList<>();
            for (VectorIndex.Chunk c : e.getValue()) {
                String[] lines = c.text().split("\n", -1);
                int skip = lines.length > 0 && lines[0].startsWith("[sym] ") ? 1 : 0;
                for (int i = skip; i < lines.length; i++) {
                    String ll = lines[i].toLowerCase(Locale.ROOT);
                    int n = 0;
                    for (String kw : contentKws) {
                        if (ll.contains(kw)) {
                            n++;
                        }
                    }
                    if (n > 0) {
                        // chunk 文本经 strip，起始空行被裁掉时行号为近似值（与旧版滑窗同口径）
                        hits.add(new LineHit(c.line() + i - skip, n, lines[i].strip()));
                    }
                }
            }
            hits.sort((a, b) -> Integer.compare(b.hits(), a.hits()));
            if (hits.isEmpty()) {
                VectorIndex.Chunk first = e.getValue().get(0);
                raws.add(new Raw(rel, first.line(), cap(snippetOf(first.text())), raw));
                continue;
            }
            for (int i = 0; i < Math.min(LEXICAL_LINES_PER_FILE, hits.size()); i++) {
                LineHit h = hits.get(i);
                raws.add(new Raw(rel, h.line(), cap(h.text()), raw));
            }
        }
        return raws;
    }

    /** 回退版（索引未就绪/禁用）：全量扫描文件做字面匹配，保持旧行为。 */
    private static List<Raw> scanRaws(Path ws, List<String> kws) {
        List<Raw> raws = new ArrayList<>();
        for (Path f : IndexFiles.collect(ws)) {
            String name = f.getFileName().toString().toLowerCase(Locale.ROOT);
            int nameHits = 0;
            for (String kw : kws) {
                if (name.contains(kw)) {
                    nameHits++;
                }
            }
            String text = IndexFiles.readTextOrNull(f);
            if (text == null) {
                continue;
            }
            String lower = text.toLowerCase(Locale.ROOT);
            List<String> contentKws = new ArrayList<>();
            for (String kw : kws) {
                if (lower.contains(kw)) {
                    contentKws.add(kw);
                }
            }
            if (nameHits == 0 && contentKws.isEmpty()) {
                continue;
            }
            double raw = 0.5 * nameHits / kws.size() + 0.5 * contentKws.size() / kws.size();
            String rel = ws.relativize(f).toString();
            String[] lines = text.split("\n", -1);
            List<LineHit> hits = new ArrayList<>();
            for (int i = 0; i < lines.length; i++) {
                String ll = lines[i].toLowerCase(Locale.ROOT);
                int n = 0;
                for (String kw : contentKws) {
                    if (ll.contains(kw)) {
                        n++;
                    }
                }
                if (n > 0) {
                    hits.add(new LineHit(i + 1, n, lines[i].strip()));
                }
            }
            hits.sort((a, b) -> Integer.compare(b.hits(), a.hits()));
            if (hits.isEmpty()) {
                raws.add(new Raw(rel, 1, cap(lines.length > 0 ? lines[0].strip() : ""), raw));
                continue;
            }
            for (int i = 0; i < Math.min(LEXICAL_LINES_PER_FILE, hits.size()); i++) {
                LineHit h = hits.get(i);
                raws.add(new Raw(rel, h.line(), cap(h.text()), raw));
            }
        }
        return raws;
    }

    /** 保留符号头 + 首行代码：输出携带 Owner.method 上下文与行区间，模型不必整文件重读。 */
    private static String snippetOf(String chunkText) {
        if (chunkText == null || chunkText.isBlank()) {
            return "";
        }
        String sym = "";
        String code = "";
        for (String line : chunkText.split("\n", -1)) {
            if (line.isBlank()) {
                continue;
            }
            if (line.startsWith("[sym] ")) {
                if (sym.isEmpty()) {
                    sym = line.strip();
                }
                continue;
            }
            code = line.strip();
            break;
        }
        if (sym.isEmpty()) {
            return cap(code);
        }
        return cap(code.isEmpty() ? sym : sym + " | " + code);
    }

    private static String cap(String s) {
        return s.length() <= SNIPPET_CAP ? s : s.substring(0, SNIPPET_CAP) + "…";
    }
}