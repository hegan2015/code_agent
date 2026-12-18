package com.codeagent.sandbox;

import com.codeagent.config.AppProps;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandSandboxTest {

    @TempDir
    Path temp;

    @Test
    void modeOffNeverWraps() {
        AppProps props = new AppProps();
        props.setSandboxMode("off");
        CommandSandbox sandbox = new CommandSandbox(props);
        CommandSandbox.Wrapped w = sandbox.wrap(List.of("sh", "-c", "echo hi"), temp, temp);
        assertEquals("host", w.backend());
        assertFalse(w.sandboxed());
        assertEquals(List.of("sh", "-c", "echo hi"), w.argv());
    }

    @Test
    void profileAllowsWorkspaceAndExtraButNotHomeRoot() {
        AppProps props = new AppProps();
        props.setSandboxMode("auto");
        Path ws = temp.resolve("ws");
        Path extra = temp.resolve("extra");
        props.setSandboxExtraWritable(extra.toString());
        CommandSandbox sandbox = new CommandSandbox(props);
        String profile = sandbox.profile(ws, ws);
        assertTrue(profile.contains("(deny file-write*)"), profile);
        assertTrue(profile.contains("(subpath \"" + ws.toAbsolutePath().normalize() + "\")"), profile);
        assertTrue(profile.contains("(subpath \"" + extra.toAbsolutePath().normalize() + "\")"), profile);
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            assertFalse(profile.contains("(subpath \"" + home + "\")"), "不应放开整个家目录写入");
        }
        props.setSandboxAllowNetwork(false);
        assertTrue(new CommandSandbox(props).profile(ws, ws).contains("(deny network*)"));
    }

    @Test
    void seatbeltBlocksWritesOutsideWorkspace() throws Exception {
        AppProps props = new AppProps();
        props.setSandboxMode("auto");
        CommandSandbox sandbox = new CommandSandbox(props);
        Path ws = temp.resolve("sbx-ws");
        Files.createDirectories(ws);
        CommandSandbox.Wrapped wrapped = sandbox.wrap(List.of("sh", "-c", "true"), ws, ws);
        Assumptions.assumeTrue(wrapped.sandboxed(), "当前平台无可用沙箱后端");
        String home = System.getProperty("user.home");
        Path outside = Path.of(home, ".codeagent-sbx-probe-" + System.nanoTime());
        String cmd = "echo in > inside.txt && echo WROTE_IN || echo FAIL_IN; "
                + "echo out > '" + outside + "' 2>/dev/null && echo WROTE_OUT || echo DENIED_OUT; "
                + "touch '" + outside + "' 2>/dev/null && echo TOUCHED_OUT || echo DENY_TOUCH";
        CommandSandbox.Wrapped w = sandbox.wrap(List.of("sh", "-c", cmd), ws, ws);
        ProcessBuilder pb = new ProcessBuilder(w.argv());
        pb.directory(ws.toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(15, TimeUnit.SECONDS), "沙箱命令超时");
        assertTrue(out.contains("WROTE_IN"), out);
        assertTrue(out.contains("DENIED_OUT"), "不应允许写家目录：" + out);
        assertFalse(Files.exists(outside), "家目录探针文件不应被创建");
        assertTrue(Files.exists(ws.resolve("inside.txt")));
    }
}
