package com.codeagent.llm;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 模型健康度滑窗：按模型记录最近 20 次调用成败，失败占比过半且样本足够时进入 60 秒冷却，
 * 路由候选阶段把它们剔掉。冷却到期自动恢复，避免一次抖动永久拉黑。
 * <p>
 * P2-9：在原有 API 之上新增按错误类型分级冷却（rate_limit 短退避 / server 中冷却 / auth 长冷却）、
 * 自定义冷却时长与原因、手动清除入口、诊断快照 status()；失败滑窗数据跨轮保留，不因一次成功清空，
 * 首次失败仅记录 first_failure_at 供诊断参考，不改变 healthy() 只看冷却的语义。
 */
@Component
public class ModelHealth {

    private static final int WINDOW = 20;
    private static final int MIN_SAMPLES = 6;
    private static final long COOLDOWN_MS = 60_000;
    /** 限流（429）短退避。 */
    private static final long RATE_LIMIT_COOLDOWN_MS = 15_000;
    /** 服务端错误（5xx/超时/不可用）中冷却。 */
    private static final long SERVER_COOLDOWN_MS = 60_000;
    /** 鉴权/欠费/模型名错等确定性拒绝长冷却，避免每轮都先撞一次。 */
    private static final long AUTH_COOLDOWN_MS = 600_000;

    /** 每模型状态：所有读写都在 synchronized(state) 内进行，healthy() 只读 volatile 冷却时间。 */
    private static final class State {
        final Deque<Boolean> calls = new ArrayDeque<>();
        volatile long cooldownUntil = 0;
        String lastErrorKind;
        String lastReason;
        long firstFailureAt;
        long lastFailureAt;
    }

    private final Map<String, State> states = new ConcurrentHashMap<>();

    public void record(String model, boolean ok) {
        if (model == null || model.isBlank()) {
            return;
        }
        State st = states.computeIfAbsent(model, k -> new State());
        synchronized (st) {
            appendCall(st, ok);
            if (ok) {
                // 现有语义：成功只清冷却，不清滑窗（失败惩罚跨轮保留）
                st.cooldownUntil = 0;
                return;
            }
            long now = System.currentTimeMillis();
            st.lastErrorKind = "unknown";
            st.lastReason = "record(false)";
            if (st.firstFailureAt == 0) {
                st.firstFailureAt = now;
            }
            st.lastFailureAt = now;
            int n = st.calls.size();
            int fail = 0;
            for (Boolean b : st.calls) {
                if (Boolean.FALSE.equals(b)) {
                    fail++;
                }
            }
            if (n >= MIN_SAMPLES && fail * 2 >= n) {
                // 不缩短已有的更长冷却（例如 auth 的 600s）
                st.cooldownUntil = Math.max(st.cooldownUntil, now + COOLDOWN_MS);
            }
        }
    }

    /**
     * 按错误类型分级冷却：rate_limit（429/限流）15s；server（5xx/超时/不可用）60s；
     * auth（鉴权/欠费/模型名错/确定性拒绝）600s；其他/未知 60s。
     * 同时把本次失败计入滑窗并记录最近失败类型与原因（首次失败也记录 first_failure_at）。
     */
    public void recordFailure(String model, String kind) {
        if (model == null || model.isBlank()) {
            return;
        }
        String k = normalizeKind(kind);
        long cooldown = cooldownFor(k);
        State st = states.computeIfAbsent(model, x -> new State());
        synchronized (st) {
            long now = System.currentTimeMillis();
            appendCall(st, false);
            st.lastErrorKind = k;
            st.lastReason = defaultReason(k);
            if (st.firstFailureAt == 0) {
                st.firstFailureAt = now;
            }
            st.lastFailureAt = now;
            st.cooldownUntil = Math.max(st.cooldownUntil, now + cooldown);
        }
    }

    /** 确定性拒绝（欠费/鉴权/模型名错）不会自行恢复：立即冷却，避免每轮都先撞一次。 */
    public void reject(String model) {
        reject(model, COOLDOWN_MS, "reject");
    }

    /** 自定义冷却时长并记录原因；不缩短已有的更长冷却。 */
    public void reject(String model, long cooldownMs, String reason) {
        if (model == null || model.isBlank()) {
            return;
        }
        long ms = Math.max(0, cooldownMs);
        State st = states.computeIfAbsent(model, x -> new State());
        synchronized (st) {
            long now = System.currentTimeMillis();
            st.cooldownUntil = Math.max(st.cooldownUntil, now + ms);
            st.lastErrorKind = "reject";
            st.lastReason = reason == null || reason.isBlank() ? "reject" : reason;
        }
    }

