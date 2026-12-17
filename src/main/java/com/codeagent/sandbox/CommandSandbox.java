package com.codeagent.sandbox;

import com.codeagent.config.AppProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 命令沙箱：把 Bash 子进程放进操作系统级只读宿主 + 可写白名单的沙箱。
 * macOS 用系统自带 sandbox-exec（Seatbelt），Linux 探测 bubblewrap（bwrap）；
 * 不可用时按 sandbox-mode 决定退回宿主（auto）或拒绝执行（require）。
 * 默认放开工作区、临时目录与常见构建缓存写入，读与联网默认允许（可用配置收紧）。
 */
public class CommandSandbox {

    private static final Logger log = LoggerFactory.getLogger(CommandSandbox.class);
    private static final String SANDBOX_EXEC = "/usr/bin/sandbox-exec";

    /** 读写之外还允许写 /dev 的标准设备。 */
    private static final List<String> DEV_LITERALS = List.of("/dev/null", "/dev/tty", "/dev/stdout", "/dev/stderr");

    /** 常见构建缓存目录（相对用户主目录）：允许写但默认拒绝写其它家目录位置（如 ~/.zshrc、~/.ssh）。 */
    private static final List<String> HOME_CACHES = List.of(
            ".m2", ".gradle", ".cache", ".npm", ".yarn", ".pnpm-store", ".cargo", ".rustup",
            ".bundle", ".swiftpm", "Library/Caches", "go/pkg/mod", ".local/share");

    private final AppProps props;
    private volatile Boolean seatbeltReady;
    private volatile Boolean bwrapReady;
    private volatile String bwrapPath;

    public CommandSandbox(AppProps props) {
        this.props = props;
    }

    public record Wrapped(List<String> argv, String backend, String note) {
        public boolean sandboxed() {
            return !"host".equals(backend);
        }
    }

    public Wrapped wrap(List<String> argv, Path cwd, Path workspace) {
        String mode = props.getSandboxMode() == null ? "auto"
                : props.getSandboxMode().trim().toLowerCase(Locale.ROOT);
        if ("off".equals(mode) || "false".equals(mode) || "none".equals(mode)) {
            return new Wrapped(argv, "host", "");
        }
        boolean strict = "require".equals(mode);
        boolean mac = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
        if (mac && seatbeltAvailable()) {
            List<String> wrapped = new ArrayList<>();
            wrapped.add(SANDBOX_EXEC);
            wrapped.add("-p");
            wrapped.add(profile(cwd, workspace));
            wrapped.addAll(argv);
            return new Wrapped(List.copyOf(wrapped), "macos-seatbelt", "");
        }
        if (!mac && bwrapAvailable()) {
            List<String> wrapped = bwrapArgv(cwd, workspace, argv);
            if (wrapped != null) {
                return new Wrapped(List.copyOf(wrapped), "linux-bwrap", "");
            }
        }
        if (strict) {
            throw new IllegalStateException("sandbox-mode=require 但未找到可用的系统沙箱"
                    + "（macOS 需 /usr/bin/sandbox-exec，Linux 需可用的 bwrap）");
        }
        return new Wrapped(argv, "host", "未发现可用沙箱，已退回宿主执行");
    }

