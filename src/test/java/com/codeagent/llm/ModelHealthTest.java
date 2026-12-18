package com.codeagent.llm;

import java.time.Duration;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-9：分级冷却、失败记忆、手动清除与诊断快照；同时锁住旧 API 的兼容行为。 */
class ModelHealthTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> entry(ModelHealth h, String model) {
        Object o = h.status().get(model);
        assertNotNull(o, "status 应包含模型 " + model);
        return (Map<String, Object>) o;
    }

    private static long remaining(ModelHealth h, String model) {
        return ((Number) entry(h, model).get("cooldown_remaining_ms")).longValue();
    }

    // ==================== 旧 API 兼容 ====================

    @Test
    void legacyRecordWindowTriggers60sCooldown() {
        ModelHealth h = new ModelHealth();
        for (int i = 0; i < 5; i++) {
            h.record("m", false);
            assertTrue(h.healthy("m"), "样本不足 6 次不冷却");
        }
        h.record("m", false);
        assertFalse(h.healthy("m"), "6 次全失败且失败过半 → 冷却");
        long r = remaining(h, "m");
        assertTrue(r > 50_000 && r <= 60_000, "旧 API 冷却应为 60s，实际 " + r);
        assertEquals(20, entry(h, "m").get("window"));
        assertEquals(6, entry(h, "m").get("recent_failures"));
    }

    @Test
    void legacyRecordOkClearsCooldownButKeepsWindow() {
        ModelHealth h = new ModelHealth();
        for (int i = 0; i < 6; i++) {
            h.record("m", false);
        }
        assertFalse(h.healthy("m"));
        h.record("m", true);
        assertTrue(h.healthy("m"), "成功清冷却");
        // 滑窗保留：再失败一次，窗口 7 样本 6 失败 → 再次触发冷却
        h.record("m", false);
        assertFalse(h.healthy("m"), "ok 不清空滑窗，失败惩罚跨轮保留");
        assertEquals(8, entry(h, "m").get("recent_calls"), "ok 不清空滑窗样本（6 失败 + 1 成功 + 1 失败）");
    }

    @Test
    void legacyRejectIs60s() {
        ModelHealth h = new ModelHealth();
        assertTrue(h.healthy("unknown-model"));
        h.reject("m");
        assertFalse(h.healthy("m"));
        long r = remaining(h, "m");
        assertTrue(r > 50_000 && r <= 60_000, "reject 默认 60s，实际 " + r);
    }

    @Test
    void legacyRecordIgnoresBlankModel() {
        ModelHealth h = new ModelHealth();
        h.record(null, false);
        h.record("  ", false);
        h.reject(null);
        assertTrue(h.healthy("any"));
        assertTrue(h.status().isEmpty());
    }

    // ==================== 分级冷却 ====================

    @Test
    void rateLimitCooldownIs15s() {
        ModelHealth h = new ModelHealth();
        h.recordFailure("m", "rate_limit");
        assertFalse(h.healthy("m"));
        long r = remaining(h, "m");
        assertTrue(r > 5_000 && r <= 15_000, "rate_limit 应短退避 15s，实际 " + r);
        Map<String, Object> e = entry(h, "m");
        assertEquals("rate_limit", e.get("last_error_kind"));
        assertFalse(String.valueOf(e.get("last_reason")).isBlank(), "应记录原因");
        assertEquals(1, e.get("recent_failures"));
        assertEquals(1, e.get("recent_calls"));
    }

    @Test
    void serverCooldownIs60s() {
        ModelHealth h = new ModelHealth();
        h.recordFailure("m", "server");
        assertFalse(h.healthy("m"));
        long r = remaining(h, "m");
        assertTrue(r > 50_000 && r <= 60_000, "server 应 60s，实际 " + r);
        assertEquals("server", entry(h, "m").get("last_error_kind"));
    }

    @Test
    void authCooldownIs600s() {
        ModelHealth h = new ModelHealth();
        h.recordFailure("m", "auth");
        assertFalse(h.healthy("m"));
        long r = remaining(h, "m");
        assertTrue(r > 590_000 && r <= 600_000, "auth 应长冷却 600s，实际 " + r);
        assertEquals("auth", entry(h, "m").get("last_error_kind"));
    }

    @Test
    void unknownKindFallsBackTo60s() {
        ModelHealth h = new ModelHealth();
        h.recordFailure("m", "something-weird");
        long r = remaining(h, "m");
        assertTrue(r > 50_000 && r <= 60_000, "未知类型按 60s，实际 " + r);
        assertEquals("unknown", entry(h, "m").get("last_error_kind"));
    }

    @Test
    void recordFailureCountsIntoSlidingWindow() {
        ModelHealth h = new ModelHealth();
        for (int i = 0; i < 8; i++) {
            h.recordFailure("m", "rate_limit");
        }
        Map<String, Object> e = entry(h, "m");
        assertEquals(8, e.get("recent_calls"));
        assertEquals(8, e.get("recent_failures"));
    }

    @Test
    void rateLimitDoesNotShortenLongerAuthCooldown() {
        ModelHealth h = new ModelHealth();
        h.recordFailure("m", "auth");
        h.recordFailure("m", "rate_limit");
        long r = remaining(h, "m");
        assertTrue(r > 590_000, "短退避不得覆盖已有长冷却，实际 " + r);
    }

    // ==================== 自定义 reject / 过期 / clear ====================

    @Test
    void customRejectCooldownAndReason() {
        ModelHealth h = new ModelHealth();
        h.reject("m", 500, "余额不足");
        assertFalse(h.healthy("m"));
        long r = remaining(h, "m");
        assertTrue(r > 0 && r <= 500, "自定义冷却应约 500ms，实际 " + r);
        assertEquals("余额不足", entry(h, "m").get("last_reason"));
    }

    @Test
    void cooldownExpiresAutomatically() {
        ModelHealth h = new ModelHealth();
        h.reject("m", 60, "短暂冷却");
        assertFalse(h.healthy("m"));
        Awaitility.await().atMost(Duration.ofSeconds(2))
                .pollInterval(Duration.ofMillis(20))
                .until(() -> h.healthy("m"));
        assertTrue(h.healthy("m"), "冷却过期自动恢复");
        assertEquals(0L, remaining(h, "m"));
        assertEquals(Boolean.TRUE, entry(h, "m").get("healthy"));
    }

    @Test
    void clearRemovesCooldownAndWindowMemory() {
        ModelHealth h = new ModelHealth();
        for (int i = 0; i < 6; i++) {
            h.record("m", false);
        }
        h.recordFailure("m", "auth");
        assertFalse(h.healthy("m"));
        h.clear("m");
        assertTrue(h.healthy("m"), "clear 后立即恢复健康");
        assertFalse(h.status().containsKey("m"), "clear 清空该模型的滑窗与失败记忆");
        // clear 后可重新开始计数：不足 6 个失败样本不触发旧 API 冷却
        for (int i = 0; i < 5; i++) {
            h.record("m", false);
        }
        assertTrue(h.healthy("m"));
        assertEquals(5, entry(h, "m").get("recent_calls"));
    }

    @Test
    void clearUnknownModelIsNoop() {
        ModelHealth h = new ModelHealth();
        h.clear("nope");
        h.clear(null);
        assertTrue(h.status().isEmpty());
    }

    // ==================== 首次失败记忆 ====================

    @Test
    void firstFailureRecordedButDoesNotChangeHealthySemantics() {
        ModelHealth h = new ModelHealth();
        h.record("m", false);
        assertTrue(h.healthy("m"), "首次失败仍 healthy（未达滑窗阈值）");
        Map<String, Object> e = entry(h, "m");
        assertTrue(((Number) e.get("first_failure_at")).longValue() > 0, "首次失败时间可见");
        assertTrue(((Number) e.get("last_failure_at")).longValue() > 0);
        assertEquals(1, e.get("recent_failures"));
        assertEquals(20, e.get("window"));
    }

    @Test
    void firstFailureTimestampPersistsAcrossOk() {
        ModelHealth h = new ModelHealth();
        h.record("m", false);
        long first = ((Number) entry(h, "m").get("first_failure_at")).longValue();
        h.record("m", true);
        assertEquals(first, ((Number) entry(h, "m").get("first_failure_at")).longValue(),
                "首次失败时间跨成功保留，供上层参考降权");
        assertEquals(2, entry(h, "m").get("recent_calls"), "成功不清空滑窗样本");
    }

    // ==================== status / 线程安全 ====================

    @Test
    void statusIsReadOnlySnapshotWithExpectedFields() {
        ModelHealth h = new ModelHealth();
        h.recordFailure("b-model", "server");
        h.recordFailure("a-model", "rate_limit");
        Map<String, Object> st = h.status();
        assertEquals(2, st.size());
        assertTrue(st.containsKey("a-model") && st.containsKey("b-model"));
        Map<String, Object> e = entry(h, "b-model");
        for (String key : List.of("healthy", "cooldown_remaining_ms", "last_error_kind",
                "last_reason", "recent_failures", "recent_calls", "window", "first_failure_at")) {
            assertTrue(e.containsKey(key), "status 缺少字段 " + key);
        }
        // 快照只读：修改返回的 Map 不影响内部状态
        e.put("cooldown_remaining_ms", 0L);
        assertFalse(h.healthy("b-model"));
    }

    @Test
    void concurrentWritesAndReadsAreThreadSafe() throws Exception {
        ModelHealth h = new ModelHealth();
        int threads = 8;
        int perThread = 200;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Throwable> errors = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int id = t;
            Thread th = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        String m = "m" + (i % 4);
                        switch ((id + i) % 5) {
                            case 0 -> h.recordFailure(m, i % 2 == 0 ? "rate_limit" : "server");
                            case 1 -> h.record(m, i % 3 == 0);
                            case 2 -> h.reject(m, 10, "r");
                            case 3 -> h.clear(m);
                            default -> {
                                h.healthy(m);
                                h.status();
                            }
                        }
                    }
                } catch (Throwable e) {
                    synchronized (errors) {
                        errors.add(e);
                    }
                } finally {
                    done.countDown();
                }
            });
            th.start();
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS), "并发写操作应在限定时间内完成");
        assertTrue(errors.isEmpty(), "并发下不得抛异常：" + errors);
        // 滑窗上限恒为 20
        for (Object v : h.status().values()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) v;
            assertTrue(((Number) m.get("recent_calls")).intValue() <= 20, "滑窗不得超过 20");
        }
    }
}
