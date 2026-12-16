package com.codeagent.agent;

import com.codeagent.permission.PermissionMode;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolExecutor;
import com.codeagent.tool.ToolResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P2-7：验证通过证据复用（命令 + 相关文件指纹）与在线路由结果记录。 */
class AutoVerifierTest {

    private static final String CMD = "mvn -q test";

    @TempDir
    Path temp;

    private ToolExecutor executor;
    private AutoVerifier verifier;
    private AgentSession s;
    private ToolContext ctx;
    private final AgentEventListener out = (event, payload) -> {
    };
    private final List<Map<String, Object>> verifyRuns = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void setUp() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("ws"));
        Files.writeString(ws.resolve("Foo.java"), "class Foo {}\n");
        executor = mock(ToolExecutor.class);
        SessionEventBus bus = new SessionEventBus();
        WorkspaceWriteGate gate = new WorkspaceWriteGate();
        verifier = new AutoVerifier(executor, gate, bus, null);
        s = new AgentSession("s_av", ws, "local-stub");
        s.mode = PermissionMode.ASK;
        s.turnFiles = List.of(Map.of("path", "Foo.java"));
        ctx = new ToolContext(s, ws, List.of());
        bus.subscribe(s.id, (event, payload) -> {
            if ("verify_run".equals(event)) {
                verifyRuns.add(payload);
            }
        });
        when(executor.execute(any(), any(), any(), anyInt(), any())).thenReturn(ToolResult.ok("tests pass"));
    }

    private String lastHistory() {
        return s.history.get(s.history.size() - 1).content;
    }

    private static long durationMs(Map<String, Object> payload) {
        return ((Number) payload.get("duration_ms")).longValue();
    }

    @Test
    void passIsReusedWhenCommandAndFingerprintUnchanged() {
        assertTrue(verifier.autoVerify(s, ctx, out, 1, CMD));
        verify(executor, times(1)).execute(any(), any(), any(), anyInt(), any());
        assertEquals(1, verifyRuns.size());
        assertTrue(lastHistory().contains("验证已通过"));

        // 命令与文件指纹未变 → 直接复用，不重复执行
        assertTrue(verifier.autoVerify(s, ctx, out, 2, CMD));
        verify(executor, times(1)).execute(any(), any(), any(), anyInt(), any());
        assertEquals(2, verifyRuns.size());
        Map<String, Object> reused = verifyRuns.get(1);
        assertEquals(Boolean.TRUE, reused.get("reused"));
        assertEquals(Boolean.TRUE, reused.get("ok"));
        assertEquals(0L, durationMs(reused));
        assertEquals(2, reused.get("round"));
        assertEquals(CMD, reused.get("command"));
        assertFalse(s.extra.containsKey("verify_failed_turn"));
        assertTrue(lastHistory().contains("复用已通过证据"));
    }

    @Test
    void fingerprintChangeReExecutesThenReusesNewFingerprint() throws Exception {
        assertTrue(verifier.autoVerify(s, ctx, out, 1, CMD));
        Path f = s.workspace.resolve("Foo.java");
        Files.writeString(f, "class Foo { int y; }\n");
        Files.setLastModifiedTime(f, FileTime.fromMillis(Files.getLastModifiedTime(f).toMillis() + 2000));

        // 文件改动 → 指纹变化 → 正常重新执行
        assertTrue(verifier.autoVerify(s, ctx, out, 2, CMD));
        verify(executor, times(2)).execute(any(), any(), any(), anyInt(), any());
        assertNull(verifyRuns.get(1).get("reused"));

        // 新指纹已通过并缓存 → 再次调用复用
        assertTrue(verifier.autoVerify(s, ctx, out, 3, CMD));
        verify(executor, times(2)).execute(any(), any(), any(), anyInt(), any());
        assertEquals(Boolean.TRUE, verifyRuns.get(2).get("reused"));
    }

    @Test
    void failedVerifyIsNotReusedAndInvalidatesOldCache() throws Exception {
        when(executor.execute(any(), any(), any(), anyInt(), any())).thenReturn(ToolResult.fail("boom"));
        assertFalse(verifier.autoVerify(s, ctx, out, 1, CMD));
        assertEquals(Boolean.TRUE, s.extra.get("verify_failed_turn"));

        // 上次未通过 → 即使指纹一致也不复用
        when(executor.execute(any(), any(), any(), anyInt(), any())).thenReturn(ToolResult.ok("ok now"));
        assertTrue(verifier.autoVerify(s, ctx, out, 2, CMD));
        verify(executor, times(2)).execute(any(), any(), any(), anyInt(), any());
        assertFalse(s.extra.containsKey("verify_failed_turn"));

        // 通过后缓存生效
        assertTrue(verifier.autoVerify(s, ctx, out, 3, CMD));
        verify(executor, times(2)).execute(any(), any(), any(), anyInt(), any());
        assertEquals(Boolean.TRUE, verifyRuns.get(2).get("reused"));
    }

    @Test
    void failureAfterPreviousPassDropsCachedEvidence() throws Exception {
        when(executor.execute(any(), any(), any(), anyInt(), any())).thenReturn(ToolResult.ok("pass"));
        assertTrue(verifier.autoVerify(s, ctx, out, 1, CMD));

        // 文件被改后执行失败：旧通过证据作废
        Path f = s.workspace.resolve("Foo.java");
        Files.writeString(f, "class Foo { int z; }\n");
        Files.setLastModifiedTime(f, FileTime.fromMillis(Files.getLastModifiedTime(f).toMillis() + 3000));
        when(executor.execute(any(), any(), any(), anyInt(), any())).thenReturn(ToolResult.fail("fail"));
        assertFalse(verifier.autoVerify(s, ctx, out, 2, CMD));
        verify(executor, times(2)).execute(any(), any(), any(), anyInt(), any());

        // 文件被还原为上次通过时点内容与 mtime，也不得复用（上次执行未通过）
        Files.writeString(f, "class Foo {}\n");
        Files.setLastModifiedTime(f, FileTime.fromMillis(Files.getLastModifiedTime(f).toMillis() - 3000));
        when(executor.execute(any(), any(), any(), anyInt(), any())).thenReturn(ToolResult.ok("pass"));
        assertTrue(verifier.autoVerify(s, ctx, out, 3, CMD));
        verify(executor, times(3)).execute(any(), any(), any(), anyInt(), any());
    }

    @Test
    void noRelatedFilesNeverReuses() {
        s.turnFiles = List.of();
        assertTrue(verifier.autoVerify(s, ctx, out, 1, CMD));
        assertTrue(verifier.autoVerify(s, ctx, out, 2, CMD));
        verify(executor, times(2)).execute(any(), any(), any(), anyInt(), any());
        assertNull(verifyRuns.get(1).get("reused"), "拿不到相关文件路径时保守退回执行");
    }

    @Test
    void threeArgConstructorStillWorks() {
        AutoVerifier legacy = new AutoVerifier(executor, new WorkspaceWriteGate(), new SessionEventBus());
        // 无订阅者的事件总线不抛异常
        assertTrue(legacy.autoVerify(s, ctx, out, 1, CMD));
        verify(executor, times(1)).execute(any(), any(), any(), anyInt(), any());
    }

    @Test
    void evidenceFingerprintEncodesCommandAndFileState() throws Exception {
        Path f = s.workspace.resolve("Foo.java");
        String fp1 = AutoVerifier.evidenceFingerprint(s, "mvn test");
        assertNotNull(fp1);
        assertTrue(fp1.startsWith("mvn test|"), fp1);
        assertTrue(fp1.contains("Foo.java@"), fp1);

        Files.setLastModifiedTime(f, FileTime.fromMillis(Files.getLastModifiedTime(f).toMillis() + 5000));
        String fp2 = AutoVerifier.evidenceFingerprint(s, "mvn test");
        assertNotEquals(fp1, fp2, "mtime 变化必须改变指纹");
        assertNotEquals(fp2, AutoVerifier.evidenceFingerprint(s, "mvn -q test"), "命令不同指纹不同");

        // 文件不存在也编码进指纹（mtime 按 0）
        Files.delete(f);
        String fp3 = AutoVerifier.evidenceFingerprint(s, "mvn test");
        assertNotNull(fp3);
        assertTrue(fp3.contains("Foo.java@0;"), fp3);
        assertEquals(fp3, AutoVerifier.evidenceFingerprint(s, "mvn test"), "缺失文件指纹应稳定");

        // 空集合 → null（不复用）
        s.turnFiles = List.of();
        assertNull(AutoVerifier.evidenceFingerprint(s, "mvn test"));

        // focusFiles / readLedger 也计入相关文件
        s.focusFiles.add("Foo.java");
        assertNotNull(AutoVerifier.evidenceFingerprint(s, "mvn test"));
        s.focusFiles.clear();
        s.readLedger.put("Foo.java", new AgentSession.ReadLedger("deadbeef", 1, 1, false, 0L));
        assertNotNull(AutoVerifier.evidenceFingerprint(s, "mvn test"));
    }
}