    private boolean seatbeltAvailable() {
        Boolean cached = seatbeltReady;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (seatbeltReady != null) {
                return seatbeltReady;
            }
            boolean ok = false;
            try {
                if (Files.isExecutable(Path.of(SANDBOX_EXEC))) {
                    ProcessBuilder pb = new ProcessBuilder(SANDBOX_EXEC, "-p", "(version 1)(allow default)", "true");
                    pb.redirectErrorStream(true);
                    pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                    Process p = pb.start();
                    ok = p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0;
                    if (!ok) {
                        p.destroyForcibly();
                    }
                }
            } catch (Exception e) {
                log.debug("sandbox-exec probe failed: {}", e.getMessage());
            }
            seatbeltReady = ok;
            if (ok) {
                log.info("command sandbox backend=macos-seatbelt exec={}", SANDBOX_EXEC);
            } else {
                log.warn("sandbox-exec unavailable; sandbox-mode={}", props.getSandboxMode());
            }
            return ok;
        }
    }

    private boolean bwrapAvailable() {
        Boolean cached = bwrapReady;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (bwrapReady != null) {
                return bwrapReady;
            }
            String found = findOnPath("bwrap");
            boolean ok = false;
            if (found != null) {
                try {
                    ProcessBuilder pb = new ProcessBuilder(found, "--ro-bind", "/", "/", "--", "true");
                    pb.redirectErrorStream(true);
                    pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                    Process p = pb.start();
                    ok = p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0;
                    if (!ok) {
                        p.destroyForcibly();
                    }
                } catch (Exception e) {
                    log.debug("bwrap probe failed: {}", e.getMessage());
                }
            }
            bwrapPath = ok ? found : null;
            bwrapReady = ok;
            if (ok) {
                log.info("command sandbox backend=linux-bwrap exec={}", found);
            }
            return ok;
        }
    }

    private static String findOnPath(String name) {
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) {
            path = "/usr/bin:/bin:/usr/local/bin";
        }
        for (String dir : path.split(File.pathSeparator)) {
            Path p = Path.of(dir, name);
            if (Files.isExecutable(p)) {
                return p.toString();
            }
        }
        return null;
    }

    /** 可写白名单：工作区、cwd、临时目录、常见构建缓存与用户显式追加路径；同时收录真实路径（/tmp→/private/tmp）。 */
    List<String> writablePaths(Path cwd, Path workspace) {
        Set<String> out = new LinkedHashSet<>();
        addPath(out, workspace);
        addPath(out, cwd);
        addPath(out, Path.of("/tmp"));
        addPath(out, Path.of("/private/tmp"));
        addPath(out, Path.of("/var/tmp"));
        addPath(out, Path.of("/private/var/tmp"));
        String tmpdir = System.getenv("TMPDIR");
        if (tmpdir != null && !tmpdir.isBlank()) {
            addPath(out, Path.of(tmpdir));
        }
        String javaTmp = System.getProperty("java.io.tmpdir");
        if (javaTmp != null && !javaTmp.isBlank()) {
            addPath(out, Path.of(javaTmp));
        }
        String home = System.getProperty("user.home", "");
        if (!home.isBlank()) {
            for (String rel : HOME_CACHES) {
                addPath(out, Path.of(home, rel));
            }
        }
        String extra = props.getSandboxExtraWritable();
        if (extra != null && !extra.isBlank()) {
            for (String raw : extra.split("[,\\n]")) {
                String p = raw.trim();
                if (p.isEmpty()) {
                    continue;
                }
                if (p.startsWith("~")) {
                    p = home + p.substring(1);
                }
                addPath(out, Path.of(p));
            }
        }
        return new ArrayList<>(out);
    }

    private static void addPath(Set<String> out, Path p) {
        if (p == null) {
            return;
        }
        Path abs = p.toAbsolutePath().normalize();
        out.add(abs.toString());
        try {
            if (Files.exists(abs)) {
                out.add(abs.toRealPath().toString());
            }
        } catch (Exception ignored) {
            // 路径不存在时只保留规范化形态
        }
    }

    String profile(Path cwd, Path workspace) {
        List<String> paths = writablePaths(cwd, workspace);
        StringBuilder sb = new StringBuilder("(version 1)\n(allow default)\n(deny file-write*)\n(allow file-write*\n");
        for (String p : paths) {
            sb.append("  (subpath \"").append(escape(p)).append("\")\n");
        }
        for (String dev : DEV_LITERALS) {
            sb.append("  (literal \"").append(escape(dev)).append("\")\n");
        }
        sb.append(")\n");
        String home = System.getProperty("user.home", "");
        if (!home.isBlank()) {
            for (String rel : HOME_CACHES) {
                Path cache = Path.of(home, rel).toAbsolutePath().normalize();
                if (!Files.exists(cache)) {
                    sb.append("(allow file-write-create (literal \"")
                            .append(escape(cache.toString())).append("\"))\n");
                }
            }
        }
        if (!props.isSandboxAllowNetwork()) {
            sb.append("(deny network*)\n");
        }
        return sb.toString();
    }

    private List<String> bwrapArgv(Path cwd, Path workspace, List<String> argv) {
        String exe = bwrapPath;
        if (exe == null) {
            return null;
        }
        List<String> out = new ArrayList<>();
        out.add(exe);
        out.add("--ro-bind");
        out.add("/");
        out.add("/");
        for (String p : writablePaths(cwd, workspace)) {
            Path path = Path.of(p);
            if (Files.exists(path)) {
                out.add("--bind");
                out.add(p);
                out.add(p);
            }
        }
        if (!props.isSandboxAllowNetwork()) {
            out.add("--unshare-net");
        }
        out.add("--die-with-parent");
        out.add("--");
        out.addAll(argv);
        return out;
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