    /** 手动清除入口：清空冷却与滑窗失败计数、失败记忆（冷却过长时由上层/用户调用）。 */
    public void clear(String model) {
        if (model == null || model.isBlank()) {
            return;
        }
        State st = states.remove(model);
        if (st == null) {
            return;
        }
        synchronized (st) {
            st.calls.clear();
            st.cooldownUntil = 0;
            st.lastErrorKind = null;
            st.lastReason = null;
            st.firstFailureAt = 0;
            st.lastFailureAt = 0;
        }
    }

    /** 只判断冷却是否到期（过期自动恢复）；首次失败不改变 healthy 语义。 */
    public boolean healthy(String model) {
        if (model == null) {
            return true;
        }
        State st = states.get(model);
        if (st == null) {
            return true;
        }
        return st.cooldownUntil <= System.currentTimeMillis();
    }

    /**
     * 诊断快照：按模型列出 cooldown_remaining_ms、recent_failures/window、last_error_kind、
     * last_reason、first_failure_at 等。只读、不抛异常；无记录时返回空 Map。
     */
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            List<String> models = new ArrayList<>(states.keySet());
            Collections.sort(models);
            long now = System.currentTimeMillis();
            for (String model : models) {
                State st = states.get(model);
                if (st == null) {
                    continue;
                }
                long until;
                int recent;
                int fail = 0;
                String kind;
                String reason;
                long firstAt;
                long lastAt;
                synchronized (st) {
                    until = st.cooldownUntil;
                    recent = st.calls.size();
                    for (Boolean b : st.calls) {
                        if (Boolean.FALSE.equals(b)) {
                            fail++;
                        }
                    }
                    kind = st.lastErrorKind;
                    reason = st.lastReason;
                    firstAt = st.firstFailureAt;
                    lastAt = st.lastFailureAt;
                }
                long remaining = until > now ? until - now : 0;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("healthy", remaining <= 0);
                m.put("cooldown_remaining_ms", remaining);
                m.put("cooldown_until", remaining > 0 ? until : 0L);
                m.put("recent_failures", fail);
                m.put("recent_calls", recent);
                m.put("window", WINDOW);
                m.put("failure_ratio", recent == 0 ? 0.0 : (double) fail / recent);
                m.put("last_error_kind", kind == null ? "" : kind);
                m.put("last_reason", reason == null ? "" : reason);
                m.put("first_failure_at", firstAt);
                m.put("last_failure_at", lastAt);
                out.put(model, m);
            }
        } catch (Exception ignored) {
            // 诊断快照只读且绝不抛异常
        }
        return out;
    }

    /** 调用方需持有 st 的锁。 */
    private static void appendCall(State st, boolean ok) {
        st.calls.addLast(ok);
        while (st.calls.size() > WINDOW) {
            st.calls.removeFirst();
        }
    }

    /** 归一到四类错误：rate_limit / server / auth / unknown。 */
    static String normalizeKind(String kind) {
        if (kind == null) {
            return "unknown";
        }
        String k = kind.trim().toLowerCase(Locale.ROOT);
        if (k.isEmpty()) {
            return "unknown";
        }
        switch (k) {
            case "rate_limit", "rate-limit", "ratelimit", "rate_limited", "429":
                return "rate_limit";
            case "server", "5xx", "server_error", "timeout", "unavailable", "overload":
                return "server";
            case "auth", "401", "403", "quota", "billing", "invalid_model", "model_not_found",
                    "reject", "deterministic":
                return "auth";
            default:
                return "unknown";
        }
    }

    private static long cooldownFor(String kind) {
        switch (kind) {
            case "rate_limit":
                return RATE_LIMIT_COOLDOWN_MS;
            case "server":
                return SERVER_COOLDOWN_MS;
            case "auth":
                return AUTH_COOLDOWN_MS;
            default:
                return COOLDOWN_MS;
        }
    }

    private static String defaultReason(String kind) {
        switch (kind) {
            case "rate_limit":
                return "限流/429，短退避";
            case "server":
                return "服务端错误/超时/不可用";
            case "auth":
                return "确定性拒绝（鉴权/欠费/模型名错误）";
            default:
                return "未知失败";
        }
    }
}
