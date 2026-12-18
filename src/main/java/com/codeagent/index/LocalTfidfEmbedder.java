package com.codeagent.index;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 零依赖确定性本地兜底：分词 + 256 维 hashing-trick + 语料 IDF 加权 + L2 归一，同输入同输出。 */
public final class LocalTfidfEmbedder implements Embedder {

    public static final int DIM = 256;

    private static final Pattern RUN = Pattern.compile("[A-Za-z0-9_]+|[\\u4E00-\\u9FFF]+");
    private static final double DEFAULT_IDF = Math.log(2.0);

    /** 中英对照：同一概念的双语 token 双向补齐，缓解中文提问检索英文代码/注释的鸿沟。 */
    private static final String[][] GLOSSARY = {
            {"重试", "retry"}, {"会话", "session"}, {"超时", "timeout"}, {"缓存", "cache"},
            {"压缩", "compact"}, {"检索", "search"}, {"索引", "index"}, {"向量", "vector"},
            {"台账", "ledger"}, {"验收", "verify"}, {"编译", "compile"}, {"构建", "build"},
            {"错误", "error"}, {"诊断", "diagnostic"}, {"模型", "model"}, {"路由", "route"},
            {"审批", "approval"}, {"权限", "permission"}, {"配置", "config"}, {"记忆", "memory"},
            {"技能", "skill"}, {"工具", "tool"}, {"上下文", "context"}, {"预算", "budget"},
            {"成本", "cost"}, {"事件", "event"}, {"回滚", "rollback"}, {"快照", "checkpoint"},
            {"测试", "test"}, {"分支", "branch"}, {"子代理", "subagent"}, {"持久化", "persist"},
            {"派发", "dispatch"}, {"并发", "concurrency"}, {"汇总", "summary"}, {"成员", "member"},
            {"终止", "terminate"}, {"启动", "start"},
    };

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

    /** 分词：字母数字下划线串按 camelCase 拆分并小写；中文按字 bigram（单字保留）；末尾补中英同义词。 */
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
        expandGlossary(text, out);
        return out;
    }

    private static void expandGlossary(String text, List<String> out) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String[] pair : GLOSSARY) {
            if (text.contains(pair[0])) {
                out.add(pair[1]);
            }
            if (lower.contains(pair[1])) {
                out.add(pair[0]);
            }
        }
    }
}