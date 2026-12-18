package com.codeagent.index;

import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import com.codeagent.tool.builtin.SymbolSearchTool;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SymbolIndexTest {

    @TempDir
    Path temp;

    private final SymbolIndex index = new SymbolIndex();

    private void write(String rel, String content) throws Exception {
        Path f = temp.resolve(rel);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    @Test
    void findsJavaTypeMethodAndCtorWithLines() throws Exception {
        write("src/demo/ModelRouter.java", """
                package demo;

                public class ModelRouter {
                    private final String name;

                    public ModelRouter(String name) {
                        this.name = name;
                    }

                    public Decision routeStrong(AgentSession s) {
                        return decide(s);
                    }

                    private static boolean preferCheap(AgentSession s) {
                        return false;
                    }
                }
                """);

        List<SymbolIndex.Symbol> defs = index.find(temp, "ModelRouter", 10);
        assertEquals("ModelRouter", defs.get(0).name());
        assertEquals("class", defs.get(0).kind());
        assertEquals(3, defs.get(0).line());
        assertTrue(defs.stream().anyMatch(s -> s.name().equals("ModelRouter") && s.kind().equals("ctor")));

        List<SymbolIndex.Symbol> prefix = index.find(temp, "route", 10);
        assertEquals("routeStrong", prefix.get(0).name());
        assertEquals("method", prefix.get(0).kind());
        assertEquals("ModelRouter", prefix.get(0).owner());
        assertEquals(10, prefix.get(0).line());

        List<SymbolIndex.Symbol> camel = index.find(temp, "preferCheap", 10);
        assertEquals(1, camel.size());
        assertEquals(14, camel.get(0).line());
    }

    @Test
    void javaNoiseLinesAreNotSymbols() throws Exception {
        write("src/demo/Noise.java", """
                package demo;

                class Noise {
                    void run(int n) {
                        for (int i = 0; i < n; i++) {
                            if (i > 0) {
                                System.out.println(i);
                            }
                        }
                    }
                }
                """);
        List<SymbolIndex.Symbol> defs = index.find(temp, "run", 10);
        assertEquals(1, defs.size());
        assertEquals("Noise", defs.get(0).owner());
        assertFalse(defs.stream().anyMatch(s -> s.name().equals("if") || s.name().equals("for")));
    }

    @Test
    void findsJsTsAndPythonSymbols() throws Exception {
        write("web/app.ts", """
                export function routeStrong(s: Session): string {
                  return s.model;
                }
                export const preferCheap = (s: Session) => false;
                export class Router {}
                """);
        write("py/tool.py", """
                class Runner:
                    def run(self):
                        pass
                """);

        assertEquals("function", index.find(temp, "routeStrong", 5).get(0).kind());
        assertEquals("Router", index.find(temp, "Router", 5).get(0).name());
        assertEquals("preferCheap", index.find(temp, "preferCheap", 5).get(0).name());
        assertEquals("class", index.find(temp, "Runner", 5).get(0).kind());
        assertEquals("run", index.find(temp, "run", 5).get(0).name());
    }

    @Test
    void referencesExcludeDefinitionLines() throws Exception {
        write("src/demo/ModelRouter.java", """
                class ModelRouter {
                    String routeStrong(Object s) {
                        return "";
                    }
                }
                """);
        write("src/demo/Entry.java", """
                class Entry {
                    String go(ModelRouter router, Object s) {
                        return router.routeStrong(s);
                    }
                }
                """);

        List<SymbolIndex.Ref> refs = index.references(temp, "routeStrong", 10);
        assertTrue(refs.stream().anyMatch(r -> r.path().endsWith("Entry.java") && r.line() == 3));
        assertFalse(refs.stream().anyMatch(r -> r.path().endsWith("ModelRouter.java")));
    }

    @Test
    void toolRendersDefsAndRefs() throws Exception {
        write("src/demo/ModelRouter.java", """
                class ModelRouter {
                    Decision routeStrong(AgentSession s) {
                        return null;
                    }
                }
                """);
        write("src/demo/Use.java", """
                class Use {
                    void go(ModelRouter r, AgentSession s) {
                        r.routeStrong(s);
                    }
                }
                """);
        SymbolSearchTool tool = new SymbolSearchTool(index);
        ToolResult r = tool.execute(new ToolContext(null, temp, List.of()),
                Map.of("query", "routeStrong", "mode", "both", "max_results", 5));
        assertTrue(r.ok);
        assertTrue(r.text.contains("[定义]"));
        assertTrue(r.text.contains("ModelRouter.java:2"));
        assertTrue(r.text.contains("[引用]"));
        assertTrue(r.text.contains("Use.java:3"));
    }

    @Test
    void extractsExtendsImplementsRelations() throws Exception {
        write("src/demo/Api.java", "interface Api {\n    void run();\n}\n");
        write("src/demo/Base.java", "class Base {\n}\n");
        write("src/demo/Impl.java", """
                class Impl extends Base implements Api, Runnable {
                    public void run() {}
                }
                """);

        List<SymbolIndex.Relation> rels = index.relations(temp);
        assertTrue(rels.stream().anyMatch(r -> r.type().equals("extends") && r.target().equals("Base")
                && r.path().endsWith("Impl.java") && r.line() == 1));
        assertTrue(rels.stream().anyMatch(r -> r.type().equals("implements") && r.target().equals("Api")));
        assertTrue(rels.stream().anyMatch(r -> r.type().equals("implements") && r.target().equals("Runnable")));

        List<SymbolIndex.Relation> impls = index.implementations(temp, "Api", 10);
        assertEquals(1, impls.size());
        assertEquals("class", impls.get(0).kind());
        assertTrue(index.implementations(temp, "Unknown", 10).isEmpty());
    }

    @Test
    void toolImplModeListsImplementations() throws Exception {
        write("src/demo/Api.java", "interface Api {\n    void run();\n}\n");
        write("src/demo/Impl.java", """
                class Impl implements Api {
                    public void run() {}
                }
                """);
        SymbolSearchTool tool = new SymbolSearchTool(index);
        ToolResult r = tool.execute(new ToolContext(null, temp, List.of()),
                Map.of("query", "Api", "mode", "impl", "max_results", 5));
        assertTrue(r.ok);
        assertTrue(r.text.contains("[实现]"));
        assertTrue(r.text.contains("Impl.java:1"));
    }

    @Test
    void toolImpactModeListsDirectAndOneHopCallers() throws Exception {
        write("src/demo/Router.java", """
                class Router {
                    Decision routeStrong(Object s) {
                        return null;
                    }
                }
                """);
        write("src/demo/Use.java", """
                class Use {
                    void go(Router r, Object s) {
                        r.routeStrong(s);
                    }
                }
                """);
        write("src/demo/Main.java", """
                class Main {
                    void boot(Use u, Router r, Object s) {
                        u.go(r, s);
                    }
                }
                """);
        SymbolSearchTool tool = new SymbolSearchTool(index);
        ToolResult r = tool.execute(new ToolContext(null, temp, List.of()),
                Map.of("query", "routeStrong", "mode", "impact", "max_results", 10));
        assertTrue(r.ok);
        assertTrue(r.text.contains("mode=impact"));
        assertTrue(r.text.contains("[影响面]"));
        assertTrue(r.text.contains("高] 直接引用 · Use.go"));
        assertTrue(r.text.contains("中] 一跳调用 · 经由 Use.go"));
        assertTrue(r.text.contains("Main.java:3"));
    }

    @Test
    void toolContextModeShowsCallersCalleesAndImports() throws Exception {
        write("src/demo/Store.java", """
                package demo;

                import java.util.List;
                import java.util.Map;

                public class Store {
                    List<String> load(String k) {
                        return read(k);
                    }

                    List<String> read(String k) {
                        return List.of();
                    }
                }
                """);
        write("src/demo/Use.java", """
                package demo;

                class Use {
                    void go(Store s) {
                        s.load("k");
                    }
                }
                """);
        SymbolSearchTool tool = new SymbolSearchTool(index);
        ToolResult r = tool.execute(new ToolContext(null, temp, List.of()),
                Map.of("query", "load", "mode", "context", "max_results", 5));
        assertTrue(r.ok, r.text);
        assertTrue(r.text.contains("mode=context"));
        assertTrue(r.text.contains("[调用者]"));
        assertTrue(r.text.contains("Use.java:5"));
        assertTrue(r.text.contains("[被调用]"));
        assertTrue(r.text.contains("read"));
        assertTrue(r.text.contains("[依赖 import]"));
        assertTrue(r.text.contains("java.util.List"));
    }

    @Test
    void toolImpactWeighsTypeVisibilityAndDocs() throws Exception {
        write("src/a/api/Router.java", """
                package a.api;

                public class Router {
                    public void routeStrong(Object s) {
                    }
                }
                """);
        write("src/b/use/Use.java", """
                package b.use;

                import a.api.Router;

                class Use {
                    void go(Router r, Object s) {
                        r.routeStrong(s);
                    }
                }
                """);
        write("src/b/other/Rogue.java", """
                package b.other;

                class Rogue {
                    void no(Object r, Object s) {
                        ((Router) r).routeStrong(s);
                    }
                }
                """);
        write("docs/notes.md", "routeStrong 在文档里被提及。\n");

        SymbolSearchTool tool = new SymbolSearchTool(index);
        ToolResult r = tool.execute(new ToolContext(null, temp, List.of()),
                Map.of("query", "routeStrong", "mode", "impact", "max_results", 10));
        assertTrue(r.ok);
        assertTrue(r.text.contains("高] 直接引用 · Use.go"), r.text);
        assertTrue(r.text.contains("中] 直接引用 · Rogue.no"), r.text);
        assertTrue(r.text.contains("低] 直接引用"), r.text);
        assertTrue(r.text.contains("低 1"), r.text);
    }

    @Test
    void extractsConfigKeysAsSymbols() throws Exception {
        write("cfg/application.yml", """
                server:
                  port: 8104
                codeagent.home: /tmp/x
                """);
        List<SymbolIndex.Symbol> defs = index.find(temp, "port", 5);
        assertEquals(1, defs.size());
        assertEquals("config", defs.get(0).kind());
        assertEquals(2, defs.get(0).line());
        assertEquals(1, index.find(temp, "codeagent.home", 5).size());
    }

    @Test
    void parsesCFunctionsAndMethods() throws Exception {
        write("src/native/counter.c", """
                #include <stdio.h>

                static int add(int a, int b) {
                    if (a > 0) {
                        return a + b;
                    }
                    return b;
                }

                int main(int argc, char **argv) {
                    return add(1, 2);
                }
                """);
        write("src/native/router.cpp", """
                class Router {
                public:
                    int route(int x) const;
                };

                int Router::route(int x) const {
                    return x;
                }

                Router::Router(int seed) : seed_(seed) {
                }

                void helper() {
                    for (int i = 0; i < 3; i++) {
                    }
                }
                """);
        SymbolIndex.Symbol add = index.find(temp, "add", 5).get(0);
        assertEquals("function", add.kind());
        assertEquals(3, add.line());
        assertEquals("function", index.find(temp, "main", 5).get(0).kind());
        SymbolIndex.Symbol route = index.find(temp, "route", 5).get(0);
        assertEquals("function", route.kind());
        assertEquals("Router", route.owner());
        assertEquals(6, route.line());
        assertTrue(index.find(temp, "Router", 10).stream()
                .anyMatch(s -> s.kind().equals("function") && "Router".equals(s.owner())));
        assertEquals("function", index.find(temp, "helper", 5).get(0).kind());
        assertFalse(index.find(temp, "if", 5).stream().anyMatch(s -> s.kind().equals("function")));
    }

    @Test
    void watchInvalidatesSymbolSnapshotWithinTtl() throws Exception {
        write("src/demo/A.java", "class A {\n    void first() {}\n}\n");
        assertTrue(index.find(temp, "first", 5).stream().anyMatch(s -> s.name().equals("first")));
        write("src/demo/B.java", "class B {\n    void secondMarker() {}\n}\n");
        AtomicBoolean found = new AtomicBoolean();
        Awaitility.await().atMost(Duration.ofSeconds(8))
                .pollInterval(Duration.ofMillis(100))
                .until(() -> {
                    found.set(index.find(temp, "secondMarker", 5).stream()
                            .anyMatch(s -> s.name().equals("secondMarker")));
                    return found.get();
                });
        assertTrue(found.get(), "新增文件后符号索引应在 TTL 内立即可见");
    }

    @Test
    void byPathAndEnclosingFindOwnerSymbol() throws Exception {
        write("src/demo/ModelRouter.java", """
                class ModelRouter {
                    Decision routeStrong(AgentSession s) {
                        return decide(s);
                    }
                }
                """);
        Map<String, List<SymbolIndex.Symbol>> byPath = index.byPath(temp);
        List<SymbolIndex.Symbol> file = byPath.get("src/demo/ModelRouter.java");
        assertTrue(file != null && file.size() >= 2);
        SymbolIndex.Symbol owner = SymbolIndex.enclosing(file, 3);
        assertEquals("routeStrong", owner.name());
        assertEquals("ModelRouter", owner.owner());
        assertEquals("ModelRouter", SymbolIndex.enclosing(file, 1).name());
        assertEquals(null, SymbolIndex.enclosing(List.of(), 1));
    }
}
