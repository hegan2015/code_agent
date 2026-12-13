package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.ToolContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** passed 与 reusable 同一指纹口径：验收跑通后改工作区，旧证据必须失效。 */
class EvidencePassedFingerprintTest {

    @TempDir
    Path temp;

    private ToolContext ctx(Path ws, String id) {
        AgentSession s = new AgentSession(id, ws, "local-stub");
        return new ToolContext(s, ws, s.additionalDirectories);
    }

    @Test
    void passedBecomesFalseAfterWorkspaceFileChanged() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("ws1"));
        Files.writeString(ws.resolve("a.txt"), "v1");
        ToolContext ctx = ctx(ws, "s_fp1");

        Evidence.record(ctx, "t1", "echo ok", true, "exit_code=0");
        assertTrue(Evidence.passed(ws, "s_fp1", "t1", "echo ok"), "验收刚跑通且工作区未变，应通过");

        Files.writeString(ws.resolve("a.txt"), "v2-changed-content");
        assertFalse(Evidence.passed(ws, "s_fp1", "t1", "echo ok"), "验收后改过工作区文件，旧证据不能再算通过");
    }

    @Test
    void legacyEvidenceWithoutFingerprintIsNotPassed() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("ws2"));
        Path f = Evidence.file(ws, "s_fp2");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "{\"ts\":\"2026-01-01T00:00:00Z\",\"item_id\":\"t1\","
                + "\"command\":\"echo ok\",\"ok\":true,\"output\":\"old\"}\n");

        assertFalse(Evidence.passed(ws, "s_fp2", "t1", "echo ok"), "没有工作区指纹的旧证据不能盲目算通过");
    }

    @Test
    void failedEvidenceOrChangedCommandStillNotPassed() throws Exception {
        Path ws = Files.createDirectory(temp.resolve("ws3"));
        ToolContext ctx = ctx(ws, "s_fp3");

        Evidence.record(ctx, "t1", "echo ok", false, "exit_code=1");
        assertFalse(Evidence.passed(ws, "s_fp3", "t1", "echo ok"));

        Evidence.record(ctx, "t1", "echo ok", true, "exit_code=0");
        assertFalse(Evidence.passed(ws, "s_fp3", "t1", "echo other"), "换验收命令即失效");
        assertTrue(Evidence.passed(ws, "s_fp3", "t1", "  "), "空验收不要求证据（保持原语义）");
    }
}