package com.codeagent.tool.builtin;

import com.codeagent.checkpoint.CheckpointService;
import com.codeagent.index.IndexFiles;
import com.codeagent.lsp.LspManager;
import com.codeagent.team.TeamOwnership;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 整词跨文件重命名：默认 dry-run 只出影响面；confirm=true 才落盘。
 * 落盘前逐文件快照（checkpoint），并校验文件在扫描后未被外部改动；超过 200 处直接拒绝。
 */
@Component
public class RenameSymbolTool implements Tool {

    static final int MAX_EDITS = 200;
    static final int MAX_FILES = 60;
    private static final Pattern IDENT = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");
    private static final Set<String> SENSITIVE_NAMES = Set.of(".env", "id_rsa", "id_ed25519");

    private final CheckpointService checkpoints;
    private final TeamOwnership ownership;
    private final LspManager lsp;

    public RenameSymbolTool(CheckpointService checkpoints, TeamOwnership ownership, LspManager lsp) {
        this.checkpoints = checkpoints;
        this.ownership = ownership;
        this.lsp = lsp;
    }

    @Override
    public String name() {
        return "RenameSymbol";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "把符号按整词跨文件重命名（标识符边界匹配，不碰字符串语义）。默认 dry-run 只列影响面；"
                        + "用户确认后传 confirm=true 才落盘。单次最多 200 处 / 60 个文件，超出请先收窄 scope。"
                        + "落盘前自动快照，可用 checkpoint 回滚。",
                Schemas.props(
                        "symbol", Schemas.prop("string", "现有符号名（标识符）"),
                        "new_name", Schemas.prop("string", "新符号名（标识符）"),
                        "confirm", Schemas.prop("boolean", "默认 false=dry-run；true=实际写入"),
                        "scope", Schemas.prop("string", "可选。限定相对路径（文件或目录）")),
                List.of("symbol", "new_name"));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public long timeoutMs() {
        return 120_000;
    }

    private record Hit(Path file, String rel, String text, List<Integer> offsets, List<Integer> lines) {
        int count() {
            return offsets.size();
        }
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        String symbol = String.valueOf(args.get("symbol"));
        String newName = String.valueOf(args.get("new_name"));
        if (!IDENT.matcher(symbol).matches() || !IDENT.matcher(newName).matches()) {
            return ToolResult.fail("symbol 与 new_name 必须是合法标识符（字母/数字/_/$，不以数字开头）。");
        }
        if (symbol.equals(newName)) {
            return ToolResult.fail("new_name 与 symbol 相同，空操作。");
        }
        String scope = args.get("scope") == null ? "" : String.valueOf(args.get("scope")).trim();
        Path scopePath = null;
        if (!scope.isEmpty()) {
            scopePath = ctx.resolve(scope);
            if (!ctx.insideWorkspace(scopePath)) {
                return ToolResult.fail("scope 越出工作区：" + scope);
            }
        }
        Pattern word = Pattern.compile("(?<![A-Za-z0-9_$])" + Pattern.quote(symbol) + "(?![A-Za-z0-9_$])");
        List<Hit> hits = scan(ctx.workspaceRoot, scopePath, word);
        if (hits.isEmpty()) {
            return ToolResult.fail("在" + (scope.isEmpty() ? "工作区" : scope) + "内未找到整词 " + symbol
                    + "。确认拼写，或用 SymbolSearch / CodeIntel 先定位。");
        }
        int total = hits.stream().mapToInt(Hit::count).sum();
        if (total > MAX_EDITS) {
            return ToolResult.fail("共 " + total + " 处，超过单次上限 " + MAX_EDITS
                    + "；请用 scope 收窄目录分批重命名，避免一次改爆。");
        }
        if (hits.size() > MAX_FILES) {
            return ToolResult.fail("涉及 " + hits.size() + " 个文件，超过上限 " + MAX_FILES + "；请用 scope 收窄。");
        }
        if (ctx.session.teamId != null) {
            List<String> denied = new ArrayList<>();
            for (Hit h : hits) {
                if (!ownership.owns(ctx.session.teamId, ctx.session.memberName, h.file(), ctx.workspaceRoot)) {
                    denied.add(h.rel());
                }
            }
            if (!denied.isEmpty()) {
                return ToolResult.fail("以下文件不属于本成员 owns 范围，拒绝整批重命名（避免跨边界写入）：" + denied);
            }
        }
        boolean confirm = Boolean.TRUE.equals(args.get("confirm"))
                || "true".equalsIgnoreCase(String.valueOf(args.get("confirm")));
        return confirm ? apply(ctx, symbol, newName, hits, total) : dryRun(symbol, newName, hits, total);
    }

