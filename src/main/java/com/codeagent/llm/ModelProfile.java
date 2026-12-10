package com.codeagent.llm;

import com.codeagent.config.AppProps;
import com.codeagent.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 模型能力画像：读取 {home}/model-profile.json（由 ab_bench 按「阶段 × 模型」写回通过率），
 * 能力档路由据此在候选里挑实测通过率更高的模型；样本不足 3 次时退回原有规则。
 */
@Component
public class ModelProfile {

    private static final Logger log = LoggerFactory.getLogger(ModelProfile.class);
    private static final int MIN_SAMPLES = 3;

    private final Path file;
    private final Map<String, Map<String, double[]>> cache = new ConcurrentHashMap<>();
    private volatile long loadedMtime = -1;

    public ModelProfile(AppProps props) {
        this.file = Path.of(props.getHome(), "model-profile.json");
    }

    /** 阶段（locate/edit）下该模型的实测通过率；无样本返回 -1。 */
    public double rate(String phase, String model) {
        reload();
        Map<String, double[]> byModel = cache.get(phase);
        if (byModel == null) {
            return -1;
        }
        double[] v = byModel.get(model);
        return v == null || v[1] < MIN_SAMPLES ? -1 : v[0] / v[1];
    }

    @SuppressWarnings("unchecked")
    private void reload() {
        try {
            if (!Files.exists(file)) {
                return;
            }
            long mtime = Files.getLastModifiedTime(file).toMillis();
            if (mtime == loadedMtime) {
                return;
            }
            Object root = Json.read(Files.readString(file));
            if (!(root instanceof Map<?, ?> map)) {
                return;
            }
            Map<String, Map<String, double[]>> fresh = new ConcurrentHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!(e.getValue() instanceof Map<?, ?> models)) {
                    continue;
                }
                Map<String, double[]> byModel = new ConcurrentHashMap<>();
                for (Map.Entry<?, ?> m : models.entrySet()) {
                    if (!(m.getValue() instanceof Map<?, ?> stat)) {
                        continue;
                    }
                    double pass = stat.get("pass") instanceof Number n ? n.doubleValue() : 0;
                    double total = stat.get("n") instanceof Number n ? n.doubleValue() : 0;
                    if (total > 0) {
                        byModel.put(String.valueOf(m.getKey()), new double[]{pass, total});
                    }
                }
                fresh.put(String.valueOf(e.getKey()), byModel);
            }
            cache.clear();
            cache.putAll(fresh);
            loadedMtime = mtime;
        } catch (Exception ex) {
            log.debug("model profile load fail file={} msg={}", file, ex.getMessage());
        }
    }
}
