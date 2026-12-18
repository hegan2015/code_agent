package com.codeagent.index;

import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.util.Json;
import java.util.Comparator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;

/** 每工作区一份向量索引，持久化在仓库外 {home}/index/&lt;ws-hash&gt;/；按 mtime+size+内容 hash 增量重建，线程安全。 */
@Component
public class VectorIndex {

    private static final Logger log = LoggerFactory.getLogger(VectorIndex.class);

    /** 单 chunk 行数上限；实际切块以字符预算 TEXT_CAP 为准，行数只是兜底上限。 */
    private static final int WINDOW_LINES = 40;
    private static final int TEXT_CAP = 500;
    /** 结构感知分块：方法体行数上限与字符预算，超长方法按预算切段而不是截断丢行。 */
    private static final int STRUCT_SPLIT_LINES = 120;
    private static final int STRUCT_TEXT_CAP = 1400;
    private static final int STRUCT_MAX_CHUNKS = 400;
    /** 索引格式版本：chunk 文本结构变化时递增，旧磁盘索引整体重建。
     *  v4：切块从「定长滑窗+截断」改为「字符预算连续切块」，chunk 文本与行覆盖变化，旧索引必须重建。
     *  v5：结构感知分块从 Java/JS/TS 扩展到 Python/Go/Rust/Kotlin，新增语言 chunk 文本与行覆盖变化，旧索引必须重建。
     *  v6：结构感知分块扩展到 C/C++（SymbolIndex 补齐函数/方法解析），新增语言 chunk 文本与行覆盖变化，旧索引必须重建。 */
    private static final String FORMAT = "v6";
    /** refresh TTL 节流：检索/预取高频调用时 30s 内直接返回旧快照，避免每次全量重扫与锁竞争。 */
    private static final long REFRESH_TTL_MS = 30_000;
    /** 检索文件级多样性：每文件最多保留的 chunk 数，防止单文件垄断 topK。 */
    private static final int PER_FILE_HITS = 3;
    /** query→vector 进程内 LRU 容量：重复检索/查询改写/预取不再重复 embed。 */
    private static final int QUERY_CACHE_CAP = 256;

