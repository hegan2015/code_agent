package com.codeagent.tool.builtin;

import com.codeagent.index.ModuleIndex;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 模块地图：给出工作区的模块划分、语言构成、关键类型与入口文件，用于先建全局认知再选文件。 */
@Component
public class ModuleMapTool implements Tool {

    private final ModuleIndex modules;

    public ModuleMapTool(ModuleIndex modules) {
        this.modules = modules;
    }

    @Override
    public String name() {
        return "ModuleMap";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "查看工作区模块地图：每个模块的文件数、语言构成、关键类型与入口文件。"
                        + "接手陌生仓库、或不确定该读哪个目录时先用它建全局认知；"
                        + "已知文件名/符号时用 Glob/SymbolSearch，不要为此调它。",
                Schemas.props(
                        "module", Schemas.prop("string", "只看名字包含该片段的模块（可选）"),
                        "max_modules", Schemas.prop("integer", "最多显示模块数 1~40，默认 12")),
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
        if (!Files.isDirectory(ws)) {
            return ToolResult.fail("工作区不存在：" + ws);
        }
        String filter = args.get("module") instanceof String s ? s.strip().toLowerCase(Locale.ROOT) : "";
        int k = Math.max(1, Math.min(40, ReadFileTool.intArg(args, "max_modules", 12)));
        List<ModuleIndex.Card> cards = modules.cards(ws);
        List<ModuleIndex.Card> shown = cards.stream()
                .filter(c -> filter.isEmpty() || c.name().toLowerCase(Locale.ROOT).contains(filter))
                .limit(k)
                .toList();
        StringBuilder head = new StringBuilder("[ModuleMap] 工作区 ").append(ws)
                .append(" | 模块 ").append(cards.size());
        if (!filter.isEmpty()) {
            head.append(" · 过滤「").append(filter).append("」命中 ").append(shown.size());
        }
        if (shown.isEmpty()) {
            return ToolResult.ok(head + "\n[无结果] 没有匹配的模块；换 module 片段或去掉过滤。");
        }
        StringBuilder body = new StringBuilder(head);
        for (int i = 0; i < shown.size(); i++) {
            ModuleIndex.Card c = shown.get(i);
            body.append('\n').append(i + 1).append(". ").append(c.name())
                    .append(" | 文件 ").append(c.files()).append(" · 测试 ").append(c.tests());
            if (!c.languages().isEmpty()) {
                body.append(" · 语言 ");
                int n = 0;
                for (Map.Entry<String, Integer> e : c.languages().entrySet()) {
                    if (n++ > 0) {
                        body.append(",");
                    }
                    body.append(e.getKey()).append('×').append(e.getValue());
                }
            }
            if (!c.keyTypes().isEmpty()) {
                body.append("\n   关键类型：").append(String.join(", ", c.keyTypes()));
            }
            if (!c.entries().isEmpty()) {
                body.append("\n   入口：").append(String.join(", ", c.entries()));
            }
        }
        if (cards.size() > shown.size()) {
            body.append("\n[共 ").append(cards.size()).append(" 个模块，已显示 ").append(shown.size())
                    .append(" 个；可调高 max_modules 或用 module 过滤]");
        }
        body.append("\n[口径] 模块按路径首段划分，src/ 与根级文件归 (root)；"
                + "关键类型来自符号索引的顶层类型（每模块最多 8 个），入口为常见启动文件名。");
        return ToolResult.ok(body.toString());
    }
}
