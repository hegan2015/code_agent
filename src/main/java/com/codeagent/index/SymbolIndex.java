package com.codeagent.index;

import java.util.HashSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 符号索引：按行解析类型/方法与函数的定义，支持按名字定位定义与引用。
 * 轻量正则实现，不建 AST；单文件解析结果按 mtime+size 复用，工作区快照 TTL 30s。
 */
@Component
public class SymbolIndex {

    private static final Logger log = LoggerFactory.getLogger(SymbolIndex.class);

    private static final long TTL_MS = 30_000;
    private static final int MAX_SYMBOLS = 20_000;
    private static final int REF_FILE_BYTES_SCAN = 6_000_000;
    private static final int REF_HITS_CAP = 400;
    private static final int SNIPPET_CAP = 160;

    private static final Set<String> NOT_NAMES = Set.of(
            "if", "for", "while", "switch", "catch", "return", "new", "synchronized",
            "do", "else", "try", "throw", "assert", "yield", "case", "super", "this");

    private static final Pattern JAVA_TYPE = Pattern.compile(
            "(?<!@)\\b(class|interface|enum|record)\\s+([A-Za-z_$][\\w$]*)");
    private static final Pattern JAVA_METHOD = Pattern.compile(
            "^\\s*(?:(?:public|protected|private|static|final|abstract|synchronized|native|default|strictfp)\\s+)*"
                    + "(?:<[^(){};]*?>\\s*)?"
                    + "([A-Za-z_$][\\w$.]*(?:\\s*<[^(){};]*>)?(?:\\s*\\[\\])*)\\s+([A-Za-z_$][\\w$]*)\\s*\\(");
    private static final Pattern JAVA_CTOR = Pattern.compile(
            "^\\s*(?:public|protected|private)\\s+([A-Z][\\w$]*)\\s*\\(");

    private static final Pattern JS_TYPE = Pattern.compile("\\b(class|interface|enum)\\s+([A-Za-z_$][\\w$]*)");
    private static final Pattern TS_TYPE = Pattern.compile("\\btype\\s+([A-Za-z_$][\\w$]*)\\s*=");
    private static final Pattern JS_FUNCTION = Pattern.compile("\\bfunction\\s*\\*?\\s*([A-Za-z_$][\\w$]*)\\s*\\(");
    private static final Pattern JS_ARROW = Pattern.compile(
            "\\b(?:const|let|var)\\s+([A-Za-z_$][\\w$]*)\\s*=\\s*(?:async\\s*)?"
                    + "(?:function\\b|\\([^)]*\\)\\s*=>|[A-Za-z_$][\\w$]*\\s*=>)");

    private static final Pattern PY_TYPE = Pattern.compile("^\\s*class\\s+([A-Za-z_]\\w*)\\s*[:(]", Pattern.MULTILINE);
    private static final Pattern PY_DEF = Pattern.compile(
            "^\\s*(?:async\\s+)?def\\s+([A-Za-z_]\\w*)\\s*\\(", Pattern.MULTILINE);

    private static final Pattern GO_FUNC = Pattern.compile(
            "^\\s*func\\s+(?:\\([^)]*\\)\\s*)?([A-Za-z_]\\w*)\\s*\\(", Pattern.MULTILINE);
    private static final Pattern GO_TYPE = Pattern.compile(
            "^\\s*type\\s+([A-Za-z_]\\w*)\\s+(struct|interface)\\b", Pattern.MULTILINE);

    private static final Pattern RS_FN = Pattern.compile(
            "^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?(?:async\\s+)?(?:unsafe\\s+)?fn\\s+([A-Za-z_]\\w*)",
            Pattern.MULTILINE);
    private static final Pattern RS_TYPE = Pattern.compile(
            "^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?(struct|enum|trait)\\s+([A-Za-z_]\\w*)",
            Pattern.MULTILINE);

