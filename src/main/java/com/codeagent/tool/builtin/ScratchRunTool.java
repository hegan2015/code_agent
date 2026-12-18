package com.codeagent.tool.builtin;

import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import java.io.File;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 一次性探针运行器：把模型给的源码写进工作区 .tmp/scratch/，用项目已有产物做 classpath
 * 编译并运行 main。用于回答「这个行为在运行时是否发生」——探针与被测类同包即可访问
 * package-private，静态阅读替代不了这类验证。
 *
 * <p>不经过 shell：ProcessBuilder 列表参数，源码路径必须落在 scratch 目录内，
 * classpath 项必须落在工作区内；编译/运行各自超时并终止进程树。
 */
@Component
public class ScratchRunTool implements Tool {

    private static final List<String> ENV_WHITELIST =
            List.of("PATH", "HOME", "LANG", "LC_ALL", "TZ", "JAVA_HOME", "TMPDIR");
    /** 常见构建产物目录：探针直接引用项目已编译类，避免重复编译整仓。 */
    private static final List<String> DEFAULT_CLASSPATH =
            List.of("out", "target/classes", "build/classes/java/main", "build/classes", ".build/classes");
    private static final int MAX_FILES = 20;
    private static final int MAX_FILE_CHARS = 200_000;
    private static final int COMPILE_TIMEOUT_MS = 180_000;

    @Override
    public String name() {
        return "ScratchRun";
    }

