package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentSession;
import com.codeagent.index.ModuleIndex;
import com.codeagent.index.SymbolIndex;
import com.codeagent.index.WikiPlan;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 权威事实新鲜度：事实定稿后源码变更，再生成/读取时事实带「过期·仅作线索」标注；事实更新后重新定基线。 */
class CodebaseWikiFreshnessTest {

    private static final String MARK = "[过期·源码已变更，仅作线索]";

    @TempDir
    Path ws;

    private final CodebaseWikiTool tool = new CodebaseWikiTool(new ModuleIndex(new SymbolIndex()));

    private ToolContext ctx() {
        AgentSession s = new AgentSession("s_wiki_fresh", ws, "local-stub");
        return new ToolContext(s, ws, List.of());
    }

    private void write(String rel, String content) throws Exception {
        Path f = ws.resolve(rel);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    private void writePlan(String fact) throws Exception {
        Path plan = WikiPlan.file(ws);
        Files.createDirectories(plan.getParent());
        Files.writeString(plan, "{\"facts\":[\"" + fact + "\"]}");
    }

    @Test
    void sourceChangeMarksFactsStaleUntilFactsUpdated() throws Exception {
        write("server/src/main/java/demo/Api.java", "package demo;\npublic class Api {}\n");
        writePlan("默认模型 deepseek-flash");

        // 首次生成：事实刚定稿，不应带过期标注
        ToolResult first = tool.execute(ctx(), Map.of());
        assertTrue(first.ok);
        assertFalse(first.text.contains(MARK), "首次生成不应标过期：\n" + first.text);
        String md1 = Files.readString(ws.resolve(".codeagent/wiki.md"));
        assertFalse(md1.contains(MARK));
        assertTrue(md1.contains("默认模型 deepseek-flash"));

        // 源码变更后再读取：事实文本前带过期标注（工具返回与落盘 wiki 都带）
        write("server/src/main/java/demo/Api.java", "package demo;\npublic class Api { int added; }\n");
        ToolResult second = tool.execute(ctx(), Map.of());
        assertTrue(second.ok);
        assertTrue(second.text.contains(MARK), "源码变更后工具返回应带过期标注：\n" + second.text);
        assertTrue(second.text.contains("默认模型 deepseek-flash"), "过期事实仍应作为线索呈现");
        String md2 = Files.readString(ws.resolve(".codeagent/wiki.md"));
        assertTrue(md2.contains(MARK + " 默认模型 deepseek-flash") || md2.contains(MARK),
                "落盘 wiki 的事实行应带过期标注：\n" + md2);

        // 再次生成（源码未再变）：标注持续存在，直到用户更新事实
        ToolResult third = tool.execute(ctx(), Map.of());
        assertTrue(third.text.contains(MARK), "事实未更新前过期标注应持续");

        // 用户更新事实 → 重新定基线，不再标过期
        writePlan("默认模型 deepseek-pro");
        ToolResult fourth = tool.execute(ctx(), Map.of());
        assertTrue(fourth.ok);
        assertFalse(fourth.text.contains(MARK), "事实更新后应重新定基线：\n" + fourth.text);
    }
}