package com.codeagent.memory;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryServiceTest {

    @TempDir
    Path temp;

    private MemoryService service(String home) {
        AppProps props = new AppProps();
        props.setHome(temp.resolve(home).toString());
        return new MemoryService(props);
    }

    @Test
    void injectionIsOverviewOnlyAndPointsToSearch() throws Exception {
        Path ws = temp.resolve("ws");
        Path memory = ws.resolve(".codeagent/memory");
        Files.createDirectories(memory);
        Files.writeString(memory.resolve("MEMORY.md"),
                "- [a](a.md) — a\n- [b](b.md) — b\n- [c](c.md) — c\n");
        for (String name : new String[]{"a.md", "b.md", "c.md"}) {
            Files.writeString(memory.resolve(name), "---\ntype: reference\n---\n" + "y".repeat(2500));
        }

        String injected = service("home").inject(new AgentSession("s_test", ws, "local-stub"));

        assertTrue(injected.contains("总览"), injected);
        assertTrue(injected.contains("MemorySearch"), "须指路按需检索正文");
        assertFalse(injected.contains("yyyyy"), "非固定召回条目正文不应全量注入");
        assertTrue(injected.length() < 1500, "总览应远小于旧全量注入：" + injected.length());
    }

    @Test
    void userTypeEntriesAreFixedRecall() throws Exception {
        Path ws = temp.resolve("ws2");
        Path memory = ws.resolve(".codeagent/memory");
        Files.createDirectories(memory);
        Files.writeString(memory.resolve("MEMORY.md"), "- [偏好](pref.md) — 中文\n");
        Files.writeString(memory.resolve("pref.md"), "---\ntype: user\n---\n默认中文\n");

        String injected = service("home2").inject(new AgentSession("s_test2", ws, "local-stub"));

        assertTrue(injected.contains("默认中文"), "type=user 偏好应固定召回直注正文");
        assertTrue(injected.contains("固定召回"));
    }

    @Test
    void searchReturnsBodiesByTopic() throws Exception {
        Path ws = temp.resolve("ws3");
        Path memory = ws.resolve(".codeagent/memory");
        Files.createDirectories(memory);
        Files.writeString(memory.resolve("MEMORY.md"), "- [路由](routing.md) — 模型路由决策\n");
        Files.writeString(memory.resolve("routing.md"), "---\ntype: project\n---\n模型路由按能力画像选模\n");
        Files.writeString(memory.resolve("other.md"), "---\ntype: reference\n---\n无关条目\n");
        MemoryService svc = service("home3");
        AgentSession s = new AgentSession("s_test3", ws, "local-stub");

        String hit = svc.search(s, "模型路由", 3);
        assertTrue(hit.contains("模型路由按能力画像选模"), hit);
        assertFalse(hit.contains("无关条目"));

        String miss = svc.search(s, "zzzz不存在", 3);
        assertTrue(miss.contains("无命中"), miss);
    }

    @Test
    void governanceCreateUpdateDeleteKeepsIndexInSync() throws Exception {
        Path ws = temp.resolve("ws4");
        MemoryService svc = service("home4");

        MemoryService.Entry created = svc.write(ws, "project", null, "构建命令约定", "经验", "用 ./mvnw -o test\n第二行");
        assertTrue(created.name().matches("[\\w\\u4e00-\\u9fa5-]+"), created.name());
        assertTrue(created.body().contains("./mvnw -o test"));
        assertTrue(svc.entries(ws, null).stream().anyMatch(e -> e.name().equals(created.name())));

        Path index = ws.resolve(".codeagent/memory/MEMORY.md");
        assertTrue(Files.readString(index).contains("构建命令约定"), "索引应有标题");
        assertTrue(Files.readString(index).contains("(" + created.name() + ".md)"));

        MemoryService.Entry updated = svc.write(ws, "project", created.name(), "构建规范", "约束", "改用 ./mvnw -o -q test");
        assertTrue(updated.body().contains("./mvnw -o -q test"));
        assertTrue(updated.title().equals("构建规范"));
        assertTrue(updated.type().equals("约束"));
        String idx = Files.readString(index);
        assertTrue(idx.contains("[构建规范](" + created.name() + ".md)"), idx);
        assertFalse(idx.contains("[构建命令约定]("), "旧标题应被替换：" + idx);
        assertEquals(1, svc.entries(ws, "project").size(), "同名更新不应新增第二条");

        // 同名新建自动去重
        MemoryService.Entry dup = svc.write(ws, "project", null, "构建命令", "经验", "另一个");
        assertFalse(dup.name().equals(created.name()));

        assertTrue(svc.delete(ws, "project", created.name()));
        assertFalse(svc.delete(ws, "project", created.name()));
        assertFalse(Files.readString(index).contains("(" + created.name() + ".md)"), "删除后索引行应移除");
        assertFalse(svc.entries(ws, "project").stream().anyMatch(e -> e.name().equals(created.name())));
    }

    @Test
    void governanceRejectsTraversalAndUnknownScope() throws Exception {
        Path ws = temp.resolve("ws5");
        MemoryService svc = service("home5");
        assertThrows(IllegalArgumentException.class, () -> svc.read(ws, "project", "../secret"));
        assertThrows(IllegalArgumentException.class, () -> svc.read(ws, "project", "a/b"));
        assertThrows(IllegalArgumentException.class, () -> svc.read(ws, "project", "MEMORY"));
        assertThrows(IllegalArgumentException.class, () -> svc.write(ws, "global", "x", "t", "经验", "b"));
        svc.write(ws, "user", "pref", "偏好", "user", "中文回复");
        assertTrue(svc.entries(ws, "user").stream().anyMatch(e -> e.name().equals("pref")));
        assertTrue(svc.entries(ws, "project").isEmpty());
    }
}