    @Override
    public Map<String, Object> spec() {
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("type", "object");
        file.put("properties", Schemas.props(
                "path", Schemas.prop("string", "相对 scratch 目录的文件路径，如 probe/model/LiftProbe.java"),
                "content", Schemas.prop("string", "文件全文")));
        Map<String, Object> files = new LinkedHashMap<>();
        files.put("type", "array");
        files.put("description", "要写入并编译的源码文件；探针与被测类同包即可访问 package-private");
        files.put("items", file);
        Map<String, Object> extraCp = new LinkedHashMap<>();
        extraCp.put("type", "array");
        extraCp.put("description", "额外 classpath（工作区内目录），可选；默认自动探测 out/target/classes 等");
        extraCp.put("items", Map.of("type", "string"));
        Map<String, Object> programArgs = new LinkedHashMap<>();
        programArgs.put("type", "array");
        programArgs.put("description", "传给 main 的参数");
        programArgs.put("items", Map.of("type", "string"));
        return Schemas.spec(name(),
                "在工作区 .tmp/scratch 下编译并运行一次性 Java 探针，用于运行时行为验证。"
                        + "默认 classpath 自动包含项目构建产物（out、target/classes 等），"
                        + "并自动把 src 作为 sourcepath（未构建时会从源码编译依赖）。"
                        + "探针文件声明与被测类相同的 package 即可访问 package-private 成员。"
                        + "返回编译/运行输出与 scratch 目录；退出码非 0 视为失败并保留源码。",
                Schemas.props(
                        "files", files,
                        "main_class", Schemas.prop("string", "入口类全名，如 model.LiftProbe"),
                        "args", programArgs,
                        "classpath", extraCp,
                        "timeout_ms", Schemas.prop("integer", "运行超时，默认 120000，上限 600000")),
                List.of("files", "main_class"));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public long timeoutMs() {
        return 300_000;
    }

    @Override
    @SuppressWarnings("unchecked")
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object rawFiles = args.get("files");
        if (!(rawFiles instanceof List<?> list) || list.isEmpty()) {
            return ToolResult.fail("缺少参数 files（array），每项需 path 与 content。");
        }
        if (list.size() > MAX_FILES) {
            return ToolResult.fail("files 最多 " + MAX_FILES + " 个。");
        }
        String mainClass = args.get("main_class") instanceof String s ? s.strip() : "";
        if (!mainClass.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")) {
            return ToolResult.fail("main_class 必须是合法类全名，如 model.LiftProbe。");
        }

        String runId = "run_" + UUID.randomUUID().toString().substring(0, 8);
        Path wsAbs = ctx.workspaceRoot.toAbsolutePath().normalize();
        Path base = ctx.resolve(".tmp/scratch/" + runId).toAbsolutePath().normalize();
        if (!base.startsWith(wsAbs)) {
            return ToolResult.fail("scratch 目录越出工作区：" + base);
        }
        Path classesDir = base.resolve("classes");
        List<Path> sources = new ArrayList<>();
        try {
            Files.createDirectories(classesDir);
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) {
                    return ToolResult.fail("files 每项必须是 {path, content} 对象。");
                }
                String rel = m.get("path") instanceof String p ? p.strip() : "";
                String content = m.get("content") instanceof String c ? c : null;
                if (rel.isEmpty() || content == null) {
                    return ToolResult.fail("files 每项需 path 与 content。");
                }
                if (content.length() > MAX_FILE_CHARS) {
                    return ToolResult.fail("文件过大（> " + MAX_FILE_CHARS + " 字符）：" + rel);
                }
                Path target = base.resolve(rel).normalize();
                if (!target.startsWith(base) || target.equals(base)) {
                    return ToolResult.fail("文件路径越出 scratch 目录：" + rel);
                }
                Files.createDirectories(target.getParent());
                Files.writeString(target, content, StandardCharsets.UTF_8);
                if (rel.endsWith(".java")) {
                    sources.add(target);
                }
            }
        } catch (Exception e) {
            return ToolResult.fail("写入探针失败：" + e.getMessage());
        }
        if (sources.isEmpty()) {
            return ToolResult.fail("files 里没有 .java 源码。");
        }

        Set<Path> classpath = new LinkedHashSet<>();
        if (args.get("classpath") instanceof List<?> cps) {
            for (Object cpRaw : cps) {
                if (cpRaw == null || String.valueOf(cpRaw).isBlank()) {
                    continue;
                }
                Path p = ctx.resolve(String.valueOf(cpRaw)).normalize();
                if (!ctx.insideWorkspace(p)) {
                    return ToolResult.fail("classpath 越出工作区：" + cpRaw);
                }
                classpath.add(p);
            }
        }
        for (String d : DEFAULT_CLASSPATH) {
            Path p = ctx.workspaceRoot.resolve(d);
            if (Files.isDirectory(p)) {
                classpath.add(p);
            }
        }
        String cp = join(classpath);
        Path sourcePath = ctx.workspaceRoot.resolve("src");
        boolean hasSourcePath = Files.isDirectory(sourcePath);

        List<String> javac = new ArrayList<>(List.of("javac", "-encoding", "UTF-8",
                "-d", classesDir.toString()));
        if (!cp.isEmpty()) {
            javac.add("-cp");
            javac.add(cp);
        }
        if (hasSourcePath) {
            javac.add("-sourcepath");
            javac.add(sourcePath.toString());
        }
        for (Path src : sources) {
            javac.add(src.toString());
        }

        ProcResult compile;
        try {
            compile = run(javac, ctx.workspaceRoot, COMPILE_TIMEOUT_MS);
        } catch (Exception e) {
            return ToolResult.fail("无法启动 javac（确认 JDK 在 PATH）：" + e.getMessage());
        }
        if (compile.timedOut) {
            return ToolResult.fail("探针编译超时（" + COMPILE_TIMEOUT_MS + "ms），源码保留在 " + base
                    + "\n" + body(compile, true));
        }
        if (compile.code != 0) {
            return ToolResult.fail("探针编译失败（exit " + compile.code + "），源码保留在 " + base
                    + "\n" + body(compile, true));
        }

        List<String> runCmd = new ArrayList<>(List.of("java", "-cp",
                cp.isEmpty() ? classesDir.toString() : classesDir + File.pathSeparator + cp,
                mainClass));
        if (args.get("args") instanceof List<?> pas) {
            for (Object a : pas) {
                if (a != null) {
                    runCmd.add(String.valueOf(a));
                }
            }
        }
        int timeout = Math.min(600_000, Math.max(1_000,
                ReadFileTool.intArg(args, "timeout_ms", 120_000)));
        ProcResult run;
        try {
            run = run(runCmd, ctx.workspaceRoot, timeout);
        } catch (Exception e) {
            return ToolResult.fail("无法启动 java：" + e.getMessage());
        }
        String text = "scratch=" + base + "\n" + body(run, false);
        if (run.timedOut) {
            return ToolResult.fail("探针运行超时（" + timeout + "ms）已终止进程树；源码与 classes 保留在 "
                    + base + "\n" + body(run, false));
        }
        return run.code == 0 ? ToolResult.ok(text) : new ToolResult(false, text);
    }

    private static String join(Set<Path> paths) {
        StringBuilder sb = new StringBuilder();
        for (Path p : paths) {
            if (sb.length() > 0) {
                sb.append(File.pathSeparator);
            }
            sb.append(p);
        }
        return sb.toString();
    }

    private static String body(ProcResult r, boolean compileOnly) {
        StringBuilder sb = new StringBuilder();
        sb.append(compileOnly ? "--- javac ---\n" : "--- java exit_code=" + r.code + " ---\n");
        sb.append(BashTool.cap(r.out));
        if (!r.err.isBlank()) {
            sb.append("\n--- stderr ---\n").append(BashTool.cap(r.err));
        }
        return sb.toString();
    }

    private record ProcResult(int code, String out, String err, boolean timedOut) {
    }

    private static ProcResult run(List<String> command, Path cwd, long timeoutMs) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(cwd.toFile());
        Map<String, String> env = pb.environment();
        env.keySet().retainAll(ENV_WHITELIST);
        env.put("PATH", System.getenv("PATH") == null ? "/usr/bin:/bin" : System.getenv("PATH"));
        Process proc = pb.start();
        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();
        Thread tOut = drain(proc.getInputStream(), out);
        Thread tErr = drain(proc.getErrorStream(), err);
        boolean finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        tOut.join(500);
        tErr.join(500);
        String o;
        String e;
        synchronized (out) {
            o = out.toString();
        }
        synchronized (err) {
            e = err.toString();
        }
        if (!finished) {
            BashTool.destroyTree(proc);
            return new ProcResult(-1, o, e, true);
        }
        return new ProcResult(proc.exitValue(), o, e, false);
    }

    private static Thread drain(InputStream in, StringBuilder sink) {
        Thread t = Thread.ofPlatform().daemon().name("scratch-drain").unstarted(() -> {
            try (InputStream s = in) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = s.read(buf)) > 0) {
                    synchronized (sink) {
                        sink.append(new String(buf, 0, n));
                    }
                }
            } catch (Exception ignored) {
                // 进程被终止时流会关闭，已读部分仍作为排障证据
            }
        });
        t.start();
        return t;
    }
}
