package com.codeagent.llm;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 模型健康度滑窗：按模型记录最近 20 次调用成败，失败占比过半且样本足够时进入 60 秒冷却，
 * 路由候选阶段把它们剔掉。冷却到期自动恢复，避免一次抖动永久拉黑。
 */
@Component
public class ModelHealth {

    private static final int WINDOW = 20;
    private static final int MIN_SAMPLES = 6;
    private static final long COOLDOWN_MS = 60_000;

    private final Map<String, Deque<Boolean>> calls = new ConcurrentHashMap<>();
    private final Map<String, Long> cooldownUntil = new ConcurrentHashMap<>();

    public void record(String model, boolean ok) {
        if (model == null || model.isBlank()) {
            return;
        }
        Deque<Boolean> d = calls.computeIfAbsent(model, k -> new ArrayDeque<>());
        synchronized (d) {
            d.addLast(ok);
            while (d.size() > WINDOW) {
                d.removeFirst();
            }
            if (ok) {
                cooldownUntil.remove(model);
                return;
            }
            int n = d.size();
            int fail = 0;
            for (Boolean b : d) {
                if (Boolean.FALSE.equals(b)) {
                    fail++;
                }
            }
            if (n >= MIN_SAMPLES && fail * 2 >= n) {
                cooldownUntil.put(model, System.currentTimeMillis() + COOLDOWN_MS);
            }
        }
    }

    /** 确定性拒绝（欠费/鉴权/模型名错）不会自行恢复：立即冷却，避免每轮都先撞一次。 */
    public void reject(String model) {
        if (model == null || model.isBlank()) {
            return;
        }
        cooldownUntil.put(model, System.currentTimeMillis() + COOLDOWN_MS);
    }

    public boolean healthy(String model) {
        Long until = cooldownUntil.get(model);
        return until == null || until <= System.currentTimeMillis();
    }
}
