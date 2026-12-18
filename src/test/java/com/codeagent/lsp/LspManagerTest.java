package com.codeagent.lsp;

import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LspManagerTest {

    @TempDir
    Path tmp;

    private SettingsStore store(Path home, String serversJson) throws Exception {
        Files.writeString(home.resolve("settings.json"),
                "{\"lsp\":{\"servers\":" + serversJson + "}}");
        AppProps props = new AppProps();
        props.setHome(home.toString());
        return new SettingsStore(props);
    }

    private String classpath() {
        String cp = System.getProperty("surefire.test.class.path");
        return cp == null || cp.isBlank() ? System.getProperty("java.class.path") : cp;
    }

    private String serverJson() throws Exception {
        return "[{\"name\":\"fake\",\"command\":[\"java\",\"-cp\","
                + Json.write(classpath())
                + ",\"com.codeagent.lsp.FakeLspServer\"],\"extensions\":[\"java\"]}]";
    }

    @Test
    void servesDefinitionReferencesDiagnosticsAndRename() throws Exception {
        Path ws = Files.createDirectory(tmp.resolve("ws"));
        Path file = ws.resolve("A.java");
        Files.writeString(file, "class A {\n  void f() {}\n  void g() { f(); }\n}\n");
        SettingsStore settings = store(tmp, serverJson());
        LspManager mgr = new LspManager(settings);
        try {
            LspClient client = mgr.clientFor(ws, file);
            assertEquals("fake", client.name());
            client.open(file);

            Map<String, Object> def = client.request("textDocument/definition",
                    Map.of("textDocument", Map.of("uri", file.toUri().toString()),
                            "position", Map.of("line", 2, "character", 10)), 8_000);
            assertTrue(def.get("result") instanceof List<?> defs && !defs.isEmpty());

            Map<String, Object> refs = client.request("textDocument/references",
                    Map.of("textDocument", Map.of("uri", file.toUri().toString()),
                            "position", Map.of("line", 2, "character", 10),
                            "context", Map.of("includeDeclaration", true)), 8_000);
            assertTrue(refs.get("result") instanceof List<?> rs && rs.size() == 2);

            List<Map<String, Object>> diags = client.awaitDiagnostics(file, 5_000);
            assertNotNull(diags);
            assertEquals("fake error", diags.get(0).get("message"));

            Map<String, Object> rename = client.request("textDocument/rename",
                    Map.of("textDocument", Map.of("uri", file.toUri().toString()),
                            "position", Map.of("line", 2, "character", 10),
                            "newName", "h"), 8_000);
            assertTrue(rename.get("result") instanceof Map<?, ?> m && m.containsKey("changes"));
        } finally {
            mgr.close();
        }
    }

    @Test
    void missingConfigGivesActionableError() throws Exception {
        Path ws = Files.createDirectory(tmp.resolve("ws2"));
        Path file = ws.resolve("A.java");
        Files.writeString(file, "class A {}\n");
        SettingsStore settings = store(tmp, "[]");
        LspManager mgr = new LspManager(settings);
        try {
            Exception e = assertThrows(Exception.class, () -> mgr.clientFor(ws, file));
            assertTrue(e.getMessage().contains("未配置 LSP 服务"));
        } finally {
            mgr.close();
        }
    }

    @Test
    void extensionMismatchListsConfiguredServers() throws Exception {
        Path ws = Files.createDirectory(tmp.resolve("ws3"));
        Path file = ws.resolve("a.py");
        Files.writeString(file, "print(1)\n");
        SettingsStore settings = store(tmp, serverJson());
        LspManager mgr = new LspManager(settings);
        try {
            Exception e = assertThrows(Exception.class, () -> mgr.clientFor(ws, file));
            assertTrue(e.getMessage().contains("没有匹配该文件扩展名"));
            assertTrue(e.getMessage().contains("fake"));
        } finally {
            mgr.close();
        }
    }

    @Test
    void explicitEmptyConfigDisablesAutoDetect() throws Exception {
        Path ws = Files.createDirectory(tmp.resolve("ws5"));
        SettingsStore settings = store(tmp, "[]");
        LspManager mgr = new LspManager(settings);
        try {
            assertTrue(mgr.servers(ws).isEmpty(), "显式 servers: [] 时不得回退自动发现");
        } finally {
            mgr.close();
        }
    }

    @Test
    void autoDetectMapsExtensionsWhenNoExplicitConfig() {
        List<LspManager.Server> found = LspManager.detectServers(
                exe -> exe.equals("jdtls") || exe.equals("clangd"));
        assertEquals(List.of("jdtls", "clangd"), found.stream().map(LspManager.Server::name).toList());
        assertTrue(found.get(0).extensions().contains("java"));
        assertTrue(found.get(1).extensions().contains("cpp"));
    }

    @Test
    void effectiveReportsConfigSource() throws Exception {
        Path ws = Files.createDirectory(tmp.resolve("ws6"));
        SettingsStore settings = store(tmp, "[]");
        LspManager mgr = new LspManager(settings);
        try {
            assertTrue(mgr.effective(ws).isEmpty());
        } finally {
            mgr.close();
        }
        SettingsStore configured = store(tmp, serverJson());
        LspManager mgr2 = new LspManager(configured);
        try {
            List<LspManager.Effective> eff = mgr2.effective(ws);
            assertEquals(1, eff.size());
            assertEquals("fake", eff.get(0).name());
            assertEquals("config", eff.get(0).source());
        } finally {
            mgr2.close();
        }
    }

    @Test
    void didChangeSyncsWrittenFileAndRefreshesDiagnostics() throws Exception {
        Path ws = Files.createDirectory(tmp.resolve("ws4"));
        Path file = ws.resolve("A.java");
        Files.writeString(file, "class A {}\n");
        SettingsStore settings = store(tmp, serverJson());
        LspManager mgr = new LspManager(settings);
        try {
            LspClient client = mgr.clientFor(ws, file);
            client.open(file);
            List<Map<String, Object>> d0 = client.awaitDiagnostics(file, 5_000);
            assertNotNull(d0);
            assertEquals("fake error", d0.get(0).get("message"));

            String v2 = "class A { int x = 1; }\n";
            Files.writeString(file, v2);
            mgr.invalidate(ws, file);
            List<Map<String, Object>> d1 = client.awaitDiagnostics(file, 5_000);
            assertNotNull(d1, "写后 invalidate 必须推 didChange 并带来新诊断");
            assertEquals("fake change v2 len" + v2.length(), d1.get(0).get("message"));

            String v3 = "class A { int x = 2; long y = 3; }\n";
            Files.writeString(file, v3);
            client.open(file);
            List<Map<String, Object>> d2 = client.awaitDiagnostics(file, 5_000);
            assertNotNull(d2, "已打开文件再 open 应走 didChange 同步而不是沿用旧快照");
            assertEquals("fake change v3 len" + v3.length(), d2.get(0).get("message"));

            Path other = ws.resolve("B.java");
            Files.writeString(other, "class B {}\n");
            mgr.invalidate(ws, other);
            assertNull(client.awaitDiagnostics(other, 300), "未打开的文件不受 invalidate 影响");
        } finally {
            mgr.close();
        }
    }
}
