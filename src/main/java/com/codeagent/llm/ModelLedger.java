package com.codeagent.llm;

import com.codeagent.config.AppProps;
import com.codeagent.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 跨会话模型成本台账（{home}/model-ledger.jsonl）：按「模型 × 调用类型」滚动统计
 * 均次成本（CNY 口径），供路由在单会话样本不足时参考历史实测；
 * 默认窗口 30 天、最多 50 条样本，可通过 codeagent.model-ledger-window-days / model-ledger-enabled 调整或一键重置。
 */
@Component
public class ModelLedger {

    private static final Logger log = LoggerFactory.getLogger(ModelLedger.class);

    private final Path file;
    private final int windowDays;
    private final int maxSamples;
    private final boolean enabled;

    public ModelLedger(AppProps props) {
        this.file = Path.of(props.getHome(), "model-ledger.jsonl");
        this.windowDays = Math.max(1, props.getModelLedgerWindowDays());
        this.maxSamples = Math.max(5, props.getModelLedgerMaxSamples());
        this.enabled = props.isModelLedgerEnabled();
    }

    public Path file() {
        return file;
    }

    public boolean enabled() {
        return enabled;
    }

    /** 追加一条调用记录；costCny 为折算后的 CNY 金额。写盘失败只记 debug，不影响主流程。 */
    public synchronized void record(String model, String kind, double costCny, int promptTokens,
                                    int completionTokens, int cacheHitTokens, int cacheMissTokens) {
        if (!enabled || model == null || model.isBlank()) {
            return;
        }
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("ts", Instant.now().toString());
            entry.put("model", model);
            entry.put("kind", kind);
            entry.put("cost_cny", Math.round(costCny * 1_000_000d) / 1_000_000d);
            entry.put("prompt_tokens", promptTokens);
            entry.put("completion_tokens", completionTokens);
            entry.put("cache_hit_tokens", cacheHitTokens);
            entry.put("cache_miss_tokens", cacheMissTokens);
            Files.writeString(file, Json.write(entry) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ex) {
            log.debug("model ledger append fail file={} msg={}", file, ex.getMessage());
        }
    }

    /** 最近 windowDays 天内该模型该类型调用的均次成本（最近 maxSamples 条）；无样本返回 null。 */
    public Double avgCostPerCall(String model, String kind) {
        if (!enabled || !Files.exists(file)) {
            return null;
        }
        long cutoff = Instant.now().minusSeconds(windowDays * 86400L).toEpochMilli();
        Deque<Double> recent = new ArrayDeque<>();
        try {
            for (String line : Files.readAllLines(file)) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                Object parsed = Json.read(line);
                if (!(parsed instanceof Map<?, ?> m) || !model.equals(m.get("model"))
                        || (kind != null && !kind.equals(m.get("kind")))) {
                    continue;
                }
                if (!(m.get("cost_cny") instanceof Number c)) {
                    continue;
                }
                long ts = Instant.now().toEpochMilli();
                if (m.get("ts") instanceof String iso) {
                    try {
                        ts = Instant.parse(iso).toEpochMilli();
                    } catch (Exception ignored) {
                        // 兼容手工编辑的坏时间戳：按当前时间计入
                    }
                }
                if (ts < cutoff) {
                    continue;
                }
                recent.addLast(c.doubleValue());
                if (recent.size() > maxSamples) {
                    recent.removeFirst();
                }
            }
        } catch (Exception ex) {
            log.debug("model ledger read fail file={} msg={}", file, ex.getMessage());
            return null;
        }
        if (recent.isEmpty()) {
            return null;
        }
        double sum = 0;
        for (double v : recent) {
            sum += v;
        }
        return Math.round(sum / recent.size() * 1_000_000d) / 1_000_000d;
    }

    /** 清空历史台账（诊断/重置用）。 */
    public synchronized void reset() {
        try {
            Files.deleteIfExists(file);
        } catch (Exception ex) {
            log.debug("model ledger reset fail file={} msg={}", file, ex.getMessage());
        }
    }
}
