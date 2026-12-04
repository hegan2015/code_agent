package com.codeagent.memory;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryServiceTest {

    @TempDir
    Path temp;

    @Test
    void injectionIsCappedAcrossLayersAndSaysSo() throws Exception {
        AppProps props = new AppProps();
        props.setHome(temp.resolve("home").toString());
        Path ws = temp.resolve("ws");
        Path memory = ws.resolve(".codeagent/memory");
        Files.createDirectories(memory);
        Files.writeString(memory.resolve("MEMORY.md"),
                "- [a](a.md) — a\n- [b](b.md) — b\n- [c](c.md) — c\n" + "x".repeat(3900));
        for (String name : new String[]{"a.md", "b.md", "c.md"}) {
            Files.writeString(memory.resolve(name), "y".repeat(2500));
        }

        AgentSession s = new AgentSession("s_test", ws, "local-stub");
        String injected = new MemoryService(props).inject(s);

        assertTrue(injected.contains("记忆注入已达上限 8000 字符"), injected.length() + " 未触达总量上限");
        assertTrue(injected.contains("ReadFile"), "截断提示须给出替代路径");
        assertTrue(injected.length() < 8600, "总量须明显低于 9000：" + injected.length());
    }

    @Test
    void smallMemoryIsInjectedWhole() throws Exception {
        AppProps props = new AppProps();
        props.setHome(temp.resolve("home2").toString());
        Path ws = temp.resolve("ws2");
        Files.createDirectories(ws.resolve(".codeagent/memory"));
        Files.writeString(ws.resolve(".codeagent/memory/MEMORY.md"), "- [偏好](pref.md) — 中文\n");
        Files.writeString(ws.resolve(".codeagent/memory/pref.md"), "# 偏好\n默认中文\n");

        String injected = new MemoryService(props).inject(new AgentSession("s_test2", ws, "local-stub"));

        assertTrue(injected.contains("默认中文"));
        assertFalse(injected.contains("已达上限"));
        assertEquals(1, injected.split("默认中文", -1).length - 1);
    }
}
