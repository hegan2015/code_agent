package com.codeagent.agent;

import com.codeagent.index.FileIndex;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 引用真实性校验：最终答复里提到的文件（及其行号）必须真实存在。
 * 缺失项进结果 citations.missing 并广播 citation_warning，宿主不擅自改写答复。
 */
final class CitationVerifier {

    private static final Pattern CITATION_PATTERN = Pattern.compile(
            "([A-Za-z0-9_./\\-]+\\.(?:java|kt|py|js|ts|tsx|jsx|go|rs|c|cc|cpp|h|md|json|ya?ml"
                    + "|xml|sh|properties|html|css))"
                    + "(?::(\\d{1,6})|#L(\\d{1,6}))?(?![A-Za-z0-9_])");
    private static final int MAX_CITATIONS = 20;
    /** 证据锚点条目：`path:line #8位hex`（或 `path:line #?`，哈希不可用）。 */
    private static final Pattern ANCHOR_ENTRY = Pattern.compile("^(.+):(\\d+)\\s+(#[0-9A-Fa-f]+)$");
    /** 证据锚点键（存入 session.extra 的 "evidence_anchors"）。 */
    private static final String ANCHOR_KEY = "evidence_anchors";
    private static final String STALE_SUFFIX = "（文件在证据采集后已变更，引用需重读确认）";
    private static final Pattern CONTEXT_WORD = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{2,}");
    /** 引用上下文里的常见英文虚词：不是代码词，拿它们做相容校验会误杀真实引用。 */
    private static final Set<String> CONTEXT_STOPWORDS = Set.of(
            "the", "and", "for", "see", "with", "from", "this", "that", "line", "file", "http", "https");

    private final FileIndex fileIndex;

    CitationVerifier(FileIndex fileIndex) {
        this.fileIndex = fileIndex;
    }

