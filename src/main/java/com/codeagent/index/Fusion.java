package com.codeagent.index;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 多路召回融合：Reciprocal Rank Fusion。只用排名不用分数，避免向量分（0~1）、
 * 字面分与符号分三套量纲直接相加时的尺度偏差。
 */
public final class Fusion {

    /** RRF 常数：越小越强调头部名次；60 是 IR 里的常用默认值。 */
    public static final int K = 60;

    private Fusion() {
    }

    /** 一路召回：名字 + 权重 + 按相关度降序的 id 列表。 */
    public record Channel(String name, double weight, List<String> ids) {

        public Channel {
            ids = ids == null ? List.of() : List.copyOf(ids);
        }
    }

    /** RRF 加权和：score = Σ weight / (K + rank)，rank 从 1 开始，同路重复 id 只计首个名次。 */
    public static Map<String, Double> rrf(List<Channel> channels) {
        Map<String, Double> out = new LinkedHashMap<>();
        if (channels == null) {
            return out;
        }
        for (Channel ch : channels) {
            if (ch == null || ch.ids().isEmpty() || ch.weight() <= 0) {
                continue;
            }
            Set<String> seen = new LinkedHashSet<>();
            int rank = 0;
            for (String id : ch.ids()) {
                if (id == null || !seen.add(id)) {
                    continue;
                }
                rank++;
                out.merge(id, ch.weight() / (K + rank), Double::sum);
            }
        }
        return out;
    }

    /** 按分数降序的 id 列表（分数相同保持首次出现顺序）。 */
    public static List<String> ranked(Map<String, Double> scores) {
        return scores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .map(Map.Entry::getKey)
                .toList();
    }

    /** 归一到 [0,1]：除以最大分；空表或最大分为 0 时返回空。 */
    public static Map<String, Double> normalize(Map<String, Double> scores) {
        Map<String, Double> out = new LinkedHashMap<>();
        double max = 0;
        for (double v : scores.values()) {
            max = Math.max(max, v);
        }
        if (max <= 0) {
            return out;
        }
        for (Map.Entry<String, Double> e : scores.entrySet()) {
            out.put(e.getKey(), e.getValue() / max);
        }
        return out;
    }
}
