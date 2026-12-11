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

class CodebaseWikiPlanTest {

    @TempDir
    Path ws;

    private final CodebaseWikiTool tool = new CodebaseWikiTool(new ModuleIndex(new SymbolIndex()));

    private ToolContext ctx() {
        AgentSession s = new AgentSession("s_wiki", ws, "local-stub");
        return new ToolContext(s, ws, List.of());
    }

    private void write(String rel, String content) throws Exception {
        Path f = ws.resolve(rel);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    private void seedModules() throws Exception {
        write("server/src/main/java/demo/Api.java", "package demo;\npublic class Api {}\n");
        write("web/src/App.tsx", "export default function App() { return null; }\n");
    }

    @Test
    void initPlanCreatesTemplateAndNeverOverwrites() throws Exception {
        seedModules();
        ToolResult first = tool.execute(ctx(), Map.of("init_plan", true));
        assertTrue(first.ok);
        Path plan = WikiPlan.file(ws);
        assertTrue(Files.isRegularFile(plan));
        String tpl = Files.readString(plan);
        assertTrue(tpl.contains("server") && tpl.contains("web"));

        Files.writeString(plan, tpl.replace("\"facts\" : [ ]", "\"facts\" : [\"用户事实\"]")
                .replace("\"facts\":[]", "\"facts\":[\"用户事实\"]"));
        ToolResult second = tool.execute(ctx(), Map.of("init_plan", true));
        assertTrue(second.ok);
        assertTrue(second.text.contains("不覆盖"));
        assertTrue(Files.readString(plan).contains("用户事实"), "已有计划不能被模板覆盖");
    }

    @Test
    void generationAppliesOutlineFactsAndModuleNotes() throws Exception {
        seedModules();
        Path plan = WikiPlan.file(ws);
        Files.createDirectories(plan.getParent());
        Files.writeString(plan, """
                {"outline":["web","server"],
                 "modules":{"server":{"description":"后端服务，入口 Api"}},
                 "facts":["默认模型 deepseek-flash"],
                 "notes":"百科由用户预干预"}
                """);
        ToolResult r = tool.execute(ctx(), Map.of());
        assertTrue(r.ok);
        String md = Files.readString(ws.resolve(".codeagent/wiki.md"));
        assertTrue(md.contains("权威事实"));
        assertTrue(md.contains("默认模型 deepseek-flash"));
        assertTrue(md.contains("后端服务，入口 Api"));
        assertTrue(md.contains("百科由用户预干预"));
        assertTrue(md.indexOf("## web") < md.indexOf("## server"), "大纲点名的模块排前");
        assertTrue(md.contains(WikiPlan.FILE));
    }

    @Test
    void withoutPlanGenerationUnchanged() throws Exception {
        seedModules();
        ToolResult r = tool.execute(ctx(), Map.of());
        assertTrue(r.ok);
        String md = Files.readString(ws.resolve(".codeagent/wiki.md"));
        assertFalse(md.contains("权威事实"));
        assertFalse(md.contains("已应用知识预干预计划"));
    }
}