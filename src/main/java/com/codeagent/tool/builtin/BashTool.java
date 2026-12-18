package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Bash 工具：在沙箱或宿主环境执行命令，限时、限输出并受权限链约束。 */
@Component
public class BashTool implements Tool {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(BashTool.class);

    private static final List<String> ENV_WHITELIST = List.of(
            "PATH", "HOME", "LANG", "LC_ALL", "TZ", "JAVA_HOME", "TMPDIR");
    private static final int OUTPUT_CAP = 30_000;

    private final AppProps props;
    private final com.codeagent.sandbox.CommandSandbox sandbox;

    public BashTool(AppProps props) {
        this.props = props;
        this.sandbox = new com.codeagent.sandbox.CommandSandbox(props);
    }

    @Override
    public String name() {
        return "Bash";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "在工作区执行 shell 命令。不保证幂等：重复执行可能产生重复副作用。不支持交互式命令。长任务用 run_in_background。",
                Schemas.props(
                        "command", Schemas.prop("string", "命令原文，会经权限链解析"),
                        "timeout_ms", Schemas.prop("integer", "默认 120000，上限 600000"),
                        "run_in_background", Schemas.prop("boolean", "后台执行，立即返回 task_id"),
                        "cwd", Schemas.prop("string", "相对工作区，默认工作区根")),
                List.of("command"));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public long timeoutMs() {
        return 600_000;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object c = args.get("command");
        if (!(c instanceof String command) || command.isBlank()) {
            return ToolResult.fail("缺少参数 command（string）。");
        }
        if (command.matches("(?s).*\\b(vim|vi|nano|less|more|top|htop|ssh)\\b.*") && !command.contains("-c")) {
            return ToolResult.fail("检测到交互式命令，本工具不支持 tty。请改用非交互参数（如 sed -i、cat、grep）。");
        }
        Path cwd = ctx.resolve(args.get("cwd") instanceof String s && !s.isBlank() ? s : ".");
        if (!Files.isDirectory(cwd)) {
            return ToolResult.fail("cwd 不是目录：" + cwd);
        }
        com.codeagent.sandbox.CommandSandbox.Wrapped wrapped;
        try {
            wrapped = sandbox.wrap(List.of("sh", "-c", command), cwd, ctx.session.workspace);
        } catch (IllegalStateException e) {
            return ToolResult.fail(e.getMessage());
        }
        ProcessBuilder pb = new ProcessBuilder(wrapped.argv());
        pb.directory(cwd.toFile());
        pb.redirectErrorStream(false);
        Map<String, String> env = pb.environment();
        env.keySet().retainAll(ENV_WHITELIST);
        env.put("PATH", System.getenv("PATH") == null ? "/usr/bin:/bin" : System.getenv("PATH"));

        boolean background = ReadFileTool.boolArg(args, "run_in_background", false);
        try {
            if (background) {
                return startBackground(ctx.session, command, pb, wrapped);
            }
            long timeout = Math.min(600_000L, Math.max(1L,
                    ReadFileTool.intArg(args, "timeout_ms", (int) props.getBashTimeoutMs())));
            Process proc = pb.start();
            StringBuilder outBuf = new StringBuilder();
            StringBuilder errBuf = new StringBuilder();
            Thread tOut = drain(proc.getInputStream(), outBuf);
            Thread tErr = drain(proc.getErrorStream(), errBuf);
            boolean finished = proc.waitFor(timeout, TimeUnit.MILLISECONDS);
            tOut.join(500);
            tErr.join(500);
            String out;
            String err;
            synchronized (outBuf) {
                out = outBuf.toString();
            }
            synchronized (errBuf) {
                err = errBuf.toString();
            }
            if (!finished) {
                destroyTree(proc);
                return ToolResult.fail("命令超时（" + timeout + "ms）已终止进程树：" + command
                        + "\n已产生的 stdout：\n" + cap(out) + "\n如需长跑请改 run_in_background=true。");
            }
            int code = proc.exitValue();
            String diag = com.codeagent.build.BuildOutputParser.render(
                    com.codeagent.build.BuildOutputParser.parse(out + "\n" + err));
            String body = "exit_code=" + code + "\n"
                    + (wrapped.sandboxed() ? "sandbox=" + wrapped.backend() + "\n" : "")
                    + (diag.isEmpty() ? "" : diag + "\n")
                    + "--- stdout ---\n" + cap(out) + "\n--- stderr ---\n" + cap(err);
            return code == 0 ? ToolResult.ok(body) : new ToolResult(false, body);
        } catch (Exception e) {
            return ToolResult.fail("执行失败：" + command + "，原因 " + e.getMessage() + "。请确认命令存在且参数正确。");
        }
    }

    private ToolResult startBackground(AgentSession s, String command, ProcessBuilder pb,
                                       com.codeagent.sandbox.CommandSandbox.Wrapped wrapped) throws Exception {
        Path logs = Path.of(props.getHome(), "logs");
        Files.createDirectories(logs);
        String taskId = "task_" + UUID.randomUUID().toString().substring(0, 8);
        Path logPath = logs.resolve(taskId + ".log");
        pb.redirectOutput(logPath.toFile());
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        AgentSession.BackgroundTask t = new AgentSession.BackgroundTask();
        t.taskId = taskId;
        t.command = command;
        t.logFile = logPath;
        t.process = proc;
        s.tasks.put(taskId, t);
        proc.onExit().thenAccept(p -> {
            t.exitCode = p.exitValue();
            t.status = "exited";
            log.info("bash background exit session={} task={} exit_code={} log={}",
                    s.id, taskId, t.exitCode, logPath);
        });
        log.info("bash background start session={} task={} cwd={} log={}",
                s.id, taskId, pb.directory(), logPath);
        return ToolResult.ok("已后台启动 " + taskId + "，输出落 " + logPath + "。用 TaskOutput 取结果、TaskStop 终止。"
                + (wrapped.sandboxed() ? "（sandbox=" + wrapped.backend() + "）" : ""));
    }

    static void destroyTree(Process proc) {
        proc.descendants().forEach(ProcessHandle::destroyForcibly);
        proc.destroyForcibly();
    }

    private Thread drain(InputStream in, StringBuilder sink) {
        Thread t = Thread.ofPlatform().daemon().name("bash-drain").unstarted(() -> {
            try (InputStream s = in) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = s.read(buf)) > 0) {
                    synchronized (sink) {
                        sink.append(new String(buf, 0, n));
                    }
                }
            } catch (Exception ignored) {
                // 进程被销毁时流会关闭，已读部分仍作为排障证据返回
            }
        });
        t.start();
        return t;
    }

    static String cap(String s) {
        if (s == null) {
            return "";
        }
        if (s.length() <= OUTPUT_CAP) {
            return s;
        }
        int half = OUTPUT_CAP / 2;
        return s.substring(0, half) + "\n[已省略 " + (s.length() - OUTPUT_CAP) + " 字符]\n"
                + s.substring(s.length() - half);
    }
}
