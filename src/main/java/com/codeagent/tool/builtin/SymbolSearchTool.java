package com.codeagent.tool.builtin;

import com.codeagent.index.SymbolIndex;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 符号检索：按名字定位类型/方法/函数定义与整词引用，返回 path:line，供已知符号名时快速跳转。 */
@Component
public class SymbolSearchTool implements Tool {

    private final SymbolIndex symbols;

    public SymbolSearchTool(SymbolIndex symbols) {
        this.symbols = symbols;
    }

    @Override
    public String name() {
        return "SymbolSearch";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "按符号名检索定义（class/interface/method/function…）与引用（调用/使用点），返回 path:line。"
                        + "已知类名或方法名时优先用它；问「谁实现了某接口」用 mode=impl；"
                        + "问「改这里会影响谁」用 mode=impact（直接引用 + 一跳调用者，带置信度）；"
                        + "问「这个函数依赖什么/被谁调用」用 mode=context（调用者 + 被调用 + import 一跳）；"
                        + "按意图找实现用 SemanticSearch，精确正则是 Grep。",
                Schemas.props(
                        "query", Schemas.prop("string", "符号名或名字片段，如 ModelRouter、routeStrong"),
                        "mode", Schemas.prop("string", "defs / refs / both / impl / impact / context，默认 both；"
                                + "impl=找某接口/父类的实现类；impact=影响面（引用与一跳调用者）；"
                                + "context=上下文（调用者 + 定义体内被调用符号 + 定义文件 import）"),
                        "max_results", Schemas.prop("integer", "定义与引用各自条数 1~50，默认 12")),
                List.of("query"));
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public long timeoutMs() {
        return 120_000;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object q = args.get("query");
        if (!(q instanceof String query) || query.isBlank()) {
            return ToolResult.fail("缺少参数 query（符号名）。示例：{\"query\":\"ModelRouter\",\"mode\":\"both\"}");
        }
        String mode = args.get("mode") instanceof String s ? s.strip().toLowerCase(Locale.ROOT) : "both";
        if (!List.of("defs", "refs", "both", "impl", "impact", "context").contains(mode)) {
            return ToolResult.fail("mode 取值非法：" + mode + "。只能是 defs / refs / both / impl / impact / context。");
        }
        int k = Math.max(1, Math.min(50, ReadFileTool.intArg(args, "max_results", 12)));
        Path ws = ctx.workspaceRoot;
        if (!Files.isDirectory(ws)) {
            return ToolResult.fail("工作区不存在：" + ws);
        }
        if ("impl".equals(mode)) {
            return impl(ws, query, k);
        }
        if ("impact".equals(mode)) {
            return impact(ws, query, k);
        }
        if ("context".equals(mode)) {
            return context(ws, query, k);
        }
        List<SymbolIndex.Symbol> defs = "refs".equals(mode) ? List.of() : symbols.find(ws, query, k);
        List<SymbolIndex.Ref> refs = "defs".equals(mode) ? List.of() : symbols.references(ws, query, k);
        StringBuilder head = new StringBuilder("[SymbolSearch] query=").append(query.strip())
                .append(" mode=").append(mode)
                .append(" | 定义 ").append(defs.size())
                .append(" · 引用 ").append(refs.size());
        if (defs.isEmpty() && refs.isEmpty()) {
            return ToolResult.ok(head + "\n[无结果] 可缩短到类/方法名核心词，或改用 SemanticSearch / Grep。"
                    + "符号索引覆盖 Java/JS/TS/Python/Go/Rust/Kotlin/C/C++ 定义，字面引用按整词匹配。");
        }
        StringBuilder body = new StringBuilder(head);
        if (!defs.isEmpty()) {
            body.append("\n[定义]");
            for (int i = 0; i < defs.size(); i++) {
                SymbolIndex.Symbol s = defs.get(i);
                body.append('\n').append(i + 1).append(". ").append(s.path()).append(':').append(s.line())
                        .append(" [").append(s.kind()).append("] ").append(s.name());
                if (!s.owner().isBlank() && !s.owner().equals(s.name())) {
                    body.append("（").append(s.owner()).append("）");
                }
            }
        }
        if (!refs.isEmpty()) {
            body.append("\n[引用]");
            for (int i = 0; i < refs.size(); i++) {
                SymbolIndex.Ref r = refs.get(i);
                body.append('\n').append(i + 1).append(". ").append(r.path()).append(':').append(r.line())
                        .append(" | ").append(r.snippet());
            }
        }
        return ToolResult.ok(body.toString());
    }

