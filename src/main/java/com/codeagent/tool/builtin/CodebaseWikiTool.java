package com.codeagent.tool.builtin;

import com.codeagent.index.IndexFiles;
import com.codeagent.index.ModuleIndex;
import com.codeagent.index.WikiPlan;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import com.codeagent.util.Json;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * 代码库百科：把模块知识卡渲染成可读、可审阅的 .codeagent/wiki.md，
 * 让「有哪些模块、各管什么、入口在哪」成为落盘资产，而不是每次会话重新摸索。
 */
@Component
public class CodebaseWikiTool implements Tool {

    /** 事实过期标注：权威事实被每轮注入且优先于检索结论，源码变更后必须显式降级为线索。 */
    private static final String STALE_MARK = "[过期·源码已变更，仅作线索] ";
    /** 事实基线记录：{facts_sig, ws_sig}，落在 .codeagent 下（该目录不入索引，不影响指纹）。 */
    private static final String BASELINE_FILE = "wiki-facts-baseline.json";

    private final ModuleIndex modules;

    public CodebaseWikiTool(ModuleIndex modules) {
        this.modules = modules;
    }

    @Override
    public String name() {
        return "CodebaseWiki";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "生成/刷新代码库百科（.codeagent/wiki.md）：按模块汇总文件数、测试数、语言构成、关键类型与入口文件。"
                        + "存在 .codeagent/wiki-plan.json（用户维护的知识预干预计划）时按大纲排序、保留权威事实与模块备注。"
                        + "init_plan=true 先生成可编辑的计划模板（不覆盖已有计划），交用户补充事实/大纲后再刷新百科。"
                        + "返回总览与文件路径；生成后再针对需要的模块读取源码。",
                Schemas.props("init_plan", Schemas.prop("boolean",
                        "只生成/补齐知识预干预计划模板 .codeagent/wiki-plan.json，不刷新百科")),
                List.of());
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
        Path ws = ctx.workspaceRoot;
        List<ModuleIndex.Card> cards = modules.cards(ws);
        if (Boolean.TRUE.equals(args.get("init_plan"))) {
            return initPlan(ws, cards);
        }
        if (cards.isEmpty()) {
            return ToolResult.ok("[CodebaseWiki] 未识别到模块（工作区可能为空或只有根级文件）。");
        }
        WikiPlan.Plan plan = WikiPlan.load(ws);
        // 事实新鲜度：对比「事实定稿时的工作区指纹」与当前源码 mtime/size 摘要，过期则标注降级为线索
        boolean stale = factsStale(ws, plan.facts());
        cards = WikiPlan.order(cards, plan);
        StringBuilder md = new StringBuilder();
        md.append("# 代码库百科\n\n");
        md.append("> 由宿主从模块索引生成；只读产物，可随时重建。");
        if (!plan.empty()) {
            md.append("已应用知识预干预计划 ").append(WikiPlan.FILE).append("（大纲排序 / 权威事实 / 模块备注）。");
        }
        md.append("\n\n");
        if (!plan.facts().isEmpty()) {
            md.append("## 权威事实（用户维护，原样保留）\n\n");
            for (String f : plan.facts()) {
                md.append("- ").append(stale ? STALE_MARK + f : f).append('\n');
            }
            md.append('\n');
        }
        md.append("| 模块 | 文件 | 测试 | 语言 | 关键类型 |\n|---|---|---|---|---|\n");
        for (ModuleIndex.Card c : cards) {
            md.append("| ").append(c.name()).append(" | ").append(c.files()).append(" | ")
                    .append(c.tests()).append(" | ").append(langs(c)).append(" | ")
                    .append(String.join("、", c.keyTypes())).append(" |\n");
        }
        md.append('\n');
        for (ModuleIndex.Card c : cards) {
            md.append("## ").append(c.name()).append("\n\n");
            WikiPlan.ModuleNote note = plan.modules().get(c.name());
            if (note != null) {
                md.append("> ").append(note.description()).append("\n\n");
            }
            md.append("- 文件 ").append(c.files()).append(" 个，测试 ").append(c.tests()).append(" 个\n");
            md.append("- 语言：").append(langs(c)).append('\n');
            if (!c.keyTypes().isEmpty()) {
                md.append("- 关键类型：").append(String.join("、", c.keyTypes())).append('\n');
            }
            if (!c.entries().isEmpty()) {
                md.append("- 入口文件：\n");
                for (String e : c.entries()) {
                    md.append("  - ").append(e).append('\n');
                }
            }
            md.append('\n');
        }
        if (!plan.notes().isBlank()) {
            md.append("## 作者备注（用户维护）\n\n").append(plan.notes()).append('\n');
        }
        String path = null;
        try {
            Path dir = ws.resolve(".codeagent");
            Files.createDirectories(dir);
            Path file = dir.resolve("wiki.md");
            Files.writeString(file, md.toString());
            path = file.toString();
        } catch (Exception e) {
            return ToolResult.ok("[CodebaseWiki] 百科内容已生成但落盘失败：" + e.getMessage() + "\n\n"
                    + brief(cards) + staleFactsSuffix(stale, plan));
        }
        return ToolResult.ok("[CodebaseWiki] 已生成 " + path + "\n\n" + brief(cards) + staleFactsSuffix(stale, plan));
    }

    /** 过期事实随工具返回文本带标注（不改 AgentLoop 注入链路，标注在工具侧完成）。 */
    private static String staleFactsSuffix(boolean stale, WikiPlan.Plan plan) {
        if (!stale || plan.facts().isEmpty()) {
            return "";
        }
        return "\n\n" + STALE_MARK + "以下权威事实定稿后源码已变更，仅作线索，请以当前代码为准：\n- "
                + String.join("\n- ", plan.facts());
    }

    /**
     * 事实新鲜度判定：基线记录事实内容指纹 + 当时的工作区指纹。
     * 事实被用户编辑过 → 重新定基线（不算过期）；事实未变但源码指纹变了 → 过期。
     * 基线缺失/指纹不可算时按新鲜处理，避免误报。
     */
    private static boolean factsStale(Path ws, List<String> facts) {
        if (facts.isEmpty()) {
            return false;
        }
        String factsSig = sha256(String.join("\n", facts));
        String wsSig = workspaceFingerprint(ws);
        if (factsSig.isEmpty() || wsSig.isEmpty()) {
            return false;
        }
        Path baseline = ws.resolve(".codeagent").resolve(BASELINE_FILE);
        try {
            if (Files.isRegularFile(baseline)) {
                Map<String, Object> m = Json.readMap(Files.readString(baseline));
                if (factsSig.equals(m.get("facts_sig")) && m.get("ws_sig") instanceof String oldWs) {
                    return !wsSig.equals(oldWs);
                }
            }
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("facts_sig", factsSig);
            rec.put("ws_sig", wsSig);
            Files.createDirectories(baseline.getParent());
            Files.writeString(baseline, Json.write(rec));
        } catch (Exception ignored) {
            // 基线读写失败按新鲜处理，百科生成不受影响
        }
        return false;
    }

    /** 工作区指纹：可索引文件的 路径+mtime+size 摘要；源码任何改动都会改变指纹。 */
    private static String workspaceFingerprint(Path ws) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Path f : IndexFiles.collect(ws)) {
                md.update(ws.relativize(f).toString().getBytes(StandardCharsets.UTF_8));
                md.update((Files.getLastModifiedTime(f).toMillis() + ":" + Files.size(f))
                        .getBytes(StandardCharsets.UTF_8));
            }
            return hex(md.digest());
        } catch (Exception e) {
            return "";
        }
    }

    private static String sha256(String s) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "";
        }
    }

    private static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (byte b : d) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /** 知识预干预入口：从当前模块索引起草计划模板；已有计划不覆盖，提示直接编辑。 */
    private ToolResult initPlan(Path ws, List<ModuleIndex.Card> cards) {
        Path f = WikiPlan.file(ws);
        try {
            if (Files.isRegularFile(f)) {
                WikiPlan.Plan existing = WikiPlan.load(ws);
                return ToolResult.ok("[CodebaseWiki] 计划已存在：" + f + "（不覆盖）。"
                        + "直接编辑 outline/modules/facts/notes 后重新调用 CodebaseWiki 生效。"
                        + (existing.empty() ? "当前计划为空模板。" : "当前事实 " + existing.facts().size() + " 条。"));
            }
            Files.createDirectories(f.getParent());
            Files.writeString(f, WikiPlan.template(cards));
            return ToolResult.ok("[CodebaseWiki] 已生成知识预干预计划模板 " + f
                    + "（模块 " + cards.size() + " 个）。请用户补充：facts=权威事实（开轮即注入证据包）、"
                    + "outline=模块大纲顺序、modules.<名>.description=模块职责备注、notes=作者备注；"
                    + "编辑后再调用 CodebaseWiki 刷新百科。");
        } catch (Exception e) {
            return ToolResult.fail("[CodebaseWiki] 计划模板落盘失败：" + e.getMessage());
        }
    }

    private static String langs(ModuleIndex.Card c) {
        List<String> parts = new ArrayList<>();
        c.languages().forEach((k, v) -> parts.add(k + "×" + v));
        return String.join(" ", parts);
    }

    private static String brief(List<ModuleIndex.Card> cards) {
        StringJoiner sj = new StringJoiner("；");
        int limit = Math.min(cards.size(), 20);
        for (int i = 0; i < limit; i++) {
            ModuleIndex.Card c = cards.get(i);
            sj.add(c.name() + "(" + c.files() + " 文件/" + c.tests() + " 测试)");
        }
        if (cards.size() > limit) {
            sj.add("等 " + cards.size() + " 个模块");
        }
        return sj.toString();
    }
}
