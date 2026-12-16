package com.codeagent.llm;

import com.codeagent.config.AppProps;
import com.codeagent.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 模型能力画像：读取 {home}/model-profile.json（由 ab_bench 按「阶段 × 模型」写回通过率），
 * 能力档路由据此在候选里挑实测通过率更高的模型；样本不足 3 次时退回原有规则。
 * 在线验证结果也会通过 recordOutcome 增量写回同一文件，样本上限 200（超过后减半衰减）。
 */
@Component
public class ModelProfile {

    private static final Logger log = LoggerFactory.getLogger(ModelProfile.class);
    private static final int MIN_SAMPLES = 3;
    private static final int MAX_SAMPLES = 200;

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

    /** 阶段（locate/edit）下该模型的累计样本数；无样本返回 0。 */
    public int samples(String phase, String model) {
        reload();
        Map<String, double[]> byModel = cache.get(phase);
        double[] v = byModel == null ? null : byModel.get(model);
        return v == null ? 0 : (int) v[1];
    }

    /** 在线记录一次阶段结果（验证通过/失败），合并写回画像文件供后续路由使用。 */
    public synchronized void recordOutcome(String phase, String model, boolean pass) {
        if (phase == null || phase.isBlank() || model == null || model.isBlank()) {
            return;
        }
        reload();
        Map<String, Map<String, double[]>> fresh = snapshot();
        Map<String, double[]> byModel = fresh.computeIfAbsent(phase, k -> new ConcurrentHashMap<>());
        double[] v = byModel.computeIfAbsent(model, k -> new double[]{0, 0});
        v[0] += pass ? 1 : 0;
        v[1] += 1;
        if (v[1] >= MAX_SAMPLES) {
            v[0] = Math.round(v[0] / 2d);
            v[1] = Math.round(v[1] / 2d);
        }
        try {
            writeAtomic(fresh);
            cache.clear();
            cache.putAll(fresh);
            loadedMtime = Files.exists(file) ? Files.getLastModifiedTime(file).toMillis() : -1;
        } catch (Exception ex) {
            log.debug("model profile write fail file={} msg={}", file, ex.getMessage());
        }
    }

    private Map<String, Map<String, double[]>> snapshot() {
        Map<String, Map<String, double[]>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, double[]>> e : cache.entrySet()) {
            Map<String, double[]> inner = new LinkedHashMap<>();
            for (Map.Entry<String, double[]> m : e.getValue().entrySet()) {
                inner.put(m.getKey(), new double[]{m.getValue()[0], m.getValue()[1]});
            }
            copy.put(e.getKey(), inner);
        }
        return copy;
    }

    private void writeAtomic(Map<String, Map<String, double[]>> data) throws Exception {
        Map<String, Object> root = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, double[]>> e : data.entrySet()) {
            Map<String, Object> models = new LinkedHashMap<>();
            for (Map.Entry<String, double[]> m : e.getValue().entrySet()) {
                Map<String, Object> stat = new LinkedHashMap<>();
                stat.put("pass", (long) m.getValue()[0]);
                stat.put("n", (long) m.getValue()[1]);
                models.put(m.getKey(), stat);
            }
            root.put(e.getKey(), models);
        }
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, Json.write(root));
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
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