    private static final Pattern KT_FUN = Pattern.compile("\\bfun\\s+(?:<[^>]*>\\s*)?([A-Za-z_]\\w*)\\s*\\(");
    private static final Pattern KT_TYPE = Pattern.compile("\\b(class|interface|object)\\s+([A-Za-z_]\\w*)");

    private static final Pattern C_TYPE = Pattern.compile(
            "^\\s*(?:class|struct|enum)\\s+([A-Za-z_]\\w*)", Pattern.MULTILINE);
    /** C/C++ 函数/方法定义：返回类型可选、支持 Foo::bar 限定名、const/noexcept/override 与构造函数初始化列表。 */
    private static final Pattern C_FUNC = Pattern.compile(
            "(?m)^[ \\t]*(?!#)(?:[A-Za-z_][\\w:<>,*& \\t]*?[ \\t*&]+)?"
                    + "((?:[A-Za-z_]\\w*::)*)([A-Za-z_~]\\w*)\\s*\\([^;{}]*?\\)\\s*"
                    + "(?:const\\s*)?(?:noexcept(?:\\s*\\([^)]*\\))?\\s*)?(?:override\\s*)?(?:final\\s*)?"
                    + "(?::\\s*[^{};]+?)?\\{");
    private static final Set<String> C_NOT_NAMES = Set.of(
            "if", "for", "while", "switch", "catch", "return", "sizeof", "alignof", "decltype",
            "else", "do", "try", "throw", "assert", "static_assert", "defined", "new", "delete",
            "case", "goto", "using", "namespace", "template", "operator", "typeof", "__attribute__");

    /** 继承/实现关系：只在声明行上解析（多行声明按首行近似）。 */
    private static final Pattern REL_EXTENDS = Pattern.compile(
            "\\bextends\\s+([\\w$.\\s<>,]+?)(?=\\bimplements\\b|\\{|$)");
    private static final Pattern REL_IMPLEMENTS = Pattern.compile("\\bimplements\\s+([\\w$.\\s<>,]+?)(?=\\{|$)");

    /** 配置文件键：yml/properties/env/toml 的 key: 或 key=。 */
    private static final Pattern CFG_KEY = Pattern.compile("^\\s*([A-Za-z_][\\w.-]*)\\s*[:=]");

    public record Symbol(String name, String kind, String path, int line, String owner) {
    }

    public record Relation(String type, String target, String kind, String path, int line) {
    }

    public record Ref(String path, int line, String snippet) {
    }

    private record Parsed(long mtime, long size, List<Symbol> symbols, List<Relation> relations) {
    }

    private record Cache(long builtAt, List<Symbol> symbols, List<Relation> relations) {
    }

    private final Map<String, Cache> caches = new ConcurrentHashMap<>();
    private final Map<String, Long> watchGens = new ConcurrentHashMap<>();
    private final Map<String, Parsed> parsed = new ConcurrentHashMap<>();

    public List<Symbol> snapshot(Path workspace) {
        return snapshotCache(workspace).symbols();
    }

    private Cache snapshotCache(Path workspace) {
        String key = workspace.toAbsolutePath().normalize().toString();
        long gen = WorkspaceWatcher.generation(workspace);
        Cache c = caches.get(key);
        if (c != null && System.currentTimeMillis() - c.builtAt() < TTL_MS && watchGen(key) == gen) {
            return c;
        }
        synchronized (this) {
            c = caches.get(key);
            if (c != null && System.currentTimeMillis() - c.builtAt() < TTL_MS && watchGen(key) == gen) {
                return c;
            }
            return build(workspace, key, gen);
        }
    }

    private long watchGen(String key) {
        Long g = watchGens.get(key);
        return g == null ? -1L : g;
    }