    Map<String, Object> summary(AgentSession s, String text) {
        int total = 0;
        int verified = 0;
        List<String> missing = new ArrayList<>();
        List<String> stale = new ArrayList<>();
        Map<Path, Integer> lineCounts = new HashMap<>();
        Map<Path, String> hashCache = new HashMap<>();
        Map<String, String> anchorHashes = anchorHashes(s);
        if (text != null && !text.isBlank()) {
            Set<String> seen = new HashSet<>();
            Matcher m = CITATION_PATTERN.matcher(text);
            while (m.find() && total < MAX_CITATIONS) {
                if (m.start() > 0 && text.charAt(m.start() - 1) == ':') {
                    continue;
                }
                String rel = m.group(1).replaceFirst("^\\./", "");
                int line = m.group(2) != null ? Integer.parseInt(m.group(2))
                        : m.group(3) != null ? Integer.parseInt(m.group(3)) : 0;
                String key = line > 0 ? rel + ":" + line : rel;
                if (!seen.add(key)) {
                    continue;
                }
                total++;
                if (staleByAnchor(s, rel, anchorHashes, hashCache)) {
                    // 证据采集后文件已变更：不计 verified 也不进 missing（不触发 citationFixNudge），单列 stale 供上层提示
                    stale.add(key + STALE_SUFFIX);
                    continue;
                }
                String context = text.substring(Math.max(0, m.start() - 80),
                        Math.min(text.length(), m.end() + 80));
                if (exists(s, rel, line, lineCounts, contextKeywords(context, rel))) {
                    verified++;
                } else {
                    missing.add(key);
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("verified", verified);
        out.put("missing", missing);
        out.put("stale", stale);
        return out;
    }

    /**
     * 引用文件在压缩时点的证据锚点里存在、且当前文件 shortHash 与之不同 → 该引用已失效。
     * 文件已不存在、锚点哈希为 #? 或无法比对时返回 false，交回原有 exists/lineOk 校验（不存在仍按 missing）。
     */
    private boolean staleByAnchor(AgentSession s, String rel, Map<String, String> anchorHashes,
                                  Map<Path, String> hashCache) {
        if (anchorHashes.isEmpty()) {
            return false;
        }
        String expected = anchorHashes.get(normalizeRel(rel));
        if (expected == null) {
            return false;
        }
        Path current = resolveExisting(s, rel);
        if (current == null) {
            return false;
        }
        String now = hashCache.computeIfAbsent(current, CitationVerifier::shortHash);
        if (now == null || "#?".equals(now)) {
            return false;
        }
        return !now.equalsIgnoreCase(expected);
    }

    /** 解析 evidence_anchors：path → 压缩时点哈希（取该 path 第一条有效锚点，忽略 #?）。 */
    private static Map<String, String> anchorHashes(AgentSession s) {
        Map<String, String> out = new HashMap<>();
        Object raw = s.extra == null ? null : s.extra.get(ANCHOR_KEY);
        if (!(raw instanceof List<?> list)) {
            return out;
        }
        for (Object o : list) {
            if (!(o instanceof String str)) {
                continue;
            }
            Matcher m = ANCHOR_ENTRY.matcher(str.trim());
            if (!m.matches()) {
                continue;
            }
            String hash = m.group(3);
            if (hash == null || hash.isEmpty() || "#?".equals(hash)) {
                continue;
            }
            String path = normalizeRel(m.group(1));
            if (!path.isEmpty()) {
                out.putIfAbsent(path, hash);
            }
        }
        return out;
    }

    private static String normalizeRel(String rel) {
        return rel.replace('\\', '/').replaceFirst("^\\./", "");
    }

    /** 当前工作区/附加目录/唯一索引命中里真实存在的文件；不存在返回 null。 */
    private Path resolveExisting(AgentSession s, String rel) {
        Path direct = s.root().resolve(rel).normalize();
        if (direct.startsWith(s.root()) && Files.isRegularFile(direct)) {
            return direct;
        }
        for (Path r : s.additionalDirectories) {
            Path p = r.resolve(rel).normalize();
            if (p.startsWith(r) && Files.isRegularFile(p)) {
                return p;
            }
        }
        if (!rel.contains("/")) {
            Path hit = uniqueIndexHit(s, rel);
            if (hit != null && Files.isRegularFile(hit)) {
                return hit;
            }
        }
        return null;
    }

    /** 文件前 64KB 的 SHA-256 前 8 位（与 ContextManager.shortHash 同一算法，本地复制避免跨包依赖）。 */
    private static String shortHash(Path file) {
        try (var in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(64 * 1024);
            byte[] d = MessageDigest.getInstance("SHA-256").digest(head);
            StringBuilder sb = new StringBuilder("#");
            for (int i = 0; i < 4; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return "#?";
        }
    }

    private boolean exists(AgentSession s, String rel, int line, Map<Path, Integer> lineCounts,
                           Set<String> keywords) {
        Path direct = s.root().resolve(rel).normalize();
        if (direct.startsWith(s.root()) && lineOk(direct, line, lineCounts, keywords)) {
            return true;
        }
        for (Path r : s.additionalDirectories) {
            Path p = r.resolve(rel).normalize();
            if (p.startsWith(r) && lineOk(p, line, lineCounts, keywords)) {
                return true;
            }
        }
        if (!rel.contains("/")) {
            /* 裸文件名：索引唯一命中才算真；重名多命中无法确定引用的是哪个，按 missing 处理（宁误报不假真） */
            Path hit = uniqueIndexHit(s, rel);
            if (hit != null && lineOk(hit, line, lineCounts, keywords)) {
                return true;
            }
        }
        return false;
    }

    /** 索引里按文件名精确后缀匹配；0 或 ≥2 个命中都返回 null（多命中=引用含糊）。 */
    private Path uniqueIndexHit(AgentSession s, String rel) {
        Path found = null;
        // 放大搜索窗口：默认 3 条会把窗口外的同名文件截掉，把「多命中」误判成「唯一」
        for (Map<String, Object> hit : fileIndex.search(s.root(), rel, 64)) {
            String hp = String.valueOf(hit.get("path"));
            if (Boolean.FALSE.equals(hit.get("dir")) && (hp.equals(rel) || hp.endsWith("/" + rel))) {
                if (found != null) {
                    return null;
                }
                found = s.root().resolve(hp);
            }
        }
        return found;
    }

    /**
     * 现有结构没有逐行内容哈希/anchors，行号校验退化为弱校验：行存在、非空，
     * 且与引用上下文的代码词相容。只取形似代码标识符的词（下划线/数字/驼峰/长词），
     * 过滤路径词与英文虚词；纯中文上下文取不到词时只查非空——宁松勿误杀真实引用。
     */
    private static Set<String> contextKeywords(String context, String rel) {
        Set<String> pathWords = new HashSet<>(List.of(rel.toLowerCase().split("[^a-z0-9]+")));
        Set<String> out = new LinkedHashSet<>();
        Matcher m = CONTEXT_WORD.matcher(context);
        while (m.find()) {
            String w = m.group();
            String lower = w.toLowerCase();
            if (pathWords.contains(lower) || CONTEXT_STOPWORDS.contains(lower)) {
                continue;
            }
            boolean codeLike = w.contains("_") || w.matches(".*[a-z][A-Z].*")
                    || w.matches(".*\\d.*") || w.length() >= 6;
            if (codeLike) {
                out.add(lower);
            }
        }
        return out;
    }

    private static boolean lineOk(Path p, int line, Map<Path, Integer> counts, Set<String> keywords) {
        if (!Files.isRegularFile(p)) {
            return false;
        }
        if (line <= 0) {
            return true;
        }
        int n = counts.computeIfAbsent(p, k -> {
            try {
                if (Files.size(k) > 2_000_000) {
                    return Integer.MAX_VALUE;
                }
                try (var lines = Files.lines(k)) {
                    return (int) Math.min(Integer.MAX_VALUE, lines.count());
                }
            } catch (Exception e) {
                return 0;
            }
        });
        if (line > n) {
            return false;
        }
        String content;
        try (var lines = Files.lines(p)) {
            content = lines.skip(line - 1L).findFirst().orElse("");
        } catch (Exception e) {
            return false;
        }
        // 空行当不了证据锚点；有上下文代码词时还须与该行内容相容（弱校验边界见 contextKeywords）
        if (content.isBlank()) {
            return false;
        }
        if (keywords.isEmpty()) {
            return true;
        }
        String lower = content.toLowerCase();
        return keywords.stream().anyMatch(lower::contains);
    }
}
