package com.codeagent.tool.builtin;

import com.codeagent.lsp.LspClient;
import com.codeagent.lsp.LspManager;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import com.codeagent.util.Json;
import java.net.URI;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CodeIntel：借 LSP 做定义跳转、引用查找、诊断与重命名预览。
 * 只读；没有配置 lsp.servers 时明确报错并给出配置样例。
 */
@Component
public class CodeIntelTool implements Tool {

    private static final long REQ_TIMEOUT_MS = 20_000;
    private static final long DIAG_WAIT_MS = envLong("CA_LSP_DIAG_WAIT_MS", 3_000);

    private final LspManager lsp;

    public CodeIntelTool(LspManager lsp) {
        this.lsp = lsp;
    }

    @Override
    public String name() {
        return "CodeIntel";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "语言服务（LSP）查询：definition(定义位置) / references(引用列表) / diagnostics(语法与类型诊断) / "
                        + "rename_preview(重命名影响面预览，不落盘)。需要 settings.json 配置 lsp.servers；"
                        + "未配置时用 SymbolSearch 兜底。line、column 从 1 开始。",
                Schemas.props(
                        "action", Schemas.prop("string", "definition | references | diagnostics | rename_preview"),
                        "path", Schemas.prop("string", "相对工作区路径"),
                        "line", Schemas.prop("integer", "光标的 1 基行号；definition/references/rename_preview 必填"),
                        "column", Schemas.prop("integer", "1 基列号，默认 1"),
                        "new_name", Schemas.prop("string", "rename_preview 的新名字")),
                List.of("action", "path"));
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public long timeoutMs() {
        return 60_000;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        String action = String.valueOf(args.get("action"));
        Object p = args.get("path");
        if (!(p instanceof String path) || path.isBlank()) {
            return ToolResult.fail("缺少参数：path");
        }
        Path file = ctx.resolve(path);
        if (!Files.isRegularFile(file)) {
            return ToolResult.fail("文件不存在：" + path);
        }
        Path ws = ctx.workspaceRoot;
        try {
            LspClient client = lsp.clientFor(ws, file);
            client.open(file);
            int line = intArg(args.get("line"), 0);
            int col = intArg(args.get("column"), 1);
            if (!"diagnostics".equals(action) && line < 1) {
                return ToolResult.fail("action=" + action + " 需要 1 基行号 line（当前：" + line + "）");
            }
            Map<String, Object> pos = Map.of("line", Math.max(0, line - 1), "character", Math.max(0, col - 1));
            Map<String, Object> td = Map.of("uri", file.toUri().toString());
            return switch (action) {
                case "definition" -> definition(client, td, pos, ws);
                case "references" -> references(client, td, pos, ws);
                case "diagnostics" -> diagnostics(client, file, ws);
                case "rename_preview" -> renamePreview(client, td, pos, args.get("new_name"), ws);
                default -> ToolResult.fail("未知 action：" + action
                        + "，可选 definition | references | diagnostics | rename_preview");
            };
        } catch (Exception e) {
            return ToolResult.fail("CodeIntel 失败：" + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private ToolResult definition(LspClient client, Map<String, Object> td, Map<String, Object> pos, Path ws)
            throws Exception {
        Map<String, Object> resp = client.request("textDocument/definition",
                Map.of("textDocument", td, "position", pos), REQ_TIMEOUT_MS);
        Object result = resp.get("result");
        List<Map<String, Object>> locs = locations(result);
        if (locs.isEmpty()) {
            return ToolResult.ok("没有找到定义。可能光标不在符号上，或服务端尚未完成索引。");
        }
        StringBuilder sb = new StringBuilder("定义 ").append(locs.size()).append(" 处：\n");
        for (Map<String, Object> loc : locs) {
            sb.append("  · ").append(formatLocation(ws, loc)).append('\n');
        }
        return ToolResult.ok(sb.toString().stripTrailing());
    }

    @SuppressWarnings("unchecked")
    private ToolResult references(LspClient client, Map<String, Object> td, Map<String, Object> pos, Path ws)
            throws Exception {
        Map<String, Object> resp = client.request("textDocument/references",
                Map.of("textDocument", td, "position", pos,
                        "context", Map.of("includeDeclaration", true)), REQ_TIMEOUT_MS);
        List<Map<String, Object>> locs = locations(resp.get("result"));
        if (locs.isEmpty()) {
            return ToolResult.ok("没有找到引用。");
        }
        StringBuilder sb = new StringBuilder("引用 ").append(locs.size()).append(" 处：\n");
        for (int i = 0; i < Math.min(40, locs.size()); i++) {
            sb.append("  · ").append(formatLocation(ws, locs.get(i))).append('\n');
        }
        if (locs.size() > 40) {
            sb.append("  … 其余 ").append(locs.size() - 40).append(" 处省略\n");
        }
        return ToolResult.ok(sb.toString().stripTrailing());
    }

    @SuppressWarnings("unchecked")
    private ToolResult diagnostics(LspClient client, Path file, Path ws) throws Exception {
        List<Map<String, Object>> diags = client.awaitDiagnostics(file, DIAG_WAIT_MS);
        if (diags == null) {
            return ToolResult.ok("服务端在 " + DIAG_WAIT_MS + "ms 内未推送诊断；可稍后重试或检查服务日志。");
        }
        if (diags.isEmpty()) {
            return ToolResult.ok("诊断为空：" + rel(ws, file) + " 未发现错误/警告。");
        }
        List<Map<String, Object>> sorted = new ArrayList<>(diags);
        sorted.sort((a, b) -> Integer.compare(severity(a), severity(b)));
        StringBuilder sb = new StringBuilder("诊断 ").append(diags.size()).append(" 条（")
                .append(rel(ws, file)).append("）：\n");
        for (int i = 0; i < Math.min(40, sorted.size()); i++) {
            Map<String, Object> d = sorted.get(i);
            sb.append("  · [").append(sevName(severity(d))).append("] ")
                    .append(lineOf(d)).append(':').append(colOf(d)).append(' ')
                    .append(d.get("message")).append('\n');
        }
        return ToolResult.ok(sb.toString().stripTrailing());
    }

    @SuppressWarnings("unchecked")
    private ToolResult renamePreview(LspClient client, Map<String, Object> td, Map<String, Object> pos,
                                     Object newName, Path ws) throws Exception {
        if (!(newName instanceof String name) || name.isBlank()) {
            return ToolResult.fail("rename_preview 需要 new_name");
        }
        Map<String, Object> resp = client.request("textDocument/rename",
                Map.of("textDocument", td, "position", pos, "newName", name), REQ_TIMEOUT_MS);
        if (resp.get("error") != null) {
            return ToolResult.fail("服务端拒绝重命名：" + Json.write(resp.get("error")));
        }
        Map<String, List<Map<String, Object>>> changes = collectEdits(resp.get("result"));
        if (changes.isEmpty()) {
            return ToolResult.ok("服务端没有给出重命名编辑（符号可能不可重命名）。");
        }
        int total = changes.values().stream().mapToInt(List::size).sum();
        StringBuilder sb = new StringBuilder("重命名 ").append(name).append(" → ")
                .append(changes.size()).append(" 个文件、").append(total).append(" 处（预览，未应用）：\n");
        int files = 0;
        for (Map.Entry<String, List<Map<String, Object>>> e : changes.entrySet()) {
            if (files++ >= 20) {
                sb.append("  … 其余文件省略\n");
                break;
            }
            Path f = Path.of(URI.create(e.getKey()));
            sb.append("  · ").append(rel(ws, f)).append("：").append(e.getValue().size()).append(" 处");
            List<String> lines = new ArrayList<>();
            for (Map<String, Object> edit : e.getValue().stream().limit(3).toList()) {
                lines.add(String.valueOf(lineOf(edit)));
            }
            if (!lines.isEmpty()) {
                sb.append("（行 ").append(String.join(",", lines)).append("）");
            }
            sb.append('\n');
        }
        sb.append("应用请用 RenameSymbol（confirm=true）。");
        return ToolResult.ok(sb.toString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, List<Map<String, Object>>> collectEdits(Object result) {
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        if (!(result instanceof Map<?, ?> m)) {
            return out;
        }
        Map<String, Object> edit = (Map<String, Object>) m;
        if (edit.get("changes") instanceof Map<?, ?> ch) {
            for (Map.Entry<?, ?> e : ch.entrySet()) {
                if (e.getValue() instanceof List<?> l) {
                    List<Map<String, Object>> edits = new ArrayList<>();
                    for (Object o : l) {
                        if (o instanceof Map<?, ?> em) {
                            edits.add((Map<String, Object>) em);
                        }
                    }
                    out.put(String.valueOf(e.getKey()), edits);
                }
            }
        }
        if (edit.get("documentChanges") instanceof List<?> dcs) {
            for (Object o : dcs) {
                if (o instanceof Map<?, ?> dc && dc.get("edits") instanceof List<?> es
                        && dc.get("textDocument") instanceof Map<?, ?> tx && tx.get("uri") instanceof String uri) {
                    List<Map<String, Object>> edits = out.computeIfAbsent(uri, k -> new ArrayList<>());
                    for (Object e : es) {
                        if (e instanceof Map<?, ?> em) {
                            edits.add((Map<String, Object>) em);
                        }
                    }
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> locations(Object result) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (result instanceof Map<?, ?> m) {
            out.add((Map<String, Object>) m);
        } else if (result instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m) {
                    /* LocationLink 用 targetUri/targetRange，兼容一套 */
                    Map<String, Object> loc = new LinkedHashMap<>((Map<String, Object>) m);
                    if (loc.get("uri") == null && loc.get("targetUri") instanceof String tu) {
                        loc.put("uri", tu);
                        loc.put("range", loc.get("targetSelectionRange") != null
                                ? loc.get("targetSelectionRange") : loc.get("targetRange"));
                    }
                    out.add(loc);
                }
            }
        }
        return out;
    }

    private String formatLocation(Path ws, Map<String, Object> loc) {
        Object uri = loc.get("uri");
        if (!(uri instanceof String u)) {
            return "?";
        }
        Path f = Path.of(URI.create(u));
        int line = 0;
        if (loc.get("range") instanceof Map<?, ?> r && r.get("start") instanceof Map<?, ?> st
                && st.get("line") instanceof Number n) {
            line = n.intValue() + 1;
        }
        String snippet = "";
        try {
            List<String> lines = Files.readAllLines(f);
            if (line >= 1 && line <= lines.size()) {
                snippet = "  " + lines.get(line - 1).strip();
                if (snippet.length() > 110) {
                    snippet = snippet.substring(0, 110) + "…";
                }
            }
        } catch (Exception ignored) {
            // 读不到就不带片段
        }
        return rel(ws, f) + ":" + line + snippet;
    }

    private String rel(Path ws, Path f) {
        try {
            return ws.toAbsolutePath().normalize().relativize(f.toAbsolutePath().normalize())
                    .toString().replace('\\', '/');
        } catch (Exception e) {
            return f.toString();
        }
    }

    private int severity(Map<String, Object> d) {
        return d.get("severity") instanceof Number n ? n.intValue() : 4;
    }

    private String sevName(int s) {
        return switch (s) {
            case 1 -> "错误";
            case 2 -> "警告";
            case 3 -> "信息";
            default -> "提示";
        };
    }

    private int lineOf(Map<String, Object> m) {
        if (m.get("range") instanceof Map<?, ?> r && r.get("start") instanceof Map<?, ?> st
                && st.get("line") instanceof Number n) {
            return n.intValue() + 1;
        }
        return 0;
    }

    private int colOf(Map<String, Object> m) {
        if (m.get("range") instanceof Map<?, ?> r && r.get("start") instanceof Map<?, ?> st
                && st.get("character") instanceof Number n) {
            return n.intValue() + 1;
        }
        return 0;
    }

    private static int intArg(Object o, int def) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return o == null ? def : Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static long envLong(String key, long def) {
        try {
            String v = System.getenv(key);
            return v == null || v.isBlank() ? def : Math.max(200L, Long.parseLong(v.trim()));
        } catch (Exception e) {
            return def;
        }
    }
}