    private Cache build(Path workspace, String key, long gen) {
        List<Symbol> all = new ArrayList<>();
        List<Relation> rels = new ArrayList<>();
        Map<String, Parsed> next = new HashMap<>();
        for (Path f : IndexFiles.collect(workspace)) {
            if (all.size() >= MAX_SYMBOLS) {
                break;
            }
            String fileKey = f.toAbsolutePath().normalize().toString();
            long mtime;
            long size;
            try {
                mtime = Files.getLastModifiedTime(f).toMillis();
                size = Files.size(f);
            } catch (Exception e) {
                log.debug("symbol index stat fail file={} msg={}", f, e.getMessage());
                continue;
            }
            Parsed prev = parsed.get(fileKey);
            Parsed cur = prev != null && prev.mtime() == mtime && prev.size() == size
                    ? prev : parse(f, workspace.relativize(f).toString(), mtime, size);
            next.put(fileKey, cur);
            all.addAll(cur.symbols());
            rels.addAll(cur.relations());
        }
        parsed.keySet().retainAll(next.keySet());
        parsed.putAll(next);
        if (all.size() > MAX_SYMBOLS) {
            all = new ArrayList<>(all.subList(0, MAX_SYMBOLS));
        }
        Cache cur = new Cache(System.currentTimeMillis(), List.copyOf(all), List.copyOf(rels));
        caches.put(key, cur);
        watchGens.put(key, gen);
        log.debug("symbol index built workspace={} symbols={} relations={}", key, all.size(), rels.size());
        return cur;
    }

    private Parsed parse(Path file, String rel, long mtime, long size) {
        String text = IndexFiles.readTextOrNull(file);
        if (text == null || text.isBlank()) {
            return new Parsed(mtime, size, List.of(), List.of());
        }
        String name = file.getFileName().toString();
        String lower = name.toLowerCase(Locale.ROOT);
        List<Symbol> out = new ArrayList<>();
        List<Relation> relations = new ArrayList<>();
        if (isConfigFile(lower)) {
            parseConfig(rel, text, out);
        } else if (lower.endsWith(".java")) {
            parseJava(rel, text, out, relations);
        } else if (lower.endsWith(".js") || lower.endsWith(".jsx") || lower.endsWith(".ts") || lower.endsWith(".tsx")
                || lower.endsWith(".mjs") || lower.endsWith(".cjs")) {
            parseJs(rel, text, out, relations);
        } else if (lower.endsWith(".py")) {
            int[] starts = lineStarts(text);
            addMatches(out, rel, text, PY_TYPE, 1, "class", starts);
            addMatches(out, rel, text, PY_DEF, 1, "function", starts);
        } else if (lower.endsWith(".go")) {
            int[] starts = lineStarts(text);
            addMatches(out, rel, text, GO_FUNC, 1, "function", starts);
            addMatches(out, rel, text, GO_TYPE, 1, "type", starts);
        } else if (lower.endsWith(".rs")) {
            int[] starts = lineStarts(text);
            addMatches(out, rel, text, RS_FN, 1, "function", starts);
            addMatches(out, rel, text, RS_TYPE, 2, "type", starts);
        } else if (lower.endsWith(".kt") || lower.endsWith(".kts")) {
            int[] starts = lineStarts(text);
            addMatches(out, rel, text, KT_FUN, 1, "function", starts);
            addMatches(out, rel, text, KT_TYPE, 2, "class", starts);
        } else if (lower.endsWith(".c") || lower.endsWith(".h") || lower.endsWith(".cpp")
                || lower.endsWith(".hpp") || lower.endsWith(".cc")) {
            parseC(rel, text, out);
        }
        return new Parsed(mtime, size, List.copyOf(out), List.copyOf(relations));
    }

    private static boolean isConfigFile(String lower) {
        return lower.endsWith(".yml") || lower.endsWith(".yaml") || lower.endsWith(".properties")
                || lower.endsWith(".toml") || lower.endsWith(".env") || lower.endsWith(".ini");
    }

