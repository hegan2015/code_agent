package com.codeagent.tool.builtin;

import com.codeagent.index.ModuleIndex;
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
import java.util.StringJoiner;

/**
 * 代码库百科：把模块知识卡渲染成可读、可审阅的 .codeagent/wiki.md，
 * 让「有哪些模块、各管什么、入口在哪」成为落盘资产，而不是每次会话重新摸索。
 */
@Component
public class CodebaseWikiTool implements Tool {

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
                        + "返回总览与文件路径；生成后再针对需要的模块读取源码。",
                Schemas.props(),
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
        if (cards.isEmpty()) {
            return ToolResult.ok("[CodebaseWiki] 未识别到模块（工作区可能为空或只有根级文件）。");
        }
        StringBuilder md = new StringBuilder();
        md.append("# 代码库百科\n\n");
        md.append("> 由宿主从模块索引生成；只读产物，可随时重建。\n\n");
        md.append("| 模块 | 文件 | 测试 | 语言 | 关键类型 |\n|---|---|---|---|---|\n");
        for (ModuleIndex.Card c : cards) {
            md.append("| ").append(c.name()).append(" | ").append(c.files()).append(" | ")
                    .append(c.tests()).append(" | ").append(langs(c)).append(" | ")
                    .append(String.join("、", c.keyTypes())).append(" |\n");
        }
        md.append('\n');
        for (ModuleIndex.Card c : cards) {
            md.append("## ").append(c.name()).append("\n\n");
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
        String path = null;
        try {
            Path dir = ws.resolve(".codeagent");
            Files.createDirectories(dir);
            Path file = dir.resolve("wiki.md");
            Files.writeString(file, md.toString());
            path = file.toString();
        } catch (Exception e) {
            return ToolResult.ok("[CodebaseWiki] 百科内容已生成但落盘失败：" + e.getMessage() + "\n\n"
                    + brief(cards));
        }
        return ToolResult.ok("[CodebaseWiki] 已生成 " + path + "\n\n" + brief(cards));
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
