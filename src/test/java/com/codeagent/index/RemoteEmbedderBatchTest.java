package com.codeagent.index;

import com.codeagent.util.Json;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 批量修复：默认 batch=10 对齐 DashScope 上限；拒绝后自适应收敛；批间并发保持向量顺序与 L2 归一。 */
class RemoteEmbedderBatchTest {

    /** 模拟「批量上限 10」的服务端；echoLen=true 时向量首维回显输入长度，用于校验并发下的顺序。 */
    private static HttpServer server(AtomicInteger requests, AtomicInteger rejects,
                                     AtomicInteger maxBatch, boolean echoLen) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/v1/embeddings", ex -> {
            requests.incrementAndGet();
            Map<String, Object> req = Json.readMap(
                    new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            List<?> input = req.get("input") instanceof List<?> l ? l : List.of();
            int n = input.size();
            if (n > 10) {
                rejects.incrementAndGet();
                byte[] err = "{\"error\":\"batch too large\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(400, err.length);
                ex.getResponseBody().write(err);
                ex.close();
                return;
            }
            maxBatch.accumulateAndGet(n, Math::max);
            StringBuilder sb = new StringBuilder("{\"data\":[");
            for (int i = 0; i < n; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                int len = echoLen ? String.valueOf(input.get(i)).length() : 3;
                sb.append("{\"index\":").append(i).append(",\"embedding\":[").append(len).append(",1,0]}");
            }
            byte[] body = sb.append("]}").toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        s.start();
        return s;
    }

    @Test
    void defaultBatchSizeIsTen() throws Exception {
        Field f = RemoteEmbedder.class.getDeclaredField("DEFAULT_BATCH_SIZE");
        f.setAccessible(true);
        assertEquals(10, f.getInt(null), "默认批量应为 10（DashScope 上限），不再靠 400 试探");

        AtomicInteger requests = new AtomicInteger();
        AtomicInteger rejects = new AtomicInteger();
        AtomicInteger maxBatch = new AtomicInteger();
        HttpServer s = server(requests, rejects, maxBatch, false);
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort() + "/v1";
            RemoteEmbedder emb = new RemoteEmbedder("test-embed", base, "k");
            assertEquals(25, emb.embedBatch(IntStream.range(0, 25).mapToObj(i -> "t" + i).toList()).size());
            assertEquals(0, rejects.get(), "默认批量不应触发服务端拒绝");
            assertEquals(3, requests.get(), "25 条按默认 10 应为 10/10/5 三次请求");
            assertEquals(10, maxBatch.get());
        } finally {
            s.stop(0);
        }
    }

    @Test
    void rejectedBatchConvergesForNextCall() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger rejects = new AtomicInteger();
        AtomicInteger maxBatch = new AtomicInteger();
        HttpServer s = server(requests, rejects, maxBatch, false);
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort() + "/v1";
            RemoteEmbedder emb = new RemoteEmbedder("test-embed", base, "k", 64);
            List<String> texts = IntStream.range(0, 20).mapToObj(i -> "text-" + i).toList();
            assertEquals(20, emb.embedBatch(texts).size());
            assertTrue(rejects.get() > 0, "配置 64 对上限 10 的服务端首次应被拒绝");

            requests.set(0);
            rejects.set(0);
            maxBatch.set(0);
            assertEquals(20, emb.embedBatch(texts).size());
            assertEquals(0, rejects.get(), "自适应记忆后第二次不应再被拒绝");
            assertTrue(maxBatch.get() <= 10, "收敛后单批不得超过服务端上限");
            assertEquals(2, requests.get(), "20 条按收敛批量 10 应为两次请求");
        } finally {
            s.stop(0);
        }
    }

    @Test
    void concurrentBatchesPreserveOrderAndNormalization() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger rejects = new AtomicInteger();
        AtomicInteger maxBatch = new AtomicInteger();
        HttpServer s = server(requests, rejects, maxBatch, true);
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort() + "/v1";
            RemoteEmbedder emb = new RemoteEmbedder("test-embed", base, "k", 10);
            // 长度互不相同的输入：向量首维/次维 = 输入长度，可逐条校验顺序
            List<String> texts = IntStream.range(0, 25).mapToObj(i -> "a".repeat(i + 1)).toList();
            List<float[]> vecs = emb.embedBatch(texts);
            assertEquals(25, vecs.size());
            assertEquals(3, requests.get(), "25 条按 10 应分 3 批（批间并发）");
            for (int i = 0; i < vecs.size(); i++) {
                float[] v = vecs.get(i);
                assertEquals(i + 1, Math.round(v[0] / v[1]), "第 " + i + " 条向量顺序错位");
                double norm = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
                assertEquals(1.0, norm, 1e-5, "向量应保持 L2 归一");
            }
        } finally {
            s.stop(0);
        }
    }
}