    /** C/C++ 解析：类型（class/struct/enum）+ 函数/方法定义（含 Foo::bar 限定名与构造函数初始化列表）。 */
    private static void parseC(String rel, String text, List<Symbol> out) {
        int[] starts = lineStarts(text);
        addMatches(out, rel, text, C_TYPE, 1, "type", starts);
        Matcher m = C_FUNC.matcher(text);
        Set<String> seen = new HashSet<>();
        while (m.find()) {
            String qualifier = m.group(1) == null ? "" : m.group(1);
            String name = m.group(2);
            if (name == null || name.isEmpty() || NOT_NAMES.contains(name) || C_NOT_NAMES.contains(name)) {
                continue;
            }
            // 全大写多为宏调用（TEST_F/TEST/BENCHMARK 等），不作为函数定义
            if (name.length() > 1 && name.equals(name.toUpperCase(Locale.ROOT))) {
                continue;
            }
            String owner = "";
            if (!qualifier.isEmpty()) {
                String q = qualifier.substring(0, qualifier.length() - 2);
                int p = q.lastIndexOf("::");
                owner = p >= 0 ? q.substring(p + 2) : q;
            }
            int line = lineOf(starts, m.start());
            if (seen.add(line + ":" + owner + ":" + name)) {
                out.add(new Symbol(name, "function", rel, line, owner));
            }
        }
    }

