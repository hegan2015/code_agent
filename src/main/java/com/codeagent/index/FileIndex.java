package com.codeagent.index;

import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本地文件名索引：工作区递归清单缓存（TTL 30s），供文件树 / 文件名搜索使用。
 * 不跟随符号链接；跳过依赖与构建目录；条目上限防超大仓库拖垮内存。
 */
@Component
public class FileIndex {

    private static final Logger log = LoggerFactory.getLogger(FileIndex.class);

    private static final long TTL_MS = 30_000;
    private static final int MAX_ENTRIES = 20_000;
    private static final Set<String> SKIP_DIRS = Set.of(
            ".git", "node_modules", "target", "build", "dist", ".idea", ".gradle",
            "__pycache__", "venv", ".venv", ".next", ".cache");

    public record Entry(String rel, boolean dir, long size) {
    }

    private record Cache(long builtAt, List<Entry> entries, boolean truncated) {
    }

    private final Map<String, Cache> caches = new ConcurrentHashMap<>();
    private final Map<String, Object> buildLocks = new ConcurrentHashMap<>();

    /** 只按工作区单飞：不同工作区的目录遍历不再被同一个全局锁串行化。 */
    public Cache snapshot(Path workspace) {
        String key = workspace.toAbsolutePath().normalize().toString();
        Cache c = caches.get(key);
        if (c != null && System.currentTimeMillis() - c.builtAt() < TTL_MS) {
            return c;
        }
        Object lock = buildLocks.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            c = caches.get(key);
            if (c != null && System.currentTimeMillis() - c.builtAt() < TTL_MS) {
                return c;
            }
            return build(workspace, key);
        }
    }

    private Cache build(Path workspace, String key) {
        List<Entry> entries = new ArrayList<>();
        boolean[] truncated = {false};
        try {
            Files.walkFileTree(workspace, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                    if (dir.equals(workspace)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String n = dir.getFileName().toString();
                    return SKIP_DIRS.contains(n) || n.startsWith(".")
                            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes a) {
                    if (entries.size() >= MAX_ENTRIES) {
                        truncated[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    entries.add(new Entry(workspace.relativize(file).toString(), false, a.size()));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException e) {
                    if (!dir.equals(workspace) && entries.size() < MAX_ENTRIES) {
                        entries.add(new Entry(workspace.relativize(dir).toString(), true, 0));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception e) {
            log.debug("file index walk interrupted workspace={} entries={} msg={}",
                    workspace, entries.size(), e.getMessage());
        }
        entries.sort(Comparator.comparing(Entry::rel));
        Cache fresh = new Cache(System.currentTimeMillis(), List.copyOf(entries), truncated[0]);
        caches.put(key, fresh);
        log.debug("file index built workspace={} entries={} truncated={}", key, entries.size(), truncated[0]);
        return fresh;
    }

    public void invalidate(Path workspace) {
        caches.remove(workspace.toAbsolutePath().normalize().toString());
    }

    /** 文件名子串搜索（大小写不敏感），文件优先、路径短优先。 */
    public List<Map<String, Object>> search(Path workspace, String q, int limit) {
        String needle = q.toLowerCase();
        List<Entry> hits = new ArrayList<>();
        for (Entry e : snapshot(workspace).entries()) {
            if (e.rel().toLowerCase().contains(needle)) {
                hits.add(e);
            }
        }
        hits.sort(Comparator.comparing(Entry::dir).thenComparingInt(e -> e.rel().length())
                .thenComparing(Entry::rel));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Entry e : hits.subList(0, Math.min(limit, hits.size()))) {
            out.add(row(e));
        }
        return out;
    }

    /** 目录树：path 下 depth 层；depth 处的目录只给 dir 标记，前端按需再拉。 */
    public Map<String, Object> tree(Path workspace, String path, int depth) {
        String prefix = path == null || path.isBlank() ? "" : (path.endsWith("/") ? path : path + "/");
        Cache c = snapshot(workspace);
        Map<String, Node> roots = new LinkedHashMap<>();
        int[] budget = {2000};
        for (Entry e : c.entries()) {
            if (!e.rel().startsWith(prefix)) {
                continue;
            }
            String[] parts = e.rel().substring(prefix.length()).split("/");
            if (parts.length == 0 || parts[0].isEmpty() || parts.length > depth) {
                continue;
            }
            Map<String, Node> scope = roots;
            StringBuilder acc = new StringBuilder(prefix);
            for (int i = 0; i < parts.length; i++) {
                acc.append(parts[i]);
                boolean last = i == parts.length - 1;
                boolean isDir = !last || e.dir();
                Node node = scope.get(acc.toString());
                if (node == null) {
                    if (budget[0]-- <= 0) {
                        break;
                    }
                    node = new Node();
                    node.name = parts[i];
                    node.path = acc.toString();
                    node.dir = isDir;
                    node.size = last && !isDir ? e.size() : 0;
                    scope.put(node.path, node);
                }
                if (!last) {
                    scope = node.children;
                    acc.append('/');
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", prefix);
        out.put("depth", depth);
        out.put("children", render(roots));
        out.put("truncated", c.truncated());
        out.put("indexed_entries", c.entries().size());
        return out;
    }

    private static final class Node {
        String name;
        String path;
        boolean dir;
        long size;
        final Map<String, Node> children = new LinkedHashMap<>();
    }

    private List<Map<String, Object>> render(Map<String, Node> nodes) {
        List<Node> sorted = new ArrayList<>(nodes.values());
        sorted.sort(Comparator.comparing((Node n) -> !n.dir).thenComparing(n -> n.name));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Node n : sorted) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", n.name);
            m.put("path", n.path);
            m.put("dir", n.dir);
            if (n.dir) {
                m.put("children", render(n.children));
            } else {
                m.put("size", n.size);
            }
            out.add(m);
        }
        return out;
    }

    private Map<String, Object> row(Entry e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", e.rel());
        m.put("dir", e.dir());
        m.put("size", e.size());
        return m;
    }
}