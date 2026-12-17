package com.codeagent.index;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * 本地学习型 rerank（零依赖、确定性）：在 RRF 融合分之上叠加可解释的语义/词面特征，
 * 让「名次靠前但词面无关」与「多信道一致 + 查询词覆盖全 + 路径相关」的候选拉开差距。
 * 特征权重通过 scripts/search_bench.py 的 recall@5 / MRR 门禁验证，调参先跑基准再改权重。
 */
public final class LocalReranker {

    /** 融合名次分（RRF 归一）。 */
    public static final double W_FUSED = 0.45;
    /** 查询词覆盖：查询分词在 chunk 文本中的命中比例。 */
    public static final double W_COVERAGE = 0.30;
    /** 路径命中：查询分词出现在相对路径中的比例。 */
    public static final double W_PATH = 0.12;
    /** 整句短语：规范化查询原样出现在文本中。 */
    public static final double W_PHRASE = 0.08;
    /** 信道一致：向量/字面/符号多路同时命中。 */
    public static final double W_CHANNELS = 0.05;
    /** 符号命中分（SymbolIndex 定义检索）。 */
    public static final double W_SYMBOL = 0.05;
    private static final int MAX_TOKENS = 12;

    private LocalReranker() {
    }

    public record Doc(String path, String text, double fused, double vector, double lexical, double symbol) {
    }

    /** 查询分词去重（复用 LocalTfidfEmbedder 的 camelCase/中文 bigram/同义词扩展），最多 12 个。 */
    public static List<String> queryTokens(String query) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (query != null) {
            for (String t : LocalTfidfEmbedder.tokenize(query)) {
                if (t.length() >= 2) {
                    out.add(t);
                }
                if (out.size() >= MAX_TOKENS) {
                    break;
                }
            }
        }
        return new ArrayList<>(out);
    }

    /** 候选最终分：各特征归一到 [0,1] 后加权，再叠加实现代码优先的路径先验。 */
    public static double score(String query, Doc doc) {
        List<String> tokens = queryTokens(query);
        String text = doc.text() == null ? "" : doc.text().toLowerCase(Locale.ROOT);
        String path = doc.path() == null ? "" : doc.path().replace('\\', '/').toLowerCase(Locale.ROOT);
        int hit = 0;
        int pathHit = 0;
        for (String t : tokens) {
            if (text.contains(t)) {
                hit++;
            }
            if (path.contains(t)) {
                pathHit++;
            }
        }
        double coverage = tokens.isEmpty() ? 0 : (double) hit / tokens.size();
        double pathCov = tokens.isEmpty() ? 0 : (double) pathHit / tokens.size();
        String phrase = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        double phraseHit = phrase.length() >= 2 && text.contains(phrase) ? 1.0 : 0.0;
        int channels = (doc.vector() > 0 ? 1 : 0) + (doc.lexical() > 0 ? 1 : 0) + (doc.symbol() > 0 ? 1 : 0);
        double channelAgreement = channels / 3.0;
        double symbol = Math.max(0, Math.min(1, doc.symbol()));
        double fused = Math.max(0, Math.min(1, doc.fused()));
        return W_FUSED * fused + W_COVERAGE * coverage + W_PATH * pathCov + W_PHRASE * phraseHit
                + W_CHANNELS * channelAgreement + W_SYMBOL * symbol + pathBonus(doc.path());
    }

    /** 实现代码优先于测试与文档：检索结果排序的质量先验。 */
    public static double pathBonus(String path) {
        if (path == null) {
            return 0;
        }
        String p = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        if (p.contains("/src/test/") || p.startsWith("test/") || p.endsWith("test.java")
                || p.endsWith("test.ts") || p.endsWith("test.tsx") || p.endsWith("test.js")) {
            return -0.06;
        }
        if (p.startsWith("docs/") || p.contains("/docs/")) {
            return -0.03;
        }
        if (p.contains("/src/main/") || p.startsWith("src/main/")) {
            return 0.06;
        }
        return 0;
    }
}