    /** 配置键按行解析：键值对里的 key 作为 config 符号，支持按名字定位「配置在哪定义」。 */
    private static void parseConfig(String rel, String text, List<Symbol> out) {
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String stripped = line.stripLeading();
            if (stripped.isEmpty() || stripped.startsWith("#") || stripped.startsWith("//")) {
                continue;
            }
            Matcher m = CFG_KEY.matcher(line);
            if (m.find()) {
                out.add(new Symbol(m.group(1), "config", rel, i + 1, ""));
            }
        }
    }

    private static void parseJava(String rel, String text, List<Symbol> out, List<Relation> rels) {
        String base = rel.substring(rel.lastIndexOf('/') + 1).replaceFirst("\\.java$", "");
        String[] lines = text.split("\n", -1);
        String owner = "";
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            Matcher t = JAVA_TYPE.matcher(line);
            boolean typeLine = t.find();
            if (typeLine) {
                owner = t.group(2);
                out.add(new Symbol(owner, t.group(1), rel, i + 1, ""));
                addRelations("java", t.group(1), rel, i + 1, line, rels);
            }
            Matcher m = JAVA_METHOD.matcher(line);
            if (!typeLine && m.find()) {
                String type = m.group(1).strip();
                String name = m.group(2);
                if (!NOT_NAMES.contains(name) && !NOT_NAMES.contains(type)
                        && !type.startsWith("@") && !line.stripLeading().startsWith("@")) {
                    out.add(new Symbol(name, "method", rel, i + 1, owner));
                }
            }
            Matcher c = JAVA_CTOR.matcher(line);
            if (c.find() && c.group(1).equals(base)) {
                out.add(new Symbol(base, "ctor", rel, i + 1, base));
            }
        }
    }

    private static void parseJs(String rel, String text, List<Symbol> out, List<Relation> rels) {
        int[] starts = lineStarts(text);
        Matcher t = JS_TYPE.matcher(text);
        while (t.find()) {
            int line = lineOf(starts, t.start());
            out.add(new Symbol(t.group(2), t.group(1), rel, line, ""));
            addRelations("js", t.group(1), rel, line, lineText(text, starts, line), rels);
        }
        Matcher tt = TS_TYPE.matcher(text);
        while (tt.find()) {
            out.add(new Symbol(tt.group(1), "type", rel, lineOf(starts, tt.start()), ""));
        }
        Matcher f = JS_FUNCTION.matcher(text);
        while (f.find()) {
            out.add(new Symbol(f.group(1), "function", rel, lineOf(starts, f.start()), ""));
        }
        Matcher a = JS_ARROW.matcher(text);
        while (a.find()) {
            out.add(new Symbol(a.group(1), "function", rel, lineOf(starts, a.start()), ""));
        }
    }

    private static String lineText(String text, int[] starts, int line) {
        int begin = starts[line - 1];
        int end = line < starts.length ? starts[line] - 1 : text.length();
        return text.substring(begin, Math.max(begin, end));
    }

    /** 从声明行抽取 extends/implements 目标；多继承与泛型按逗号拆分并剥掉泛型参数。 */
    private static void addRelations(String lang, String declKind, String rel, int line, String lineText,
                                     List<Relation> rels) {
        Matcher e = REL_EXTENDS.matcher(lineText);
        if (e.find()) {
            addRelTargets(rels, lang, "extends", declKind, rel, line, e.group(1));
        }
        Matcher im = REL_IMPLEMENTS.matcher(lineText);
        if (im.find()) {
            addRelTargets(rels, lang, "implements", declKind, rel, line, im.group(1));
        }
    }

    private static void addRelTargets(List<Relation> rels, String lang, String type, String declKind, String rel,
                                      int line, String group) {
        for (String part : group.split(",")) {
            String target = part.replaceAll("<[^>]*>", "").strip();
            if (!target.isEmpty() && target.matches("[\\w$.]+")) {
                rels.add(new Relation(type, target, declKind, rel, line));
            }
        }
    }

    private static void addMatches(List<Symbol> out, String rel, String text, Pattern p, int nameGroup,
                                   String kind, int[] starts) {
        Matcher m = p.matcher(text);
        while (m.find()) {
            out.add(new Symbol(m.group(nameGroup), kind, rel, lineOf(starts, m.start()), ""));
        }
    }

    /** 定义查询：精确 > 前缀 > 包含 > 分词全含；同名多定义按路径短优先。 */
    public List<Symbol> find(Path workspace, String query, int limit) {
        String q = query == null ? "" : query.strip();
        if (q.isEmpty() || limit <= 0) {
            return List.of();
        }
        String ql = q.toLowerCase(Locale.ROOT);
        List<String> parts = new ArrayList<>();
        for (String t : LocalTfidfEmbedder.tokenize(q)) {
            if (t.length() >= 2) {
                parts.add(t);
            }
            if (parts.size() >= 6) {
                break;
            }
        }
        List<Scored> hits = new ArrayList<>();
        for (Symbol s : snapshot(workspace)) {
            String nl = s.name().toLowerCase(Locale.ROOT);
            double score;
            if (nl.equals(ql)) {
                score = 100;
            } else if (nl.startsWith(ql)) {
                score = 80;
            } else if (ql.startsWith(nl) && nl.length() >= 4) {
                score = 70;
            } else if (nl.contains(ql)) {
                score = 55;
            } else if (ql.contains(nl) && nl.length() >= 4) {
                score = 50;
            } else if (!parts.isEmpty() && parts.stream().allMatch(nl::contains)) {
                score = 40;
            } else {
                continue;
            }
            hits.add(new Scored(s, score));
        }
        hits.sort(Comparator.comparingDouble((Scored s) -> -s.score())
                .thenComparingInt(s -> s.symbol().name().length())
                .thenComparingInt(s -> s.symbol().path().length())
                .thenComparing(s -> s.symbol().path())
                .thenComparingInt(s -> s.symbol().line()));
        List<Symbol> out = new ArrayList<>();
        for (int i = 0; i < hits.size() && out.size() < limit; i++) {
            out.add(hits.get(i).symbol());
        }
        return out;
    }

    /** 引用查询：整词匹配，排除同名定义行；字节预算内滚动扫描，命中上限 400。 */
    public List<Ref> references(Path workspace, String name, int limit) {
        String n = name == null ? "" : name.strip();
        if (!n.matches("[A-Za-z_$][\\w$]*") || limit <= 0) {
            return List.of();
        }
        Set<String> defs = new HashSet<>();
        for (Symbol s : find(workspace, n, 50)) {
            if (s.name().equals(n)) {
                defs.add(s.path() + ":" + s.line());
            }
        }
        Pattern p = Pattern.compile("(?<![\\w$])" + Pattern.quote(n) + "(?![\\w$])");
        List<Ref> out = new ArrayList<>();
        long scanned = 0;
        for (Path f : IndexFiles.collect(workspace)) {
            if (out.size() >= Math.min(REF_HITS_CAP, limit * 4) || scanned >= REF_FILE_BYTES_SCAN) {
                break;
            }
            String text = IndexFiles.readTextOrNull(f);
            if (text == null || !text.contains(n)) {
                continue;
            }
            scanned += text.length();
            String[] lines = text.split("\n", -1);
            String rel = null;
            for (int i = 0; i < lines.length; i++) {
                if (!p.matcher(lines[i]).find()) {
                    continue;
                }
                if (rel == null) {
                    rel = workspace.relativize(f).toString();
                }
                if (defs.contains(rel + ":" + (i + 1))) {
                    continue;
                }
                out.add(new Ref(rel, i + 1, cap(lines[i].strip())));
                if (out.size() >= Math.min(REF_HITS_CAP, limit * 4)) {
                    break;
                }
            }
        }
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    /** 全量继承/实现关系快照。 */
    public List<Relation> relations(Path workspace) {
        return snapshotCache(workspace).relations();
    }

    /** 接口→实现检索：返回 implements 指定类型（可带包名/泛型）的声明位置。 */
    public List<Relation> implementations(Path workspace, String type, int limit) {
        String n = simpleName(type);
        if (n.isEmpty() || limit <= 0) {
            return List.of();
        }
        List<Relation> out = new ArrayList<>();
        for (Relation r : snapshotCache(workspace).relations()) {
            if (!"implements".equals(r.type())) {
                continue;
            }
            if (simpleName(r.target()).equalsIgnoreCase(n)) {
                out.add(r);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }

    /** 按文件分组符号（组内按行号升序），供 chunk 头标注所属类型/方法。 */
    public Map<String, List<Symbol>> byPath(Path workspace) {
        Map<String, List<Symbol>> m = new HashMap<>();
        for (Symbol s : snapshot(workspace)) {
            m.computeIfAbsent(s.path(), k -> new ArrayList<>()).add(s);
        }
        for (List<Symbol> list : m.values()) {
            list.sort(Comparator.comparingInt(Symbol::line));
        }
        return m;
    }

    /** 行所属的最近符号（≤ 行号中行号最大者）；无则 null。 */
    public static Symbol enclosing(List<Symbol> fileSymbols, int line) {
        if (fileSymbols == null || fileSymbols.isEmpty()) {
            return null;
        }
        Symbol best = null;
        for (Symbol s : fileSymbols) {
            if (s.line() > line) {
                break;
            }
            best = s;
        }
        return best;
    }

    private static String simpleName(String type) {
        if (type == null) {
            return "";
        }
        String t = type.replaceAll("<[^>]*>", "").strip();
        int dot = t.lastIndexOf('.');
        return dot >= 0 ? t.substring(dot + 1) : t;
    }

    private static int[] lineStarts(String text) {
        List<Integer> starts = new ArrayList<>();
        starts.add(0);
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                starts.add(i + 1);
            }
        }
        return starts.stream().mapToInt(Integer::intValue).toArray();
    }

    private static int lineOf(int[] starts, int offset) {
        int idx = Arrays.binarySearch(starts, offset);
        return (idx >= 0 ? idx : -idx - 2) + 1;
    }

    private static String cap(String s) {
        return s.length() <= SNIPPET_CAP ? s : s.substring(0, SNIPPET_CAP) + "…";
    }

    private record Scored(Symbol symbol, double score) {
    }
}
