package com.codeagent.tool.builtin;

import com.codeagent.index.IndexFiles;
import com.codeagent.index.LocalTfidfEmbedder;
import com.codeagent.index.VectorIndex;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 语义检索：向量召回 + 轻量字面召回混合排序；索引不可用时降级纯字面并标注，不抛裸栈。 */
@Component
public class SemanticSearchTool implements Tool {

    private static final double VECTOR_WEIGHT = 0.6;
    private static final double LEXICAL_WEIGHT = 0.4;
    private static final int SNIPPET_CAP = 160;

    private final VectorIndex index;

    public SemanticSearchTool(VectorIndex index) {
        this.index = index;
    }

    private record Merged(String path, int line, String snippet, double vector, double lexical) {

        double score() {
            return VECTOR_WEIGHT * vector + LEXICAL_WEIGHT * lexical;
        }

        String source() {
            return vector > 0 && lexical > 0 ? "hybrid" : vector > 0 ? "vector" : "lexical";
        }
    }

    @Override
    public String name() {
        return "SemanticSearch";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "语义检索工作区代码/文档：向量召回与字面召回混合排序，返回 path:line + 来源(vector/lexical/hybrid) + snippet。"
                        + "适合按意图找相关实现；精确正则请用 Grep。",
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
            } catch (Exception e) {
                embedder = "none";
                notes.add("向量召回不可用，已降级纯字面：" + e.getMessage());
            }
        } else {
            notes.add("index.enabled=false，仅字面召回（开启请设用户级 settings 的 index.enabled=true）");
        }
        Map<String, Merged> merged = new LinkedHashMap<>();
        for (VectorIndex.Hit h : vectorHits) {
            Merged prev = merged.get(h.path());
            double v = Math.max(0, Math.min(1, h.score()));
            if (prev == null || v > prev.vector()) {
                merged.put(h.path(), new Merged(h.path(), h.line(), firstLine(h.snippet()), v,
                        prev == null ? 0 : prev.lexical()));
            }
        }
        Map<String, Merged> lexical = lexicalRecall(ws, query);
        for (Merged l : lexical.values()) {
            Merged prev = merged.get(l.path());
            if (prev == null) {
                merged.put(l.path(), l);
            } else {
                merged.put(l.path(), new Merged(prev.path(), prev.line(), prev.snippet(), prev.vector(), l.lexical()));
            }
        }
        List<Merged> ranked = new ArrayList<>(merged.values());
        ranked.sort((a, b) -> Double.compare(b.score(), a.score()));
        StringBuilder head = new StringBuilder("[SemanticSearch] embedder=").append(embedder)
                .append(" | 向量命中 ").append(vectorHits.size())
                .append(" · 字面命中 ").append(lexical.size())
                .append(" · 合并 ").append(ranked.size());
        for (String n : notes) {
            head.append('\n').append("[说明] ").append(n);
        }
        if (ranked.isEmpty()) {
            return ToolResult.ok(head + "\n[无结果] query=" + query + "。可换关键词、放宽措辞，或用 Grep 做精确正则检索。");
        }
        StringBuilder body = new StringBuilder(head.toString());
        int shown = Math.min(k, ranked.size());
        for (int i = 0; i < shown; i++) {
            Merged m = ranked.get(i);
            body.append('\n').append(i + 1).append(". ").append(m.path()).append(':').append(m.line())
                    .append(" [").append(m.source()).append("] score=")
                    .append(String.format(Locale.ROOT, "%.2f", m.score()))
                    .append(" | ").append(m.snippet());
        }
        if (ranked.size() > shown) {
            body.append("\n[合并 ").append(ranked.size()).append(" 条，已显示 ").append(shown)
                    .append(" 条（max_results=").append(k).append("），可调高 max_results（≤20）或收窄 query]");
            return new ToolResult(true, body.toString()).truncated();
        }
        return ToolResult.ok(body.toString());
    }

    /** 轻量字面召回：query 分词后做文件名/内容包含匹配，raw 分归一到 [0,1]。 */
    private Map<String, Merged> lexicalRecall(Path ws, String query) {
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
        record Raw(String path, int line, String snippet, double raw) {
        }
        List<Raw> raws = new ArrayList<>();
        double max = 0;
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
            int bestLine = 1;
            int bestHits = 0;
            String bestSnippet = "";
            String[] lines = text.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                String ll = lines[i].toLowerCase(Locale.ROOT);
                int hits = 0;
                for (String kw : contentKws) {
                    if (ll.contains(kw)) {
                        hits++;
                    }
                }
                if (hits > bestHits) {
                    bestHits = hits;
                    bestLine = i + 1;
                    bestSnippet = lines[i].strip();
                }
            }
            if (bestSnippet.isEmpty() && lines.length > 0) {
                bestSnippet = lines[0].strip();
            }
            double raw = 0.5 * nameHits / kws.size() + 0.5 * contentKws.size() / kws.size();
            max = Math.max(max, raw);
            raws.add(new Raw(ws.relativize(f).toString(), bestLine, cap(bestSnippet), raw));
        }
        Map<String, Merged> out = new LinkedHashMap<>();
        if (max <= 0) {
            return out;
        }
        for (Raw r : raws) {
            out.put(r.path(), new Merged(r.path(), r.line(), r.snippet(), 0, r.raw() / max));
        }
        return out;
    }

    private static String firstLine(String snippet) {
        if (snippet == null || snippet.isBlank()) {
            return "";
        }
        for (String line : snippet.split("\n", -1)) {
            if (!line.isBlank()) {
                return cap(line.strip());
            }
        }
        return "";
    }

    private static String cap(String s) {
        return s.length() <= SNIPPET_CAP ? s : s.substring(0, SNIPPET_CAP) + "…";
    }
}