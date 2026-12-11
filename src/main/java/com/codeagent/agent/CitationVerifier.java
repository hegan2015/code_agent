package com.codeagent.agent;

import com.codeagent.index.FileIndex;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
                if (exists(s, rel, line, lineCounts)) {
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

    private boolean exists(AgentSession s, String rel, int line, Map<Path, Integer> lineCounts) {
        Path direct = s.root().resolve(rel).normalize();
        if (direct.startsWith(s.root()) && lineOk(direct, line, lineCounts)) {
            return true;
        }
        for (Path r : s.additionalDirectories) {
            Path p = r.resolve(rel).normalize();
            if (p.startsWith(r) && lineOk(p, line, lineCounts)) {
                return true;
            }
        }
        if (!rel.contains("/")) {
            /* 裸文件名：走文件索引按名核对，命中即视为存在（行号只对直路径校验） */
            for (Map<String, Object> hit : fileIndex.search(s.root(), rel, 3)) {
                String hp = String.valueOf(hit.get("path"));
                if (Boolean.FALSE.equals(hit.get("dir")) && hp.endsWith("/" + rel)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean lineOk(Path p, int line, Map<Path, Integer> counts) {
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
        return line <= n;
    }
}
