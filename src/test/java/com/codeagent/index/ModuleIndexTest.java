package com.codeagent.index;

import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import com.codeagent.tool.builtin.ModuleMapTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModuleIndexTest {

    @TempDir
    Path temp;

    private final SymbolIndex symbols = new SymbolIndex();
    private final ModuleIndex index = new ModuleIndex(symbols);

    private void write(String rel, String content) throws Exception {
        Path f = temp.resolve(rel);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    @Test
    void groupsFilesIntoModulesWithTypesAndEntries() throws Exception {
        write("server/src/main/java/demo/ApiApplication.java", """
                package demo;
                public class ApiApplication {
                    public static void main(String[] args) {}
                }
                """);
        write("server/src/main/java/demo/Router.java", """
                package demo;
                public class Router {
                }
                """);
        write("server/src/test/java/demo/RouterTest.java", """
                package demo;
                class RouterTest {
                }
                """);
        write("web/src/App.tsx", "export default function App() { return null; }\n");
        write("README.md", "# demo\n");
        write("src/main/java/root/Core.java", "package root;\nclass Core {}\n");

        List<ModuleIndex.Card> cards = index.cards(temp);
        assertTrue(cards.stream().anyMatch(c -> c.name().equals("server")));
        ModuleIndex.Card server = cards.stream().filter(c -> c.name().equals("server")).findFirst().orElseThrow();
        assertEquals(3, server.files());
        assertEquals(1, server.tests());
        assertTrue(server.keyTypes().contains("Router"));
        assertTrue(server.entries().contains("server/src/main/java/demo/ApiApplication.java"));

        ModuleIndex.Card web = cards.stream().filter(c -> c.name().equals("web")).findFirst().orElseThrow();
        assertEquals(1, web.files());

        ModuleIndex.Card root = cards.stream().filter(c -> c.name().equals("(root)")).findFirst().orElseThrow();
        assertTrue(root.keyTypes().contains("Core"), "src/ 下的文件归入 (root)");

        assertEquals("(root)", ModuleIndex.moduleOf("pom.xml"));
        assertEquals("(root)", ModuleIndex.moduleOf("src/main/java/X.java"));
        assertEquals("service-a", ModuleIndex.moduleOf("service-a/src/main/java/Y.java"));

        try (var walk = Files.walk(temp.resolve(".codeagent/knowledge"))) {
            assertTrue(walk.anyMatch(p -> p.getFileName().toString().equals("modules.json")),
                    "模块卡应导出到 .codeagent/knowledge/<hash>/modules.json");
        }
    }

    @Test
    void toolListsModulesAndAppliesFilter() throws Exception {
        write("api/src/main/java/demo/A.java", "package demo;\nclass A {}\n");
        write("ui/src/main.ts", "export const x = 1;\n");
        ModuleMapTool tool = new ModuleMapTool(index);
        ToolResult all = tool.execute(new ToolContext(null, temp, List.of()), Map.of());
        assertTrue(all.ok, all.text);
        assertTrue(all.text.contains("api"));
        assertTrue(all.text.contains("ui"));

        ToolResult filtered = tool.execute(new ToolContext(null, temp, List.of()), Map.of("module", "ap"));
        assertTrue(filtered.ok, filtered.text);
        assertTrue(filtered.text.contains("api"));
        assertTrue(!filtered.text.contains("ui |"), filtered.text);
    }
}