    private List<Hit> scan(Path ws, Path scopePath, Pattern word) {
        List<Hit> out = new ArrayList<>();
        for (Path f : IndexFiles.collect(ws)) {
            if (scopePath != null
                    && !f.toAbsolutePath().normalize().startsWith(scopePath.toAbsolutePath().normalize())) {
                continue;
            }
            if (sensitive(f)) {
                continue;
            }
            String text = IndexFiles.readTextOrNull(f);
            if (text == null || text.isEmpty()) {
                continue;
            }
            Matcher m = word.matcher(text);
            List<Integer> offsets = new ArrayList<>();
            List<Integer> lines = new ArrayList<>();
            int line = 1;
            int last = 0;
            while (m.find()) {
                offsets.add(m.start());
                line += countNewlines(text, last, m.start());
                last = m.start();
                lines.add(line);
            }
            if (!offsets.isEmpty()) {
                String rel = ws.toAbsolutePath().normalize().relativize(f.toAbsolutePath().normalize())
                        .toString().replace('\\', '/');
                out.add(new Hit(f, rel, text, offsets, lines));
            }
        }
        return out;
    }

    private boolean sensitive(Path f) {
        String name = f.getFileName().toString().toLowerCase();
        if (SENSITIVE_NAMES.contains(name) || name.endsWith(".pem") || name.endsWith(".key")) {
            return true;
        }
        for (Path part : f) {
            String s = part.toString();
            if (".git".equals(s) || ".ssh".equals(s)) {
                return true;
            }
        }
        return false;
    }

    private ToolResult dryRun(String symbol, String newName, List<Hit> hits, int total) {
        StringBuilder sb = new StringBuilder("将重命名 ").append(symbol).append(" → ").append(newName)
                .append("：").append(hits.size()).append(" 个文件、").append(total).append(" 处（dry-run，未写入）\n");
        for (Hit h : hits) {
            sb.append("  · ").append(h.rel()).append("：").append(h.count()).append(" 处（行 ")
                    .append(lines(h, 3)).append("）\n");
        }
        sb.append("确认无误后再次调用，带 confirm=true 才会落盘；落盘前会自动快照，可用 checkpoint 回滚。");
        return ToolResult.ok(sb.toString());
    }

    private ToolResult apply(ToolContext ctx, String symbol, String newName, List<Hit> hits, int total) {
        /* 两阶段：先确认所有文件自扫描后未变，再统一写，避免写到一半发现冲突留下半成品。 */
        for (Hit h : hits) {
            try {
                if (!Files.readString(h.file()).equals(h.text())) {
                    return ToolResult.fail("文件在扫描后被改动：" + h.rel() + "。未写入任何文件，请重试。");
                }
            } catch (Exception e) {
                return ToolResult.fail("读取失败：" + h.rel() + "（" + e.getMessage() + "）。未写入任何文件。");
            }
        }
        Pattern word = Pattern.compile("(?<![A-Za-z0-9_$])" + Pattern.quote(symbol) + "(?![A-Za-z0-9_$])");
        int round = ctx.session.rounds.get();
        StringBuilder sb = new StringBuilder("已重命名 ").append(symbol).append(" → ").append(newName)
                .append("：").append(hits.size()).append(" 个文件、").append(total).append(" 处\n");
        String firstBefore = null;
        String firstAfter = null;
        for (Hit h : hits) {
            try {
                checkpoints.capturePath(ctx, h.rel(), round);
                String updated = word.matcher(h.text()).replaceAll(Matcher.quoteReplacement(newName));
                Files.writeString(h.file(), updated);
                ReadFileTool.recordRead(ctx.session, h.rel(), h.file(), Files.readAllBytes(h.file()), true);
                lsp.invalidate(ctx.workspaceRoot, h.file());
                if (firstBefore == null) {
                    firstBefore = h.text();
                    firstAfter = updated;
                }
                sb.append("  · ").append(h.rel()).append("：").append(h.count()).append(" 处\n");
            } catch (Exception e) {
                return ToolResult.fail("写入失败：" + h.rel() + "（" + e.getMessage()
                        + "）。已写文件可用 checkpoint 回滚到本轮之前。");
            }
        }
        sb.append("下一步请跑验证命令确认行为不变。");
        ToolResult result = ToolResult.ok(sb.toString());
        result.change(hits.get(0).rel(), "modified", firstBefore, firstAfter);
        for (Hit h : hits) {
            result.touch(h.rel(), "modified");
        }
        return result;
    }

    private String lines(Hit h, int max) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < Math.min(max, h.lines().size()); i++) {
            parts.add(String.valueOf(h.lines().get(i)));
        }
        if (h.lines().size() > max) {
            parts.add("…");
        }
        return String.join(",", parts);
    }

    private static int countNewlines(String text, int from, int to) {
        int n = 0;
        for (int i = from; i < to; i++) {
            if (text.charAt(i) == '\n') {
                n++;
            }
        }
        return n;
    }
}
