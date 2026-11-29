package com.codeagent.index;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 零依赖确定性本地兜底：分词 + 256 维 hashing-trick + 语料 IDF 加权 + L2 归一，同输入同输出。 */
public final class LocalTfidfEmbedder implements Embedder {

    public static final int DIM = 256;

    private static final Pattern RUN = Pattern.compile("[A-Za-z0-9_]+|[\\u4E00-\\u9FFF]+");
    private static final double DEFAULT_IDF = Math.log(2.0);

    private volatile Map<String, Double> idf = Map.of();

    @Override
    public String name() {
        return "local-tfidf-256";
    }

    @Override
    public int dim() {
        return DIM;
    }

    /** 用语料重算 IDF（每 chunk 视为一篇文档）；不调用则退化为纯 TF hashing。 */
    public void fit(List<String> corpus) {
        Map<String, Integer> df = new HashMap<>();
        for (String doc : corpus) {
            Set<String> seen = new HashSet<>(tokenize(doc));
            for (String t : seen) {
                df.merge(t, 1, Integer::sum);
            }
        }
        int n = Math.max(1, corpus.size());
        Map<String, Double> m = new HashMap<>();
        df.forEach((t, f) -> m.put(t, Math.log(1.0 + (double) n / (1 + f))));
        idf = Map.copyOf(m);
    }

    @Override
    public float[] embed(String text) {
        Map<String, Integer> tf = new HashMap<>();
        for (String t : tokenize(text)) {
            tf.merge(t, 1, Integer::sum);
        }
        float[] v = new float[DIM];
        Map<String, Double> weights = idf;
        for (Map.Entry<String, Integer> e : tf.entrySet()) {
            double w = e.getValue() * weights.getOrDefault(e.getKey(), DEFAULT_IDF);
            int h = e.getKey().hashCode();
            int idx = Math.floorMod(h, DIM);
            float sign = ((h >>> 16) & 1) == 0 ? 1f : -1f;
            v[idx] += (float) (w * sign);
        }
        double norm = 0;
        for (float x : v) {
            norm += (double) x * x;
        }
        norm = Math.sqrt(norm);
        if (norm > 0) {
            for (int i = 0; i < DIM; i++) {
                v[i] /= (float) norm;
            }
        }
        return v;
    }

    /** 分词：字母数字下划线串按 camelCase 拆分并小写；中文按字 bigram（单字保留）。 */
    public static List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return out;
        }
        Matcher m = RUN.matcher(text);
        while (m.find()) {
            String run = m.group();
            char c0 = run.charAt(0);
            if (c0 >= '\u4E00' && c0 <= '\u9FFF') {
                if (run.length() == 1) {
                    out.add(run);
                } else {
                    for (int i = 0; i + 2 <= run.length(); i++) {
                        out.add(run.substring(i, i + 2));
                    }
                }
                continue;
            }
            String spaced = run.replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                    .replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2");
            String[] parts = spaced.split("[_\\s]+");
            int added = 0;
            for (String part : parts) {
                if (part.length() >= 2) {
                    out.add(part.toLowerCase());
                    added++;
                }
            }
            String whole = run.replace("_", "").toLowerCase();
            if (added > 1 && whole.length() >= 2) {
                out.add(whole);
            }
        }
        return out;
    }
}