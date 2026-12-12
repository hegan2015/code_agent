package com.codeagent.index;

import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.util.Json;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 每工作区一份向量索引，持久化在仓库外 {home}/index/&lt;ws-hash&gt;/；按 mtime+size 增量重建，线程安全。 */
@Component
public class VectorIndex {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VectorIndex.class);

    private static final int WINDOW_LINES = 40;
    private static final int STRIDE_LINES = 30;
    private static final int TEXT_CAP = 500;
    /** 结构感知分块：方法体上限与超长切段，避免整个类挤进一个 chunk。 */
    private static final int STRUCT_SPLIT_LINES = 120;
    private static final int STRUCT_TEXT_CAP = 1400;
    private static final int STRUCT_MAX_CHUNKS = 400;
    /** 索引格式版本：chunk 文本结构变化时递增，旧磁盘索引整体重建。 */
    private static final String FORMAT = "v3";

    private final AppProps props;
    private final SettingsStore settings;
    private final SymbolIndex symbols;
    private final ConcurrentHashMap<String, Ws> byHash = new ConcurrentHashMap<>();
    private volatile RemoteEmbedder cachedRemote;
    private volatile String cachedRemoteSig = "";

    public VectorIndex(AppProps props, SettingsStore settings, SymbolIndex symbols) {
        this.props = props;
        this.settings = settings;
        this.symbols = symbols;
    }

    public record Chunk(String path, long mtime, long size, int chunkId, int line, String text, float[] vec) {
    }

    public record Hit(String path, double score, String snippet, int line) {
    }

    public record Status(boolean enabled, String embedder, int files, int chunks, long builtAt, String note) {
    }

    private record Snapshot(List<Chunk> chunks, Map<String, long[]> files, String embedder, long builtAt,
                            Embedder engine, String note) {

        static Snapshot empty() {
            return new Snapshot(List.of(), Map.of(), "", 0L, null, "");
        }
    }

    private record Resolved(Embedder embedder, String note) {
    }

    private static final class Ws {
        final Object lock = new Object();
        volatile boolean loaded;
        volatile Snapshot snap = Snapshot.empty();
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
        Path dir = dir(workspace);
        synchronized (ws.lock) {
            if (!ws.loaded) {
                ws.snap = load(dir);
                ws.loaded = true;
            }
            Snapshot old = ws.snap;
            Resolved r = resolveEmbedder(workspace);
            Embedder emb = r.embedder();
            Map<String, long[]> files = scan(workspace);
            boolean rebuild = !emb.name().equals(old.embedder());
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
                if (symsByPath == null) {
                    symsByPath = symbols.byPath(workspace);
                }
                fresh.addAll(chunkFile(workspace.resolve(e.getKey()), e.getKey(), e.getValue(),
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
            Status st = toStatus(workspace, snap);
            if (rebuild || !fresh.isEmpty()) {
                log.info("index refresh workspace={} embedder={} files={} chunks={} rebuilt_chunks={} rebuild_all={} note={}",
                        workspace, st.embedder(), st.files(), st.chunks(), fresh.size(), rebuild,
                        st.note().isBlank() ? "-" : st.note());
            } else {
                log.debug("index refresh workspace={} files={} chunks={} no changes",
                        workspace, st.files(), st.chunks());
            }
            return st;
        }
    }

    /** 向量召回：embed query 后按余弦排序取 top-k；索引未就绪或 embed 失败抛 IllegalStateException。 */
    public List<Hit> search(Path workspace, String query, int k) {
        Ws ws = byHash.get(wsHash(workspace));
        Snapshot snap = ws == null ? null : ws.snap;
        if (snap == null || snap.engine() == null) {
            throw new IllegalStateException("向量索引未就绪，请先 refresh(workspace)");
        }
        float[] q = snap.engine().embed(query);
        double qn = 0;
        for (float x : q) {
            qn += (double) x * x;
        }
        qn = Math.sqrt(qn);
        if (qn == 0) {
            return List.of();
        }
        List<Hit> hits = new ArrayList<>();
        for (Chunk c : snap.chunks()) {
            if (c.vec() == null || c.vec().length != q.length) {
                continue;
            }
            double dot = 0;
            for (int i = 0; i < q.length; i++) {
                dot += (double) q[i] / qn * c.vec()[i];
            }
            if (dot > 0) {
                hits.add(new Hit(c.path(), Math.min(1.0, dot), c.text(), c.line()));
            }
        }
        hits.sort((a, b) -> Double.compare(b.score(), a.score()));
        return hits.size() > k ? new ArrayList<>(hits.subList(0, k)) : hits;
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

    private Resolved resolveEmbedder(Path workspace) {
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

    private Map<String, long[]> scan(Path workspace) {
        Map<String, long[]> files = new LinkedHashMap<>();
        for (Path f : IndexFiles.collect(workspace)) {
            try {
                files.put(workspace.relativize(f).toString(),
                        new long[]{Files.getLastModifiedTime(f).toMillis(), Files.size(f)});
            } catch (Exception ignored) {
                // 单文件属性读取失败跳过，不影响整体索引
            }
        }
        return files;
    }

    private List<Chunk> chunkFile(Path file, String rel, long[] meta, List<SymbolIndex.Symbol> fileSyms) {
        String text = IndexFiles.readTextOrNull(file);
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String[] lines = text.split("\n", -1);
        List<Chunk> structural = structuralChunks(rel, lines, fileSyms, meta);
        if (!structural.isEmpty()) {
            return structural;
        }
        return windowChunks(rel, lines, fileSyms, meta);
    }

    /**
     * 结构感知分块（Java/JS/TS）：按方法/函数体切 chunk，头顶仍带 [sym]，让召回落在具体方法；
     * 类声明/字段/导入等未覆盖区域回退滑窗。括号不配对或没有可调用符号时整体回退滑窗。
     */
    private List<Chunk> structuralChunks(String rel, String[] lines, List<SymbolIndex.Symbol> fileSyms, long[] meta) {
        boolean java = rel.endsWith(".java");
        boolean js = rel.endsWith(".ts") || rel.endsWith(".tsx") || rel.endsWith(".js") || rel.endsWith(".jsx")
                || rel.endsWith(".mjs") || rel.endsWith(".cjs");
        if (!java && !js) {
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
            int end = codeBlockEnd(lines, start);
            if (end < start) {
                end = start;
            }
            int len = end - start + 1;
            for (int off = 0; off < len; off += STRUCT_SPLIT_LINES - 10) {
                int to = Math.min(len, off + STRUCT_SPLIT_LINES);
                String body = join(lines, start + off, start + to).strip();
                if (!body.isEmpty()) {
                    out.add(new Chunk(rel, meta[0], meta[1], id++, start + off + 1,
                            symHeaderOf(s) + cap(body, STRUCT_TEXT_CAP), null));
                }
                if (to >= len || out.size() >= STRUCT_MAX_CHUNKS) {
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
            for (int st = i; st < runEnd; st += STRIDE_LINES) {
                int en = Math.min(runEnd, st + WINDOW_LINES);
                String body = join(lines, st, en).strip();
                if (meaningful(body)) {
                    out.add(new Chunk(rel, meta[0], meta[1], id++, st + 1,
                            symHeader(fileSyms, st + 1) + cap(body, TEXT_CAP), null));
                }
                if (en == runEnd || out.size() >= STRUCT_MAX_CHUNKS) {
                    break;
                }
            }
            i = runEnd;
        }
        return out;
    }

    private List<Chunk> windowChunks(String rel, String[] lines, List<SymbolIndex.Symbol> fileSyms, long[] meta) {
        List<Chunk> out = new ArrayList<>();
        int id = 0;
        for (int start = 0; start < lines.length; start += STRIDE_LINES) {
            int end = Math.min(lines.length, start + WINDOW_LINES);
            String body = join(lines, start, end).strip();
            if (!body.isEmpty()) {
                out.add(new Chunk(rel, meta[0], meta[1], id++, start + 1,
                        symHeader(fileSyms, start + 1) + cap(body, TEXT_CAP), null));
            }
            if (end == lines.length) {
                break;
            }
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
        return String.join("\n", java.util.Arrays.asList(lines).subList(from, Math.min(to, lines.length)));
    }

    private static String cap(String body, int limit) {
        if (body.length() <= limit) {
            return body;
        }
        /* 截断点落在代理对中间会产生孤立代理字符，UTF-8 严格编码直接失败（索引落盘 Input length = 1） */
        int cut = Character.isHighSurrogate(body.charAt(limit - 1)) ? limit - 1 : limit;
        return body.substring(0, cut);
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
                if (c == '"' || c == '\'' || c == '`') {
                    quote = c;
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
        return new Chunk(c.path(), c.mtime(), c.size(), c.chunkId(), c.line(), c.text(), vec);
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
            o.put("text", c.text());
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
                chunks.add(new Chunk(path,
                        o.get("mtime") instanceof Number n ? n.longValue() : 0L,
                        o.get("size") instanceof Number n ? n.longValue() : 0L,
                        o.get("chunk_id") instanceof Number n ? n.intValue() : 0,
                        o.get("line") instanceof Number n ? n.intValue() : 1,
                        o.get("text") instanceof String s ? s : "", vec));
            }
            return new Snapshot(List.copyOf(chunks), Map.copyOf(files), embedder, builtAt, null, "");
        } catch (Exception e) {
            log.warn("index load fail dir={} msg={} (treat as empty)", dir, e.getMessage());
            return Snapshot.empty();
        }
    }
}