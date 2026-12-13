package com.codeagent.agent;

import com.codeagent.index.FileIndex;

import java.nio.file.Files;
import java.nio.file.Path;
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
            "([A-Za-z0-9_./\\-]+\\.(?:java|kt|py|js|ts|tsx|jsx|go|rs|c|cc|cpp|h|md|json|ya?ml|xml|sh|properties|html|css))"
                    + "(?::(\\d{1,6})|#L(\\d{1,6}))?(?![A-Za-z0-9_])");
    private static final int MAX_CITATIONS = 20;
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
        Map<Path, Integer> lineCounts = new HashMap<>();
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
        return out;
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
