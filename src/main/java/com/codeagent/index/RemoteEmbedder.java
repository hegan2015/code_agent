package com.codeagent.index;

import com.codeagent.config.SettingsStore;
import com.codeagent.util.Json;

import com.codeagent.util.Threads;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** OpenAI 兼容 embeddings 客户端；配置来自用户级 settings 的 embedding 段，密钥只从环境变量或仓库外 key 文件读。 */
public final class RemoteEmbedder implements Embedder {

    private static final Logger log = LoggerFactory.getLogger(RemoteEmbedder.class);

    private static final int MAX_INPUT_CHARS = 8000;
    /** 默认批量 10：对齐 DashScope text-embedding-v4 等常见上限，避免默认 64 靠 400 对半重试浪费请求；
     *  上限更高的服务端可在 embedding.batch_size 调大（clamp 1..256）。 */
    private static final int DEFAULT_BATCH_SIZE = 10;
    /** 批间并发上限：保持向量顺序与 L2 归一不变，只缩短批间串行等待。 */
    private static final int BATCH_CONCURRENCY = 3;
    private static final int BATCH_QUEUE_CAPACITY = 64;
    private static final ExecutorService BATCH_POOL =
            Threads.fixed("embed-batch", BATCH_CONCURRENCY, BATCH_QUEUE_CAPACITY);

    private final String model;
    private final String baseUrl;
    private final String apiKey;
    private final int batchSize;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private volatile int dim;
    /** 自适应记忆（进程内）：服务端拒绝过的批量上限折半记住，下次 embedBatch 直接用更小批，不再重复 400 试探。 */
    private volatile int learnedBatch;

    public RemoteEmbedder(String model, String baseUrl, String apiKey) {
        this(model, baseUrl, apiKey, DEFAULT_BATCH_SIZE);
    }

    public RemoteEmbedder(String model, String baseUrl, String apiKey, int batchSize) {
        this.model = model;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.batchSize = Math.max(1, Math.min(256, batchSize));
        this.learnedBatch = this.batchSize;
    }

