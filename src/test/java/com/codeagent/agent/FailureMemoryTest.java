package com.codeagent.agent;

import com.codeagent.config.AppProps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 跨会话失败模式记忆：同签名累计、窗口外剔除、禁用不读写、可重置。 */
class FailureMemoryTest {

    @TempDir
    Path temp;

    private AppProps props() {
        AppProps p = new AppProps();
        p.setHome(temp.toString());
        p.setFailureMemoryEnabled(true);
        p.setFailureMemoryWindowDays(30);
        return p;
    }

    @Test
    void countsPriorOccurrencesAndReturnsLastAttempt() {
        FailureMemory mem = new FailureMemory(props());
        FailureMemory.Advice first = mem.recordAndLookup("/ws", "./mvnw -o test", "Bash|A.java|can not find symbol",
                "compile", "A.java:12 cannot find symbol");
        assertNotNull(first);
        assertEquals(0, first.priorCount());
        assertEquals(1, first.totalCount());
        assertNull(first.lastCommand());

        FailureMemory.Advice second = mem.recordAndLookup("/ws2", "./mvnw -o -q test", "Bash|A.java|can not find symbol",
                "compile", "A.java:13 cannot find symbol");
        assertNotNull(second);
        assertEquals(1, second.priorCount());
        assertEquals(2, second.totalCount());
        assertEquals("./mvnw -o test", second.lastCommand());
        assertEquals("compile", second.lastKind());
        assertEquals("A.java:12 cannot find symbol", second.lastSummary());
        assertTrue(Files.exists(mem.file()));
    }

    @Test
    void skipsOldEntriesOutsideWindow() throws Exception {
        FailureMemory mem = new FailureMemory(props());
        Files.writeString(mem.file(),
                "{\"ts\":\"2020-01-01T00:00:00Z\",\"command\":\"old\",\"signature\":\"sig|a\",\"kind\":\"other\",\"summary\":\"old\"}\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);

        FailureMemory.Advice advice = mem.recordAndLookup("/ws", "new", "sig|a", "other", "new");

        assertNotNull(advice);
        assertEquals(0, advice.priorCount(), "窗口外的旧记录不计入");
        assertNull(advice.lastCommand());
    }

    @Test
    void disabledMemoryNeitherWritesNorReadsAndCanReset() {
        AppProps p = props();
        p.setFailureMemoryEnabled(false);
        FailureMemory disabled = new FailureMemory(p);
        assertNull(disabled.recordAndLookup("/ws", "cmd", "sig", "other", "sum"));
        assertFalse(Files.exists(disabled.file()));
        assertFalse(disabled.enabled());

        FailureMemory enabled = new FailureMemory(props());
        enabled.recordAndLookup("/ws", "cmd", "sig", "other", "sum");
        assertTrue(Files.exists(enabled.file()));
        enabled.reset();
        assertFalse(Files.exists(enabled.file()));
    }
}
