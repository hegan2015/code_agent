package com.codeagent.index;

import com.codeagent.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 模块知识卡：按路径首段把工作区文件归入模块，汇总语言构成、关键类型与入口文件。
 * 让模型先看「有哪些模块、各管什么」，再决定读哪个文件，减少盲目遍历。
 * 结果按工作区缓存 60s，并导出到 .codeagent/knowledge/&lt;hash&gt;/modules.json 供排查。
 */
@Component
public class ModuleIndex {

    private static final Logger log = LoggerFactory.getLogger(ModuleIndex.class);

    private static final long TTL_MS = 60_000;
    private static final int KEY_TYPES_CAP = 8;
    private static final int LANG_CAP = 4;
    private static final Set<String> NOT_MODULES = Set.of("src", "docs", "doc", "test", "tests", "scripts", "config");

    /** 一个模块的静态画像。 */
    public record Card(String name, int files, int tests, Map<String, Integer> languages,
                       List<String> keyTypes, List<String> entries) {
    }

    private record Cache(long builtAt, List<Card> cards) {
    }

    private final SymbolIndex symbols;
    private final Map<String, Cache> caches = new ConcurrentHashMap<>();

    public ModuleIndex(SymbolIndex symbols) {
        this.symbols = symbols;
    }

    public List<Card> cards(Path workspace) {
        String key = workspace.toAbsolutePath().normalize().toString();
        Cache c = caches.get(key);
        if (c != null && System.currentTimeMillis() - c.builtAt() < TTL_MS) {
            return c.cards();
        }
        synchronized (this) {
            c = caches.get(key);
            if (c != null && System.currentTimeMillis() - c.builtAt() < TTL_MS) {
                return c.cards();
            }
            List<Card> built = build(workspace);
            caches.put(key, new Cache(System.currentTimeMillis(), built));
            export(workspace, built);
            return built;
        }
    }

    /** 文件所属模块：路径首段；根级文件与 src/ 下文件归入 (root)。 */
    public static String moduleOf(String rel) {
        String p = rel.replace('\\', '/');
        int slash = p.indexOf('/');
        if (slash <= 0) {
            return "(root)";
        }
        String first = p.substring(0, slash);
        return NOT_MODULES.contains(first.toLowerCase(Locale.ROOT)) ? "(root)" : first;
    }

    private List<Card> build(Path workspace) {
        Map<String, int[]> fileCounts = new LinkedHashMap<>();
        Map<String, Map<String, Integer>> langs = new LinkedHashMap<>();
        Map<String, List<String>> entries = new LinkedHashMap<>();
        Map<String, Integer> testCounts = new LinkedHashMap<>();
        for (Path f : IndexFiles.collect(workspace)) {
            String rel = workspace.relativize(f).toString().replace('\\', '/');
            String mod = moduleOf(rel);
            fileCounts.computeIfAbsent(mod, k -> new int[1])[0]++;
            String name = f.getFileName().toString();
            String ext = extOf(name);
            if (!ext.isEmpty()) {
                langs.computeIfAbsent(mod, k -> new LinkedHashMap<>()).merge(ext, 1, Integer::sum);
            }
            if (isTestPath(rel)) {
                testCounts.merge(mod, 1, Integer::sum);
            }
            if (isEntry(name)) {
                entries.computeIfAbsent(mod, k -> new ArrayList<>()).add(rel);
            }
        }
        Map<String, LinkedHashSet<String>> types = new LinkedHashMap<>();
        for (SymbolIndex.Symbol s : symbols.snapshot(workspace)) {
            if (!isTypeKind(s.kind()) || (!s.owner().isBlank() && !s.owner().equals(s.name()))) {
                continue;
            }
            String mod = moduleOf(s.path());
            LinkedHashSet<String> set = types.computeIfAbsent(mod, k -> new LinkedHashSet<>());
            if (set.size() < KEY_TYPES_CAP) {
                set.add(s.name());
            }
        }
        List<Card> cards = new ArrayList<>();
        for (Map.Entry<String, int[]> e : fileCounts.entrySet()) {
            String mod = e.getKey();
            List<Map.Entry<String, Integer>> langList = new ArrayList<>(
                    langs.getOrDefault(mod, Map.of()).entrySet());
            langList.sort(Map.Entry.<String, Integer>comparingByValue().reversed()
                    .thenComparing(Map.Entry.comparingByKey()));
            Map<String, Integer> topLangs = new LinkedHashMap<>();
            for (Map.Entry<String, Integer> le : langList) {
                if (topLangs.size() >= LANG_CAP) {
                    break;
                }
                topLangs.put(le.getKey(), le.getValue());
            }
            List<String> entryList = entries.getOrDefault(mod, List.of());
            cards.add(new Card(mod, e.getValue()[0], testCounts.getOrDefault(mod, 0), topLangs,
                    List.copyOf(types.getOrDefault(mod, new LinkedHashSet<>())),
                    entryList.size() > 5 ? entryList.subList(0, 5) : entryList));
        }
        cards.sort(Comparator.comparingInt(Card::files).reversed().thenComparing(Card::name));
        return List.copyOf(cards);
    }

    /** 导出为 JSON（尽力而为，失败不影响检索）。 */
    private static void export(Path workspace, List<Card> cards) {
        try {
            String hash = Integer.toHexString(workspace.toAbsolutePath().normalize().toString().hashCode());
            Path dir = workspace.resolve(".codeagent/knowledge").resolve(hash);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("modules.json"), Json.write(cards));
        } catch (Exception e) {
            log.debug("module index export fail workspace={} msg={}", workspace, e.getMessage());
            // 只读工作区或磁盘错误时跳过导出
        }
    }

    private static boolean isTestPath(String rel) {
        String p = rel.toLowerCase(Locale.ROOT);
        return p.contains("/src/test/") || p.startsWith("test/") || p.contains("/tests/")
                || p.endsWith("test.java") || p.endsWith("test.ts") || p.endsWith("test.tsx")
                || p.endsWith("_test.go") || p.endsWith("_test.py") || p.startsWith("test_");
    }

    private static boolean isEntry(String fileName) {
        String n = fileName.toLowerCase(Locale.ROOT);
        return n.endsWith("application.java") || n.equals("main.go") || n.equals("main.py")
                || n.equals("main.rs") || n.equals("index.ts") || n.equals("index.js")
                || n.equals("app.tsx") || n.equals("app.ts") || n.equals("main.ts")
                || n.equals("main.tsx") || n.equals("app.js") || n.equals("main.js");
    }

    private static boolean isTypeKind(String kind) {
        return "class".equals(kind) || "interface".equals(kind) || "enum".equals(kind)
                || "record".equals(kind) || "type".equals(kind);
    }

    private static String extOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot <= 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