    /** 未配置 embedding 段返回 null；配置了但不完整/缺密钥抛 IllegalStateException（调用方决定回退）。 */
    @SuppressWarnings("unchecked")
    public static RemoteEmbedder fromSettings(SettingsStore settings) {
        Object o = settings.read(settings.userSettings()).get("embedding");
        if (!(o instanceof Map<?, ?> m)) {
            return null;
        }
        Map<String, Object> def = (Map<String, Object>) m;
        String model = str(def.get("model"));
        String baseUrl = str(def.get("base_url"));
        if (model.isBlank() || baseUrl.isBlank()) {
            throw new IllegalStateException("embedding 段缺 model/base_url，请在 " + settings.userSettings()
                    + " 配置 {model, base_url, api_key_env}");
        }
        String env = str(def.get("api_key_env"));
        if (env.isBlank()) {
            env = "CODEAGENT_API_KEY";
        }
        String key = readKey(model, env);
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("embedding 未取到密钥：设置环境变量 " + env + " 或写入 "
                    + keyFile(model) + "（仓库外，chmod 600）。密钥不入仓库、不回显。");
        }
        int batch = def.get("batch_size") instanceof Number n ? n.intValue() : DEFAULT_BATCH_SIZE;
        return new RemoteEmbedder(model, baseUrl, key, batch);
    }

    static Path keyFile(String model) {
        return Path.of(System.getProperty("user.home"), ".config", "code-agent", model + ".key");
    }

    private static String readKey(String model, String env) {
        String fromEnv = System.getenv(env);
        if (fromEnv != null && !fromEnv.isBlank()) {
            return fromEnv.trim();
        }
        Path f = keyFile(model);
        try {
            return Files.exists(f) ? Files.readString(f).trim() : null;
        } catch (Exception e) {
            log.debug("embedder key read fail file={} msg={}", f, e.getMessage());
            return null;
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    @Override
    public String name() {
        return "remote:" + model;
    }

    @Override
    public int dim() {
        return dim;
    }

    /** 配置指纹（密钥只取 hash，不落盘不回显），供调用方缓存实例。 */
    public String configSig() {
        return model + "|" + baseUrl + "|" + batchSize + "|" + apiKey.hashCode();
    }

    @Override
    public float[] embed(String text) {
        return embedBatch(List.of(text)).get(0);
    }

    /** 批量向量化（每批 ≤ min(batch_size, 自适应记忆上限)，默认 10），返回向量已 L2 归一，余弦即点积。 */
    public List<float[]> embedBatch(List<String> texts) {
        int bs = Math.max(1, Math.min(batchSize, learnedBatch));
        List<List<String>> batches = new ArrayList<>();
        for (int from = 0; from < texts.size(); from += bs) {
            batches.add(texts.subList(from, Math.min(texts.size(), from + bs))
                    .stream().map(t -> t.length() > MAX_INPUT_CHARS ? t.substring(0, MAX_INPUT_CHARS) : t).toList());
        }
        if (batches.isEmpty()) {
            return List.of();
        }
        if (batches.size() == 1) {
            return callAdaptive(batches.get(0), 0);
        }
        // 批间并发（≤3）：future 按提交顺序收集，向量顺序与输入一一对应不变；共享有界线程池避免每次请求重建
        List<Future<List<float[]>>> futures = new ArrayList<>(batches.size());
        for (List<String> b : batches) {
            futures.add(BATCH_POOL.submit(() -> callAdaptive(b, 0)));
        }
        List<float[]> out = new ArrayList<>(texts.size());
        for (Future<List<float[]>> f : futures) {
            try {
                out.addAll(f.get());
            } catch (ExecutionException e) {
                Throwable c = e.getCause();
                if (c instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException("embedding 批量失败：" + c.getMessage(), c);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("embedding 批量被中断");
            }
        }
        return out;
    }

    /**
     * 服务端批量上限各不同（OpenAI 大、DashScope 10）：批量被 4xx 拒绝时对半拆分重试，
     * 并把拒绝上限折半记入自适应记忆，下次直接用更小批；网络/鉴权错误不拆分，避免放大请求。
     */
    private List<float[]> callAdaptive(List<String> batch, int depth) {
        try {
            return call(batch);
        } catch (IllegalStateException e) {
            String m = e.getMessage() == null ? "" : e.getMessage();
            boolean sizeish = m.contains("HTTP 400") || m.contains("HTTP 422")
                    || m.contains("条数不符") || m.contains("index 不连续");
            if (batch.size() > 1 && sizeish && depth < 8) {
                rememberReject(batch.size());
                int mid = batch.size() / 2;
                List<float[]> out = new ArrayList<>(callAdaptive(batch.subList(0, mid), depth + 1));
                out.addAll(callAdaptive(batch.subList(mid, batch.size()), depth + 1));
                return out;
            }
            throw e;
        }
    }

    private synchronized void rememberReject(int rejectedSize) {
        learnedBatch = Math.min(learnedBatch, Math.max(1, rejectedSize / 2));
    }

    @SuppressWarnings("unchecked")
    private List<float[]> call(List<String> batch) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("input", batch);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/embeddings"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp;
        long start = System.currentTimeMillis();
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("embedding transport fail model={} batch={} msg={}", model, batch.size(), e.getMessage());
            throw new IllegalStateException("embedding 请求失败：" + e.getMessage()
                    + "。请检查 embedding.base_url 与网络，或设 index.embedder=local 走本地兜底。");
        }
        if (resp.statusCode() == 401 || resp.statusCode() == 403) {
            log.warn("embedding auth fail model={} status={}", model, resp.statusCode());
            throw new IllegalStateException("embedding 鉴权失败（HTTP " + resp.statusCode()
                    + "）。请检查环境变量或仓库外密钥文件，日志不回显密钥。");
        }
        if (resp.statusCode() >= 400) {
            String err = resp.body() == null ? "" : resp.body();
            String brief = err.replaceAll("\\s+", " ").trim();
            log.warn("embedding http fail model={} status={} body={}",
                    model, resp.statusCode(), brief.length() > 200 ? brief.substring(0, 200) + "…" : brief);
            throw new IllegalStateException("embedding 返回 HTTP " + resp.statusCode() + "："
                    + (err.length() <= 400 ? err : err.substring(0, 400) + "…"));
        }
        Map<String, Object> root = Json.readMap(resp.body());
        if (!(root.get("data") instanceof List<?> data) || data.size() != batch.size()) {
            throw new IllegalStateException("embedding 响应缺 data 或条数不符，请确认服务端为 OpenAI 兼容 /embeddings");
        }
        float[][] ordered = new float[batch.size()][];
        for (Object o : data) {
            if (!(o instanceof Map<?, ?> dm)) {
                throw new IllegalStateException("embedding 响应 data 元素非对象");
            }
            Map<String, Object> item = (Map<String, Object>) dm;
            int idx = item.get("index") instanceof Number n ? n.intValue() : 0;
            if (!(item.get("embedding") instanceof List<?> vec) || vec.isEmpty() || idx < 0 || idx >= ordered.length) {
                throw new IllegalStateException("embedding 响应 embedding 字段缺失或 index 越界");
            }
            float[] v = new float[vec.size()];
            for (int i = 0; i < vec.size(); i++) {
                v[i] = vec.get(i) instanceof Number n ? n.floatValue() : 0f;
            }
            double norm = 0;
            for (float x : v) {
                norm += (double) x * x;
            }
            norm = Math.sqrt(norm);
            if (norm > 0) {
                for (int i = 0; i < v.length; i++) {
                    v[i] /= (float) norm;
                }
            }
            ordered[idx] = v;
        }
        for (float[] v : ordered) {
            if (v == null) {
                throw new IllegalStateException("embedding 响应 index 不连续，无法对齐输入");
            }
        }
        dim = ordered[0].length;
        log.debug("embedding ok model={} batch={} dim={} duration_ms={}",
                model, batch.size(), dim, System.currentTimeMillis() - start);
        return List.of(ordered);
    }
}