    /** 接口→实现检索：列出 implements 该接口/父类的类型声明。 */
    private ToolResult impl(Path ws, String query, int k) {
        List<SymbolIndex.Relation> impls = symbols.implementations(ws, query, k);
        StringBuilder head = new StringBuilder("[SymbolSearch] query=").append(query.strip())
                .append(" mode=impl | 实现 ").append(impls.size());
        if (impls.isEmpty()) {
            return ToolResult.ok(head + "\n[无结果] 未找到 implements " + query.strip()
                    + " 的声明；可改用 defs 看定义，或 Grep 具体调用点。");
        }
        StringBuilder body = new StringBuilder(head).append("\n[实现]");
        for (int i = 0; i < impls.size(); i++) {
            SymbolIndex.Relation r = impls.get(i);
            String type = r.path().substring(r.path().lastIndexOf('/') + 1).replaceFirst("\\.[^.]+$", "");
            body.append('\n').append(i + 1).append(". ").append(r.path()).append(':').append(r.line())
                    .append(" [").append(r.kind()).append("] ").append(type)
                    .append(" implements ").append(r.target());
        }
        return ToolResult.ok(body.toString());
    }

    /**
     * 上下文检索：定义 + 调用者 + 定义体内被调用的符号 + 定义文件 import。
     * 一次给出「改这个函数会碰到谁、它依赖谁」，比单独 defs + refs 更省往返。
     */
    private ToolResult context(Path ws, String query, int k) {
        String name = query.strip();
        List<SymbolIndex.Symbol> defs = symbols.find(ws, name, 5);
        if (defs.isEmpty()) {
            return ToolResult.ok("[SymbolSearch] query=" + name + " mode=context | 定义 0"
                    + "\n[无结果] 未找到定义；可改用 defs/refs 或 SemanticSearch。");
        }
        SymbolIndex.Symbol def = defs.get(0);
        List<String> lines = readLines(ws.resolve(def.path()));
        int start = Math.max(0, def.line() - 1);
        int end = Math.min(regionEnd(ws, def, lines.size()), lines.size());
        List<SymbolIndex.Symbol> callees = callees(ws, def, lines, start, end);
        List<SymbolIndex.Ref> callers = new ArrayList<>();
        for (SymbolIndex.Ref r : symbols.references(ws, name, k + 2)) {
            if (r.path().equals(def.path()) && r.line() == def.line()) {
                continue;
            }
            callers.add(r);
            if (callers.size() >= k) {
                break;
            }
        }
        JavaCtx ctx = "java".equals(extOf(def.path())) ? JavaCtx.parse(ws.resolve(def.path())) : null;
        int imports = ctx == null ? 0 : ctx.imports().size() + ctx.wildcardPkgs().size();
        StringBuilder body = new StringBuilder("[SymbolSearch] query=").append(name)
                .append(" mode=context | 定义 ").append(def.path()).append(':').append(def.line())
                .append(" · 调用者 ").append(callers.size())
                .append(" · 被调用 ").append(callees.size())
                .append(" · import ").append(imports)
                .append("\n[定义] ").append(def.path()).append(':').append(def.line())
                .append(" [").append(def.kind()).append("] ").append(label(def));
        if (!callers.isEmpty()) {
            body.append("\n[调用者]");
            for (int i = 0; i < callers.size(); i++) {
                SymbolIndex.Ref r = callers.get(i);
                body.append('\n').append(i + 1).append(". ").append(r.path()).append(':').append(r.line())
                        .append(" | ").append(r.snippet());
            }
        } else {
            body.append("\n[调用者] 无整词引用（可能是入口、反射或字符串调用）");
        }
        if (!callees.isEmpty()) {
            body.append("\n[被调用]（定义体内出现的可解析符号）");
            for (int i = 0; i < callees.size(); i++) {
                SymbolIndex.Symbol s = callees.get(i);
                body.append('\n').append(i + 1).append(". ").append(s.path()).append(':').append(s.line())
                        .append(" [").append(s.kind()).append("] ").append(s.name());
                if (!s.owner().isBlank() && !s.owner().equals(s.name())) {
                    body.append("（").append(s.owner()).append("）");
                }
            }
        }
        if (ctx != null && imports > 0) {
            body.append("\n[依赖 import]");
            List<String> explicit = new ArrayList<>(ctx.imports());
            explicit.sort(String::compareTo);
            int n = 0;
            for (String fq : explicit) {
                if (++n > 20) {
                    break;
                }
                body.append("\n- ").append(fq);
            }
            for (String p : ctx.wildcardPkgs()) {
                if (++n > 20) {
                    break;
                }
                body.append("\n- ").append(p).append(".*");
            }
        }
        body.append("\n[口径] 调用者=整词字面引用（不含反射与字符串拼接）；被调用=定义行到下一条符号声明之间的 "
                + "`name(` 候选按符号索引解析（最多 12 条）；import 用于判断上下文类型的来源包。");
        return ToolResult.ok(body.toString());
    }