    private final AppProps props;
    private final SettingsStore settings;
    private final SymbolIndex symbols;
    private final ConcurrentHashMap<String, Ws> byHash = new ConcurrentHashMap<>();
    private volatile RemoteEmbedder cachedRemote;
    private volatile String cachedRemoteSig = "";
    /** query 向量 LRU（线程安全）：键含 embedder 名与构建时间，语料/embedder 变化自动失效。 */
    private final Map<String, float[]> queryCache = Collections.synchronizedMap(
            new LinkedHashMap<String, float[]>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
                    return size() > QUERY_CACHE_CAP;
                }
            });

    public VectorIndex(AppProps props, SettingsStore settings, SymbolIndex symbols) {
        this.props = props;
        this.settings = settings;
        this.symbols = symbols;
    }

    /** chunk 携带行区间 [line,endLine] 与文件内容 hash：行区间供覆盖校验/去重，hash 供 touch 免重嵌。 */
    public record Chunk(String path, long mtime, long size, int chunkId, int line, int endLine,
                        String text, String hash, float[] vec) {
    }

    public record Hit(String path, double score, String snippet, int line, int endLine) {
    }

    public record Status(boolean enabled, String embedder, int files, int chunks, long builtAt, String note) {
    }

    private record Snapshot(List<Chunk> chunks, Map<String, long[]> files, String embedder, long builtAt,
                            Embedder engine, String note) {

        static Snapshot empty() {
            return new Snapshot(List.of(), Map.of(), "", 0L, null, "");
        }
    }

    record Resolved(Embedder embedder, String note) {
    }

    private static final class Ws {
        final Object lock = new Object();
        volatile boolean loaded;
        volatile Snapshot snap = Snapshot.empty();
        volatile long lastRefreshAt;
        /** 上次构建时的工作区监听代次：代次变化说明文件有增删改，绕过 TTL 立即增量刷新。 */
        volatile long watchGen = -1;
        /** remote 临时不可用回退 local 期间保留的旧 remote 快照与配置指纹，恢复后增量复用。 */
        volatile Snapshot remoteBackup;
        volatile String remoteBackupSig = "";
    }

    /** 索引开关：用户/项目级 settings 的 index.enabled，默认 true。 */
    public boolean enabled(Path workspace) {
        Object v = settings.section(workspace, "index").get("enabled");
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s) {
            return !"false".equalsIgnoreCase(s.trim());
        }
        return true;
    }

    public Path dir(Path workspace) {
        return Path.of(props.getHome(), "index", wsHash(workspace));
    }

    /** ws-hash = sha256(工作区绝对路径 normalize 字符串) 前 12 位 hex，与主会话存储隔离同一算法。 */
    public static String wsHash(Path workspace) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(workspace.toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                hex.append(String.format("%02x", d[i]));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用：" + e.getMessage(), e);
        }
    }

    /** 增量刷新：变更/新增文件重建 chunk，删除文件清理 chunk；embedder 变更或失败信息见返回 Status。 */
    public Status refresh(Path workspace) {
        Ws ws = byHash.computeIfAbsent(wsHash(workspace), k -> new Ws());
        long gen = WorkspaceWatcher.generation(workspace);
        // TTL 节流：30s 内重复调用直接返回旧快照，不重扫不抢锁；
        // 文件监听代次变化（工作区有增删改）或 embedder 配置变化不受节流限制
        if (ws.loaded && ws.snap.engine() != null && ws.watchGen == gen
                && System.currentTimeMillis() - ws.lastRefreshAt < REFRESH_TTL_MS) {
            try {
                if (resolveEmbedder(workspace).embedder().name().equals(ws.snap.embedder())) {
                    return toStatus(workspace, ws.snap);
                }
            } catch (Exception e) {
                log.debug("index embedder resolve fail in throttle fast-path workspace={} msg={}",
                        workspace, e.getMessage());
            }
        }
        Path dir = dir(workspace);
        synchronized (ws.lock) {
            if (!ws.loaded) {
                ws.snap = load(dir);
                ws.loaded = true;
            }
            Snapshot old = ws.snap;
            Resolved r = resolveEmbedder(workspace);
            Embedder emb = r.embedder();
            // 回退恢复：remote 曾临时不可用降级 local 时保留了旧 remote 快照；
            // 恢复后配置指纹未变则基于旧 remote 快照增量补齐，而不是整库付费重嵌
            if (isRemoteName(emb.name()) && ws.remoteBackup != null
                    && ws.remoteBackup.embedder().equals(emb.name())
                    && sigOf(emb).equals(ws.remoteBackupSig)) {
                old = ws.remoteBackup;
            }
            Map<String, long[]> files = scan(workspace);
            boolean rebuild = !emb.name().equals(old.embedder());
            // 零变更跳过：文件清单+mtime+size 快照一致且引擎就绪 → 直接返回旧快照，不重嵌不重写盘
            if (!rebuild && old == ws.snap && old.engine() != null && sameFiles(files, old.files())) {
                ws.lastRefreshAt = System.currentTimeMillis();
                ws.watchGen = gen;
                return toStatus(workspace, old);
            }
            Map<String, List<Chunk>> oldByPath = new HashMap<>();
            if (!rebuild) {
                for (Chunk c : old.chunks()) {
                    oldByPath.computeIfAbsent(c.path(), k -> new ArrayList<>()).add(c);
                }
            }
            List<Chunk> kept = new ArrayList<>();
            if (!rebuild) {
                for (Chunk c : old.chunks()) {
                    long[] now = files.get(c.path());
                    long[] prev = old.files().get(c.path());
                    if (now != null && prev != null && now[0] == prev[0] && now[1] == prev[1]) {
                        kept.add(c);
                    }
                }
            }
            List<Chunk> fresh = new ArrayList<>();
            Map<String, List<SymbolIndex.Symbol>> symsByPath = null;
            for (Map.Entry<String, long[]> e : files.entrySet()) {
                long[] prev = old.files().get(e.getKey());
                if (!rebuild && prev != null && prev[0] == e.getValue()[0] && prev[1] == e.getValue()[1]) {
                    continue;
                }
                String text = IndexFiles.readTextOrNull(workspace.resolve(e.getKey()));
                String hash = text == null ? "" : sha256Hex(text);
                // mtime/size 变了但内容 hash 未变（touch/checkout 回滚）：复用旧向量只更新元数据，不重嵌
                if (!rebuild && !hash.isEmpty()) {
                    List<Chunk> prevChunks = oldByPath.getOrDefault(e.getKey(), List.of());
                    if (!prevChunks.isEmpty() && prevChunks.stream().allMatch(c -> hash.equals(c.hash()))) {
                        for (Chunk c : prevChunks) {
                            kept.add(withMeta(c, e.getValue()));
                        }
                        continue;
                    }
                }
                if (text == null || text.isBlank()) {
                    continue;
                }
                if (symsByPath == null) {
                    symsByPath = symbols.byPath(workspace);
                }
                fresh.addAll(chunkText(text, e.getKey(), e.getValue(), hash,
                        symsByPath.getOrDefault(e.getKey(), List.of())));
            }
            List<Chunk> all = new ArrayList<>(kept.size() + fresh.size());
            if (emb instanceof LocalTfidfEmbedder local) {
                List<String> corpus = new ArrayList<>(kept.size() + fresh.size());
                kept.forEach(c -> corpus.add(c.text()));
                fresh.forEach(c -> corpus.add(c.text()));
                local.fit(corpus);
                for (Chunk c : kept) {
                    all.add(withVec(c, local.embed(c.text())));
                }
                for (Chunk c : fresh) {
                    all.add(withVec(c, local.embed(c.text())));
                }
            } else if (emb instanceof RemoteEmbedder remote) {
                all.addAll(kept);
                List<float[]> vecs = remote.embedBatch(fresh.stream().map(Chunk::text).toList());
                for (int i = 0; i < fresh.size(); i++) {
                    all.add(withVec(fresh.get(i), vecs.get(i)));
                }
            } else {
                for (Chunk c : kept) {
                    all.add(c);
                }
                for (Chunk c : fresh) {
                    all.add(withVec(c, emb.embed(c.text())));
                }
            }
            // 回退期间保留旧 remote 快照与配置指纹；恢复 remote 后清空备份
            if (isRemoteName(old.embedder()) && !isRemoteName(emb.name()) && !old.chunks().isEmpty()) {
                ws.remoteBackup = old;
                ws.remoteBackupSig = old.engine() != null ? sigOf(old.engine()) : old.embedder();
            } else if (isRemoteName(emb.name())) {
                ws.remoteBackup = null;
                ws.remoteBackupSig = "";
            }
            String note = r.note();
            if (files.size() >= IndexFiles.MAX_FILES) {
                note = append(note, "文件数达上限 " + IndexFiles.MAX_FILES + "，超出部分未索引");
            }
            Snapshot snap = new Snapshot(List.copyOf(all), Map.copyOf(files), emb.name(),
                    System.currentTimeMillis(), emb, note);
            try {
                persist(dir, snap);
            } catch (Exception e) {
                log.warn("index persist fail workspace={} msg={}", workspace, e.getMessage());
                snap = new Snapshot(snap.chunks(), snap.files(), snap.embedder(), snap.builtAt(), snap.engine(),
                        append(note, "索引落盘失败：" + e.getMessage() + "（内存索引仍可用）"));
            }
            ws.snap = snap;
            ws.lastRefreshAt = System.currentTimeMillis();
            ws.watchGen = gen;
            Status st = toStatus(workspace, snap);
            if (rebuild || !fresh.isEmpty()) {
                log.info("index refresh workspace={} embedder={} files={} chunks={} "
                        + "rebuilt_chunks={} rebuild_all={} note={}",
                        workspace, st.embedder(), st.files(), st.chunks(), fresh.size(), rebuild,
                        st.note().isBlank() ? "-" : st.note());
            } else {
                log.debug("index refresh workspace={} files={} chunks={} no changes",
                        workspace, st.files(), st.chunks());
            }
            return st;
        }
    }

    /** 向量召回：embed query（带 LRU 缓存）后按余弦排序，做文件级多样性取 top-k；索引未就绪抛 IllegalStateException。 */
    public List<Hit> search(Path workspace, String query, int k) {
        Ws ws = byHash.get(wsHash(workspace));
        Snapshot snap = ws == null ? null : ws.snap;
        if (snap == null || snap.engine() == null) {
            throw new IllegalStateException("向量索引未就绪，请先 refresh(workspace)");
        }
        // query 向量缓存：同 query 重复检索（含预取/查询改写双发）不再重复 embed；
        // 键含构建时间，语料重建后自动失效（本地 tfidf 词表随语料变化）
        String cacheKey = snap.embedder() + "|" + snap.builtAt() + "|" + query;
        float[] q = queryCache.get(cacheKey);
        if (q == null) {
            q = snap.engine().embed(query);
            queryCache.put(cacheKey, q);
        }
        double normSq = 0;
        for (float x : q) {
            normSq += (double) x * x;
        }
        double qn = Math.sqrt(normSq);
        if (qn == 0) {
            return List.of();
        }
        // query 归一化一次，内层只做乘加；分数与旧版 (q/qn)·c 完全一致
        double[] qNorm = new double[q.length];
        for (int i = 0; i < q.length; i++) {
            qNorm[i] = q[i] / qn;
        }
        record Scored(Chunk chunk, double score, int order) {
        }
        // 按文件分桶后各自取 top（每文件 cap + 行区间重叠去重），再全局取 top-k 小顶堆。
        // 文件内候选的相对顺序与旧全局排序一致，结果与「全量排序后贪心」等价，但不再全量排序。
        Map<String, List<Scored>> byFile = new HashMap<>();
        int order = 0;
        for (Chunk c : snap.chunks()) {
            if (c.vec() == null || c.vec().length != q.length) {
                continue;
            }
            double dot = 0;
            float[] cv = c.vec();
            for (int i = 0; i < qNorm.length; i++) {
                dot += qNorm[i] * cv[i];
            }
            if (dot > 0) {
                byFile.computeIfAbsent(c.path(), x -> new ArrayList<>())
                        .add(new Scored(c, Math.min(1.0, dot), order++));
            }
        }
        Comparator<Scored> bestFirst = (a, b) -> {
            int cmp = Double.compare(b.score(), a.score());
            return cmp != 0 ? cmp : Integer.compare(a.order(), b.order());
        };
        int cap = Math.max(1, k);
        PriorityQueue<Scored> top = new PriorityQueue<>(cap + 1, bestFirst.reversed());
        for (List<Scored> fileHits : byFile.values()) {
            fileHits.sort(bestFirst);
            // 文件级多样性：每文件 cap + 行区间重叠合并。 chunk 现在首尾相接不重叠，
            // 不能再按向量相似度丢弃「看着像」的段——长方法里样板代码占多数时，
            // 带方法签名的首段会被纯 println 尾段判为近重复而消失，行覆盖与引用锚点一起丢。
            List<Chunk> picked = new ArrayList<>(PER_FILE_HITS);
            for (Scored s : fileHits) {
                if (picked.size() >= PER_FILE_HITS) {
                    break;
                }
                Chunk c = s.chunk();
                boolean dup = false;
                for (Chunk p : picked) {
                    if (c.line() <= p.endLine() && c.endLine() >= p.line()) {
                        dup = true;
                        break;
                    }
                }
                if (dup) {
                    continue;
                }
                picked.add(c);
                if (top.size() < cap) {
                    top.offer(s);
                } else if (bestFirst.compare(s, top.peek()) < 0) {
                    top.poll();
                    top.offer(s);
                }
            }
        }
        List<Scored> best = new ArrayList<>(top);
        best.sort(bestFirst);
        List<Hit> out = new ArrayList<>(best.size());
        for (Scored s : best) {
            Chunk c = s.chunk();
            out.add(new Hit(c.path(), s.score(), c.text(), c.line(), c.endLine()));
        }
        return out;
    }

    /** 内存 chunk 快照：供字面召回做内存匹配，避免每次检索全量重读磁盘文件；未就绪返回空列表。 */
    public List<Chunk> chunks(Path workspace) {
        Ws ws = byHash.get(wsHash(workspace));
        return ws == null ? List.of() : ws.snap.chunks();
    }

    /** 索引状态：文件数/chunk 数/embedder 名/最近构建时间/降级说明。 */
    public Status status(Path workspace) {
        Ws ws = byHash.computeIfAbsent(wsHash(workspace), k -> new Ws());
        // 重建（远端 embedding）期间 refresh 全程持锁，状态查询走 volatile 快照避免被长时间阻塞
        if (ws.loaded) {
            return toStatus(workspace, ws.snap);
        }
        synchronized (ws.lock) {
            if (!ws.loaded) {
                ws.snap = load(dir(workspace));
                ws.loaded = true;
            }
            return toStatus(workspace, ws.snap);
        }
    }

    private Status toStatus(Path workspace, Snapshot snap) {
        return new Status(enabled(workspace), snap.embedder(), snap.files().size(), snap.chunks().size(),
                snap.builtAt(), snap.note());
    }

    Resolved resolveEmbedder(Path workspace) {
        Object mode = settings.section(workspace, "index").get("embedder");
        String m = mode instanceof String s && !s.isBlank() ? s.trim() : "auto";
        switch (m) {
            case "local":
                return new Resolved(new LocalTfidfEmbedder(), "");
            case "remote":
                RemoteEmbedder r = remoteOrNull();
                if (r == null) {
                    throw new IllegalStateException("index.embedder=remote 但用户级 settings 缺 embedding 段"
                            + "（{model, base_url, api_key_env}），或改 index.embedder=local");
                }
                return new Resolved(r, "");
            default:
                try {
                    RemoteEmbedder auto = remoteOrNull();
                    if (auto != null) {
                        return new Resolved(auto, "");
                    }
                } catch (Exception e) {
                    log.warn("index embedder fallback workspace={} to=local msg={}", workspace, e.getMessage());
                    return new Resolved(new LocalTfidfEmbedder(), "remote embedding 不可用，已回退 local：" + e.getMessage());
                }
                return new Resolved(new LocalTfidfEmbedder(), "");
        }
    }

    private synchronized RemoteEmbedder remoteOrNull() {
        RemoteEmbedder r = RemoteEmbedder.fromSettings(settings);
        if (r == null) {
            return null;
        }
        String sig = r.configSig();
        if (cachedRemote != null && sig.equals(cachedRemoteSig)) {
            return cachedRemote;
        }
        cachedRemote = r;
        cachedRemoteSig = sig;
        return r;
    }

    private static boolean isRemoteName(String name) {
        return name != null && name.startsWith("remote:");
    }

    /** 配置指纹：remote 用 configSig（含模型/地址/批量/密钥 hash），其余用名字即可。 */
    private static String sigOf(Embedder emb) {
        return emb instanceof RemoteEmbedder r ? r.configSig() : emb.name();
    }

    private static boolean sameFiles(Map<String, long[]> a, Map<String, long[]> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (Map.Entry<String, long[]> e : a.entrySet()) {
            long[] o = b.get(e.getKey());
            if (o == null || !Arrays.equals(e.getValue(), o)) {
                return false;
            }
        }
        return true;
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : d) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private Map<String, long[]> scan(Path workspace) {
        Map<String, long[]> files = new LinkedHashMap<>();
        for (Path f : IndexFiles.collect(workspace)) {
            try {
                files.put(workspace.relativize(f).toString(),
                        new long[]{Files.getLastModifiedTime(f).toMillis(), Files.size(f)});
            } catch (Exception e) {
                log.debug("index scan skip file={} msg={}", f, e.getMessage());
            }
        }
        return files;
    }

    private List<Chunk> chunkText(String text, String rel, long[] meta, String hash,
                                  List<SymbolIndex.Symbol> fileSyms) {
        String[] lines = text.split("\n", -1);
        List<Chunk> structural = structuralChunks(rel, lines, fileSyms, meta, hash);
        if (!structural.isEmpty()) {
            return structural;
        }
        return windowChunks(rel, lines, fileSyms, meta, hash);
    }

    /**
     * 结构感知分块（Java/JS/TS/Python/Go/Rust/Kotlin/C/C++）：按方法/函数体切 chunk，头顶仍带 [sym]，让召回落在具体方法；
     * 超长方法按字符预算切段（保留符号头与行区间）而不是截断丢行；
     * 类声明/字段/导入等未覆盖区域回退滑窗。括号不配对或没有可调用符号时整体回退滑窗。
     */
    private List<Chunk> structuralChunks(String rel, String[] lines, List<SymbolIndex.Symbol> fileSyms,
                                         long[] meta, String hash) {
        String lower = rel.toLowerCase(Locale.ROOT);
        boolean java = lower.endsWith(".java");
        boolean js = lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".js") || lower.endsWith(".jsx")
                || lower.endsWith(".mjs") || lower.endsWith(".cjs");
        boolean python = lower.endsWith(".py");
        boolean go = lower.endsWith(".go");
        boolean rust = lower.endsWith(".rs");
        boolean kotlin = lower.endsWith(".kt") || lower.endsWith(".kts");
        boolean c = lower.endsWith(".c") || lower.endsWith(".h") || lower.endsWith(".cpp")
                || lower.endsWith(".hpp") || lower.endsWith(".cc");
        if (!java && !js && !python && !go && !rust && !kotlin && !c) {
            return List.of();
        }
        List<SymbolIndex.Symbol> callables = new ArrayList<>();
        for (SymbolIndex.Symbol s : fileSyms) {
            if (isCallable(s.kind()) && s.line() >= 1 && s.line() <= lines.length) {
                callables.add(s);
            }
        }
        if (callables.isEmpty()) {
            return List.of();
        }
        boolean[] hit = new boolean[lines.length];
        List<Chunk> out = new ArrayList<>();
        int id = 0;
        for (SymbolIndex.Symbol s : callables) {
            int start = s.line() - 1;
            // SymbolIndex 的多行正则以 ^\s* 开头，声明前有空行时符号行号会落在空行上；前移到真实声明行
            while (start < lines.length && lines[start].isBlank()) {
                start++;
            }
            if (start >= lines.length) {
                continue;
            }
            int end;
            if (python) {
                // Python 无花括号，按缩进确定 def 块范围
                end = pythonBlockEnd(lines, start);
            } else if (kotlin && isKotlinExpressionBody(lines[start])) {
                // Kotlin 表达式体（fun f() = expr）声明行即完整块，避免把后续函数吞进同一 chunk
                end = start;
            } else {
                end = codeBlockEnd(lines, start);
            }
            if (end < start) {
                end = start;
            }
            for (int[] r : budgetRanges(lines, start, end + 1, STRUCT_SPLIT_LINES, STRUCT_TEXT_CAP)) {
                String body = join(lines, r[0], r[1]).strip();
                if (!body.isEmpty()) {
                    out.add(new Chunk(rel, meta[0], meta[1], id++, r[0] + 1, r[1],
                            symHeaderOf(s) + cap(body, STRUCT_TEXT_CAP), hash, null));
                }
                if (out.size() >= STRUCT_MAX_CHUNKS) {
                    break;
                }
            }
            for (int i = start; i <= end && i < lines.length; i++) {
                hit[i] = true;
            }
            if (out.size() >= STRUCT_MAX_CHUNKS) {
                return out;
            }
        }
        int i = 0;
        while (i < lines.length && out.size() < STRUCT_MAX_CHUNKS) {
            if (hit[i]) {
                i++;
                continue;
            }
            int runEnd = i;
            while (runEnd < lines.length && !hit[runEnd]) {
                runEnd++;
            }
            for (int[] r : budgetRanges(lines, i, runEnd, WINDOW_LINES, TEXT_CAP)) {
                String body = join(lines, r[0], r[1]).strip();
                if (meaningful(body)) {
                    out.add(new Chunk(rel, meta[0], meta[1], id++, r[0] + 1, r[1],
                            symHeader(fileSyms, r[0] + 1) + cap(body, TEXT_CAP), hash, null));
                }
                if (out.size() >= STRUCT_MAX_CHUNKS) {
                    break;
                }
            }
            i = runEnd;
        }
        return out;
    }

    /**
     * 滑窗分块：按「行数上限 + 字符预算」连续切块，区间首尾相接不留缝隙，
     * 保证任意非空行至少落入一个 chunk（旧实现 join 40 行再 cap 500，第 13-30 行永远不被嵌入）。
     * 纯空白段不成块（无检索价值）；单行超预算时该行独占一块，文本仍按 cap 截断但行号覆盖不丢。
     */
    private List<Chunk> windowChunks(String rel, String[] lines, List<SymbolIndex.Symbol> fileSyms,
                                     long[] meta, String hash) {
        List<Chunk> out = new ArrayList<>();
        int id = 0;
        for (int[] r : budgetRanges(lines, 0, lines.length, WINDOW_LINES, TEXT_CAP)) {
            String body = join(lines, r[0], r[1]).strip();
            if (!body.isEmpty()) {
                out.add(new Chunk(rel, meta[0], meta[1], id++, r[0] + 1, r[1],
                        symHeader(fileSyms, r[0] + 1) + cap(body, TEXT_CAP), hash, null));
            }
        }
        return out;
    }

    /** 把 [from,to) 按「最大行数 + 字符预算」切成连续子区间：步长即上一块实际覆盖的终点，行覆盖无缝隙。 */
    private static List<int[]> budgetRanges(String[] lines, int from, int to, int maxLines, int charCap) {
        List<int[]> out = new ArrayList<>();
        int start = from;
        while (start < to) {
            int end = start;
            int chars = 0;
            while (end < to && end - start < maxLines) {
                int len = lines[end].length() + 1;
                if (chars > 0 && chars + len > charCap) {
                    break;
                }
                chars += len;
                end++;
            }
            out.add(new int[]{start, end});
            start = end;
        }
        return out;
    }

    private static boolean isCallable(String kind) {
        return "method".equals(kind) || "function".equals(kind) || "ctor".equals(kind);
    }

    /** 至少 8 个字母数字，过滤掉纯括号/空行这类无检索价值的滑窗碎片。 */
    private static boolean meaningful(String body) {
        int n = 0;
        for (int i = 0; i < body.length(); i++) {
            if (Character.isLetterOrDigit(body.charAt(i)) && ++n >= 8) {
                return true;
            }
        }
        return false;
    }

    private static String join(String[] lines, int from, int to) {
        return String.join("\n", Arrays.asList(lines).subList(from, Math.min(to, lines.length)));
    }

    private static String cap(String body, int limit) {
        if (body.length() <= limit) {
            return body;
        }
        /* 截断点落在代理对中间会产生孤立代理字符，UTF-8 严格编码直接失败（索引落盘 Input length = 1） */
        int cut = Character.isHighSurrogate(body.charAt(limit - 1)) ? limit - 1 : limit;
        return body.substring(0, cut);
    }

    /** Python 无花括号：按缩进确定 def 块结束行（0-based），空行与更深缩进行属于块内。 */
    private static int pythonBlockEnd(String[] lines, int start) {
        int baseIndent = indentOf(lines[start]);
        int last = start;
        for (int i = start + 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isBlank()) {
                continue;
            }
            if (indentOf(line) <= baseIndent) {
                break;
            }
            last = i;
        }
        return last;
    }

    private static int indentOf(String line) {
        int n = 0;
        while (n < line.length() && (line.charAt(n) == ' ' || line.charAt(n) == '\t')) {
            n++;
        }
        return n;
    }

    /** Kotlin 表达式体函数（fun f() = expr）没有花括号，声明行即完整块；含 `{...}` 体时仍走括号配对。 */
    private static boolean isKotlinExpressionBody(String line) {
        int depth = 0;
        boolean sawEq = false;
        boolean quote = false;
        for (int p = 0; p < line.length(); p++) {
            char c = line.charAt(p);
            if (quote) {
                if (c == '\\') {
                    p++;
                } else if (c == '"') {
                    quote = false;
                }
                continue;
            }
            if (c == '"') {
                quote = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (c == '{' && depth == 0) {
                return false;
            } else if (c == '=' && depth == 0 && p > 0 && line.charAt(p - 1) != '!' && line.charAt(p - 1) != '<'
                    && line.charAt(p - 1) != '>' && line.charAt(p - 1) != '=') {
                sawEq = true;
            }
        }
        return sawEq;
    }

    /** 从声明行起做括号配对，返回块结束行（0-based）；无花括号的声明按分号/文件尾收口。 */
    static int codeBlockEnd(String[] lines, int start) {
        int depth = 0;
        boolean seen = false;
        boolean blockComment = false;
        for (int i = start; i < lines.length; i++) {
            String line = lines[i];
            char quote = 0;
            for (int p = 0; p < line.length(); p++) {
                char c = line.charAt(p);
                char next = p + 1 < line.length() ? line.charAt(p + 1) : 0;
                if (blockComment) {
                    if (c == '*' && next == '/') {
                        blockComment = false;
                        p++;
                    }
                    continue;
                }
                if (quote != 0) {
                    if (c == '\\') {
                        p++;
                    } else if (c == quote) {
                        quote = 0;
                    }
                    continue;
                }
                if (c == '/' && next == '/') {
                    break;
                }
                if (c == '/' && next == '*') {
                    blockComment = true;
                    p++;
                    continue;
                }
                if (c == '"' || c == '`') {
                    quote = c;
                    continue;
                }
                if (c == '\'') {
                    // 只有形如 'a'/'\n' 的字符字面量才进入引号态；Rust 生命周期 &'static 不能误吞后续花括号
                    if (isCharLiteral(line, p)) {
                        quote = c;
                    }
                    continue;
                }
                if (c == '{') {
                    depth++;
                    seen = true;
                } else if (c == '}') {
                    depth--;
                    if (seen && depth <= 0) {
                        return i;
                    }
                }
            }
            if (!seen && line.stripTrailing().endsWith(";")) {
                return i;
            }
        }
        return lines.length - 1;
    }

    /** 单引号字符字面量判定：'a' 或 '\n' / '\'' 这类转义；其他单引号（Rust 生命周期）按普通字符处理。 */
    private static boolean isCharLiteral(String line, int p) {
        if (p + 2 < line.length() && line.charAt(p + 1) != '\\' && line.charAt(p + 2) == '\'') {
            return true;
        }
        return p + 3 < line.length() && line.charAt(p + 1) == '\\' && line.charAt(p + 3) == '\'';
    }

    private static String symHeaderOf(SymbolIndex.Symbol s) {
        String owner = s.owner() == null ? "" : s.owner().strip();
        String name = owner.isEmpty() || owner.equals(s.name()) ? s.name() : owner + "." + s.name();
        return "[sym] " + name + "\n";
    }

    /** chunk 头标注所属类型/方法，让向量命中携带结构语义（如 [sym] ModelRouter.decide）。 */
    private static String symHeader(List<SymbolIndex.Symbol> fileSyms, int line) {
        SymbolIndex.Symbol s = SymbolIndex.enclosing(fileSyms, line);
        if (s == null || s.name() == null || s.name().isBlank()) {
            return "";
        }
        String owner = s.owner() == null ? "" : s.owner().strip();
        String name = owner.isEmpty() || owner.equals(s.name()) ? s.name() : owner + "." + s.name();
        return "[sym] " + name + "\n";
    }

    private static Chunk withVec(Chunk c, float[] vec) {
        return new Chunk(c.path(), c.mtime(), c.size(), c.chunkId(), c.line(), c.endLine(), c.text(), c.hash(), vec);
    }

    /** 内容 hash 未变时复用旧向量，仅刷新 mtime/size 元数据。 */
    private static Chunk withMeta(Chunk c, long[] meta) {
        return new Chunk(c.path(), meta[0], meta[1], c.chunkId(), c.line(), c.endLine(), c.text(), c.hash(), c.vec());
    }

    private static String append(String note, String more) {
        return note == null || note.isBlank() ? more : note + "；" + more;
    }

    private void persist(Path dir, Snapshot snap) throws Exception {
        Files.createDirectories(dir);
        StringBuilder jsonl = new StringBuilder();
        for (Chunk c : snap.chunks()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("path", c.path());
            o.put("mtime", c.mtime());
            o.put("size", c.size());
            o.put("chunk_id", c.chunkId());
            o.put("line", c.line());
            o.put("end_line", c.endLine());
            o.put("text", c.text());
            o.put("hash", c.hash());
            List<Float> vec = new ArrayList<>(c.vec().length);
            for (float v : c.vec()) {
                vec.add(v);
            }
            o.put("vec", vec);
            jsonl.append(Json.write(o)).append('\n');
        }
        atomicWrite(dir.resolve("vectors.jsonl"), jsonl.toString());
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("format", FORMAT);
        meta.put("embedder", snap.embedder());
        meta.put("built_at", snap.builtAt());
        meta.put("files", snap.files());
        atomicWrite(dir.resolve("meta.json"), Json.write(meta));
    }

    private static void atomicWrite(Path file, String content) throws Exception {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        /* 源码里可能存在孤立 UTF-16 代理字符（非法编码/半截多字节），
           Files.writeString 的严格编码器会抛 "Input length = 1"；getBytes 用替换字符兜底。 */
        Files.write(tmp, content.getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @SuppressWarnings("unchecked")
    private Snapshot load(Path dir) {
        try {
            Path metaFile = dir.resolve("meta.json");
            Path vecFile = dir.resolve("vectors.jsonl");
            if (!Files.exists(metaFile) || !Files.exists(vecFile)) {
                return Snapshot.empty();
            }
            Map<String, Object> meta = Json.readMap(Files.readString(metaFile));
            Object format = meta.get("format");
            if (!FORMAT.equals(format)) {
                log.info("index format mismatch dir={} found={} expect={} (rebuild)", dir, format, FORMAT);
                return Snapshot.empty();
            }
            String embedder = meta.get("embedder") instanceof String s ? s : "";
            long builtAt = meta.get("built_at") instanceof Number n ? n.longValue() : 0L;
            Map<String, long[]> files = new LinkedHashMap<>();
            if (meta.get("files") instanceof Map<?, ?> fm) {
                for (Map.Entry<?, ?> e : fm.entrySet()) {
                    if (e.getKey() instanceof String k && e.getValue() instanceof List<?> l && l.size() == 2
                            && l.get(0) instanceof Number m0 && l.get(1) instanceof Number m1) {
                        files.put(k, new long[]{m0.longValue(), m1.longValue()});
                    }
                }
            }
            List<Chunk> chunks = new ArrayList<>();
            for (String line : Files.readAllLines(vecFile, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                Map<String, Object> o = Json.readMap(line);
                if (!(o.get("path") instanceof String path) || !(o.get("vec") instanceof List<?> vl) || vl.isEmpty()) {
                    continue;
                }
                float[] vec = new float[vl.size()];
                for (int i = 0; i < vl.size(); i++) {
                    vec[i] = vl.get(i) instanceof Number n ? n.floatValue() : 0f;
                }
                int lineNo = o.get("line") instanceof Number n ? n.intValue() : 1;
                chunks.add(new Chunk(path,
                        o.get("mtime") instanceof Number n ? n.longValue() : 0L,
                        o.get("size") instanceof Number n ? n.longValue() : 0L,
                        o.get("chunk_id") instanceof Number n ? n.intValue() : 0,
                        lineNo,
                        o.get("end_line") instanceof Number n ? n.intValue() : lineNo,
                        o.get("text") instanceof String s ? s : "",
                        o.get("hash") instanceof String s ? s : "", vec));
            }
            return new Snapshot(List.copyOf(chunks), Map.copyOf(files), embedder, builtAt, null, "");
        } catch (Exception e) {
            log.warn("index load fail dir={} msg={} (treat as empty)", dir, e.getMessage());
            return Snapshot.empty();
        }
    }
}