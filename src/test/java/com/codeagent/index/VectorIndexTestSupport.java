package com.codeagent.index;

import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** VectorIndex 修复批次的测试支撑：计数 embedder 桩 + TTL 节流重置（反射方式与现有 VectorIndexTest 一致）。 */
final class VectorIndexTestSupport {

    private VectorIndexTestSupport() {
    }

    /** 计数桩：确定性 3 维 L2 归一向量，走 refresh 的通用 embedder 分支（kept 原样保留，fresh 逐条 embed）。 */
    static final class CountingEmbedder implements Embedder {
        final AtomicInteger embeds = new AtomicInteger();
        private final String name;

        CountingEmbedder(String name) {
            this.name = name;
        }

        @Override
        public float[] embed(String text) {
            embeds.incrementAndGet();
            int h = text.hashCode();
            float[] v = {(h & 0xFF) + 1f, ((h >> 8) & 0xFF) + 1f, ((h >> 16) & 0xFF) + 1f};
            double n = Math.sqrt((double) v[0] * v[0] + (double) v[1] * v[1] + (double) v[2] * v[2]);
            for (int i = 0; i < v.length; i++) {
                v[i] /= (float) n;
            }
            return v;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public int dim() {
            return 3;
        }
    }

    static AppProps props(Path home) {
        AppProps props = new AppProps();
        props.setHome(home.toString());
        return props;
    }

    /** 用固定桩替换 embedder 解析（resolveEmbedder 为包级可见，供同包测试覆写）。 */
    static VectorIndex stubIndex(Path home, Embedder stub) {
        AppProps props = props(home);
        return new VectorIndex(props, new SettingsStore(props), new SymbolIndex()) {
            @Override
            Resolved resolveEmbedder(Path workspace) {
                return new Resolved(stub, "");
            }
        };
    }

    /** 把 TTL 节流时间戳清零，让下一次 refresh 走慢路径（测试内容 hash/回退恢复等逻辑）。 */
    static void resetThrottle(VectorIndex index, Path ws) throws Exception {
        Field byHash = VectorIndex.class.getDeclaredField("byHash");
        byHash.setAccessible(true);
        Map<?, ?> m = (Map<?, ?>) byHash.get(index);
        Object w = m.get(VectorIndex.wsHash(ws));
        Field last = w.getClass().getDeclaredField("lastRefreshAt");
        last.setAccessible(true);
        last.setLong(w, 0L);
    }
}