    private static final java.util.regex.Pattern CALL =
            java.util.regex.Pattern.compile("([A-Za-z_$][\\w$]*)\\s*\\(");

    private static final Set<String> CALL_KEYWORDS = Set.of(
            "if", "for", "while", "switch", "catch", "return", "new", "synchronized",
            "do", "else", "try", "throw", "assert", "yield", "case", "super", "this", "record");

    private static List<String> readLines(Path file) {
        try {
            return Files.readAllLines(file);
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 定义体的近似终点：同文件内下一条符号声明的上一行；没有则到文件末尾。 */
    private int regionEnd(Path ws, SymbolIndex.Symbol def, int lineCount) {
        List<SymbolIndex.Symbol> same = symbols.byPath(ws).get(def.path());
        if (same == null) {
            return lineCount;
        }
        int end = lineCount;
        for (SymbolIndex.Symbol s : same) {
            if (s.line() > def.line() && s.line() - 1 < end) {
                end = s.line() - 1;
            }
        }
        return end;
    }

    /** 定义体内出现的 `name(` 候选，按符号索引解析成定义位置；不去重同名重载。 */
    private List<SymbolIndex.Symbol> callees(Path ws, SymbolIndex.Symbol def, List<String> lines, int start, int end) {
        if (lines.isEmpty() || start >= lines.size()) {
            return List.of();
        }
        int limit = end <= start ? Math.min(start + 1, lines.size()) : end;
        String text = String.join("\n", lines.subList(start, limit));
        Set<String> names = new LinkedHashSet<>();
        java.util.regex.Matcher m = CALL.matcher(text);
        while (m.find() && names.size() < 30) {
            String n = m.group(1);
            if (n.equals(def.name()) || CALL_KEYWORDS.contains(n)) {
                continue;
            }
            names.add(n);
        }
        List<SymbolIndex.Symbol> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String n : names) {
            for (SymbolIndex.Symbol s : symbols.find(ws, n, 1)) {
                if (s.name().equals(n) && seen.add(s.path() + ":" + s.line())) {
                    out.add(s);
                    break;
                }
            }
            if (out.size() >= 12) {
                break;
            }
        }
        return out;
    }

    /**
     * 影响面：直接字面引用 + 引用所在方法的一跳调用者（最多 3 个方法、6 条）。
     * Java 引用按「定义包 + 目标文件 import/同包」判定类型可见性：可见记高、同名不可见记中；
     * 文档/配置提及记低，跨语言引用记中。置信度不表达运行时必然命中。
     */
    private ToolResult impact(Path ws, String query, int k) {
        String name = query.strip();
        List<SymbolIndex.Ref> refs = symbols.references(ws, name, k);
        String base = "[SymbolSearch] query=" + name + " mode=impact | 直接引用 " + refs.size() + " 处";
        if (refs.isEmpty()) {
            return ToolResult.ok(base + "\n[无结果] 未找到整词引用；可改用 defs 看定义，或用 Grep 查字符串/反射用法。");
        }
        Resolver resolver = new Resolver(ws, name);
        Map<String, List<SymbolIndex.Symbol>> byPath = symbols.byPath(ws);
        Map<String, String> rows = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        Map<String, String> owners = new LinkedHashMap<>();
        int[] band = new int[3];
        for (SymbolIndex.Ref r : refs) {
            String key = r.path() + ":" + r.line();
            if (!seen.add(key)) {
                continue;
            }
            SymbolIndex.Symbol owner = SymbolIndex.enclosing(byPath.get(r.path()), r.line());
            String via = owner == null ? "文件级（无符号归属）" : label(owner);
            Judged j = resolver.judge(r.path(), owner);
            band[j.rank()]++;
            rows.put(key, "[" + j.confidence() + "] 直接引用 · " + via
                    + (j.why().isBlank() ? "" : "（" + j.why() + "）"));
            if (owner != null && !owner.name().equals(name) && isCallable(owner.kind()) && j.rank() < 2) {
                owners.putIfAbsent(owner.name(), label(owner));
            }
        }
        int second = 0;
        int ownersUsed = 0;
        for (Map.Entry<String, String> o : owners.entrySet()) {
            if (ownersUsed >= 3 || second >= 6) {
                break;
            }
            ownersUsed++;
            for (SymbolIndex.Ref r : symbols.references(ws, o.getKey(), 4)) {
                String key = r.path() + ":" + r.line();
                if (!seen.add(key)) {
                    continue;
                }
                rows.put(key, "[中] 一跳调用 · 经由 " + o.getValue());
                if (++second >= 6) {
                    break;
                }
            }
        }
        StringBuilder body = new StringBuilder(base)
                .append("（高 ").append(band[0]).append(" · 中 ").append(band[1])
                .append(" · 低 ").append(band[2]).append("）")
                .append(" · 一跳调用 ").append(second).append(" 处")
                .append("\n[影响面]");
        int i = 0;
        for (Map.Entry<String, String> e : rows.entrySet()) {
            if (i++ >= k) {
                break;
            }
            body.append('\n').append(i).append(". ").append(e.getKey()).append(' ').append(e.getValue());
        }
        body.append("\n[口径] Java 引用按定义所在包与目标文件 import/同包判定类型可见性（可见记高、同名不可见记中）；"
                + "文档/配置提及记低，跨语言记中。整词字面匹配；反射、字符串拼接、动态导入与跨语言边界不计入。");
        return ToolResult.ok(body.toString());
    }

    /** 高/中/低 + 排序权重 + 判定依据。 */
    private record Judged(String confidence, int rank, String why) {
    }

    /** 把字面引用折算为符号级置信度：Java 走包/import 类型可见性，其余按语言与文件类型分档。 */
    private final class Resolver {
        private final Path ws;
        private final String typeName;
        private final String defPkg;
        private final Map<String, JavaCtx> cache = new java.util.HashMap<>();

        Resolver(Path ws, String name) {
            this.ws = ws;
            List<SymbolIndex.Symbol> defs = symbols.find(ws, name, 5);
            String type = null;
            String pkg = null;
            if (!defs.isEmpty()) {
                SymbolIndex.Symbol def = defs.get(0);
                if (isTypeKind(def.kind())) {
                    type = def.name();
                    pkg = pkgOf(ws.resolve(def.path()));
                } else if (def.owner() != null && !def.owner().isBlank() && !def.owner().equals(def.name())) {
                    type = def.owner();
                    pkg = pkgOf(ws.resolve(def.path()));
                }
            }
            this.typeName = type;
            this.defPkg = pkg;
        }

        Judged judge(String path, SymbolIndex.Symbol owner) {
            String ext = extOf(path);
            if (!isCodeExt(ext)) {
                return new Judged("低", 2, "文档/配置提及");
            }
            if (!"java".equals(ext) || typeName == null) {
                return new Judged("中", 1, owner == null ? "" : "跨语言/无类型上下文");
            }
            JavaCtx ctx = javaCtx(path);
            if (ctx == null) {
                return new Judged("中", 1, "Java 文件读取失败");
            }
            String seenBy = ctx.sees(typeName, defPkg);
            if (seenBy != null) {
                return new Judged("高", 0, seenBy);
            }
            return new Judged("中", 1, "同名但类型不可见");
        }

        private JavaCtx javaCtx(String rel) {
            return cache.computeIfAbsent(rel, p -> JavaCtx.parse(ws.resolve(p)));
        }
    }

    /** package/import 摘要，用于判断某类型在引用文件里是否可见。 */
    private record JavaCtx(String pkg, Set<String> imports, Set<String> wildcardPkgs) {

        private static final java.util.regex.Pattern PKG =
                java.util.regex.Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;");
        private static final java.util.regex.Pattern IMP =
                java.util.regex.Pattern.compile("(?m)^\\s*import\\s+(?:static\\s+)?([\\w.*]+)\\s*;");

        static JavaCtx parse(Path file) {
            try {
                String text = Files.readString(file);
                java.util.regex.Matcher pm = PKG.matcher(text);
                String pkg = pm.find() ? pm.group(1) : "";
                Set<String> imports = new java.util.HashSet<>();
                Set<String> wildcard = new java.util.HashSet<>();
                java.util.regex.Matcher im = IMP.matcher(text);
                while (im.find()) {
                    String fq = im.group(1);
                    if (fq.endsWith(".*")) {
                        wildcard.add(fq.substring(0, fq.length() - 2));
                    } else {
                        imports.add(fq);
                    }
                }
                return new JavaCtx(pkg, imports, wildcard);
            } catch (Exception e) {
                return null;
            }
        }

        String sees(String type, String defPkg) {
            if (defPkg == null) {
                return null;
            }
            if (defPkg.equals(pkg)) {
                return defPkg.isEmpty() ? "同包（默认包）" : "同包";
            }
            if (imports.contains(defPkg.isEmpty() ? type : defPkg + "." + type)) {
                return "import 显式";
            }
            if (wildcardPkgs.contains(defPkg)) {
                return "import 通配";
            }
            return null;
        }
    }

    private static String pkgOf(Path file) {
        try {
            java.util.regex.Matcher m = JavaCtx.PKG.matcher(Files.readString(file));
            return m.find() ? m.group(1) : "";
        } catch (Exception e) {
            return null;
        }
    }

    private static String extOf(String path) {
        int dot = path.lastIndexOf('.');
        int slash = path.lastIndexOf('/');
        return dot > slash + 1 ? path.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static boolean isCodeExt(String ext) {
        return switch (ext) {
            case "java", "ts", "tsx", "js", "jsx", "mjs", "cjs", "py", "go", "rs", "kt", "kts",
                 "c", "h", "cc", "cpp", "hpp", "cs", "rb", "php", "swift", "scala", "sh", "bash" -> true;
            default -> false;
        };
    }

    private static boolean isTypeKind(String kind) {
        return "class".equals(kind) || "interface".equals(kind) || "enum".equals(kind)
                || "record".equals(kind) || "type".equals(kind);
    }

    private static boolean isCallable(String kind) {
        return "method".equals(kind) || "function".equals(kind) || "ctor".equals(kind);
    }

    private static String label(SymbolIndex.Symbol s) {
        return s.owner() == null || s.owner().isBlank() || s.owner().equals(s.name())
                ? s.name() + "（" + s.kind() + "）"
                : s.owner() + "." + s.name() + "（" + s.kind() + "）";
    }
}
