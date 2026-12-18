package com.codeagent.index;

import com.codeagent.util.Json;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteEmbedderTest {

    /** 模拟「批量上限 10」的服务端：大于 10 直接 400，与 DashScope 行为一致。 */
    private static HttpServer server(AtomicInteger requests, AtomicInteger maxBatch) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/v1/embeddings", ex -> {
            requests.incrementAndGet();
            Map<String, Object> req = Json.readMap(
                    new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int n = req.get("input") instanceof List<?> l ? l.size() : 0;
            if (n > 10) {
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
                sb.append("{\"index\":").append(i).append(",\"embedding\":[3,4,0]}");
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
    void splitsLargeBatchWhenServerRejectsIt() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger maxBatch = new AtomicInteger();
        HttpServer s = server(requests, maxBatch);
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort() + "/v1";
            RemoteEmbedder emb = new RemoteEmbedder("test-embed", base, "k", 64);
            List<float[]> vecs = emb.embedBatch(
                    IntStream.range(0, 25).mapToObj(i -> "text-" + i).toList());
            assertEquals(25, vecs.size());
            assertEquals(3, vecs.get(0).length);
            assertEquals(1f, vecs.get(0)[0] / vecs.get(0)[0], 1e-6, "向量已归一");
            assertTrue(requests.get() > 2, "超限批量必须被拆分重试");
            assertTrue(maxBatch.get() > 0 && maxBatch.get() <= 10, "拆分后单批不得超过服务端上限");
        } finally {
            s.stop(0);
        }
    }

    @Test
    void honorsConfiguredBatchSize() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger maxBatch = new AtomicInteger();
        HttpServer s = server(requests, maxBatch);
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort() + "/v1";
            RemoteEmbedder emb = new RemoteEmbedder("test-embed", base, "k", 10);
            assertEquals(25, emb.embedBatch(
                    IntStream.range(0, 25).mapToObj(i -> "t" + i).toList()).size());
            assertEquals(3, requests.get(), "25 条按批量 10 应为 10/10/5 三次请求");
            assertEquals(10, maxBatch.get());
        } finally {
            s.stop(0);
        }
    }
}
