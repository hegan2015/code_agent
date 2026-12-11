package com.codeagent.memory;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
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
}