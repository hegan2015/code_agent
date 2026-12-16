package com.codeagent.agent;

import com.codeagent.config.AppProps;
import com.codeagent.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 跨轮次/跨会话失败模式记忆（{home}/failure-patterns.jsonl）：
 * 按失败签名（工具|文件|归一化错误）记住近 N 天是否出现过、上次的命令与摘要，
 * 再次遇到时由宿主注入提示，提示模型参考上次修法而不是重复无效尝试。
 */
@Component
public class FailureMemory {

    private static final Logger log = LoggerFactory.getLogger(FailureMemory.class);
    private static final int SUMMARY_CAP = 200;

    private final Path file;
    private final int windowDays;
    private final boolean enabled;

    public FailureMemory(AppProps props) {
        this.file = Path.of(props.getHome(), "failure-patterns.jsonl");
        this.windowDays = Math.max(1, props.getFailureMemoryWindowDays());
        this.enabled = props.isFailureMemoryEnabled();
    }

    public record Advice(String signature, int priorCount, int totalCount, String lastCommand,
                         String lastSummary, String lastKind) {
    }

    public Path file() {
        return file;
    }

    public boolean enabled() {
        return enabled;
    }

    /**
     * 查同类失败历史并追加本次记录；返回历史命中（priorCount 为本次之前窗口内次数）。
     * 禁用或参数缺失返回 null；读写失败只记 debug，不影响主流程。
     */
    public synchronized Advice recordAndLookup(String workspace, String command, String signature,
                                               String kind, String summary) {
        if (!enabled || signature == null || signature.isBlank()) {
            return null;
        }
        String cmd = cap(command, 300);
        String sum = cap(summary, SUMMARY_CAP);
        int prior = 0;
        String lastCommand = null;
        String lastSummary = null;
        String lastKind = null;
        long cutoff = Instant.now().minusSeconds(windowDays * 86400L).toEpochMilli();
        if (Files.exists(file)) {
            try {
                for (String line : Files.readAllLines(file)) {
                    if (line == null || line.isBlank()) {
                        continue;
                    }
                    Object parsed = Json.read(line);
                    if (!(parsed instanceof Map<?, ?> m) || !signature.equals(m.get("signature"))) {
                        continue;
                    }
                    long ts = Instant.now().toEpochMilli();
                    if (m.get("ts") instanceof String iso) {
                        try {
                            ts = Instant.parse(iso).toEpochMilli();
                        } catch (Exception ignored) {
                            // 坏时间戳按当前时间计入，与 ModelLedger 口径一致
                        }
                    }
                    if (ts < cutoff) {
                        continue;
                    }
                    prior++;
                    if (m.get("command") instanceof String c) {
                        lastCommand = c;
                    }
                    if (m.get("summary") instanceof String s) {
                        lastSummary = s;
                    }
                    if (m.get("kind") instanceof String k) {
                        lastKind = k;
                    }
                }
            } catch (Exception ex) {
                log.debug("failure memory read fail file={} msg={}", file, ex.getMessage());
            }
        }
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("ts", Instant.now().toString());
            entry.put("workspace", workspace == null ? "" : workspace);
            entry.put("command", cmd);
            entry.put("signature", signature);
            entry.put("kind", kind == null ? "" : kind);
            entry.put("summary", sum);
            Files.writeString(file, Json.write(entry) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ex) {
            log.debug("failure memory append fail file={} msg={}", file, ex.getMessage());
        }
        return new Advice(signature, prior, prior + 1, lastCommand, lastSummary, lastKind);
    }

    public synchronized void reset() {
        try {
            Files.deleteIfExists(file);
        } catch (Exception ex) {
            log.debug("failure memory reset fail file={} msg={}", file, ex.getMessage());
        }
    }

    private static String cap(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > max ? t.substring(0, max) + "…" : t;
    }
}
