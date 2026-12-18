package com.codeagent.tool.builtin;

import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.PathMatcher;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import org.springframework.stereotype.Component;

import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** Grep 工具：在文件或目录中按正则检索内容并输出匹配结果。 */
@Component
public class GrepTool implements Tool {

    private static final long MULTILINE_MAX_BYTES = 2_000_000L;

    @Override
    public String name() {
        return "Grep";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "正则搜索文件内容。content 模式必带 file:line。优先用系统 ripgrep（快一个量级），"
                        + "不可用或 pattern 含 Java 专属语法（lookaround/占有量词）时回退 Java 正则引擎。",
                Schemas.props(
                        "pattern", Schemas.prop("string", "正则"),
                        "path", Schemas.prop("string", "搜索根，默认工作区"),
                        "glob", Schemas.prop("string", "文件过滤，如 *.java"),
                        "output_mode", Schemas.prop("string",
                                "content / files_with_matches / count，默认 files_with_matches"),
                        "-i", Schemas.prop("boolean", "忽略大小写"),
                        "-n", Schemas.prop("boolean", "显示行号"),
                        "-C", Schemas.prop("integer", "上下文行数"),
                        "multiline", Schemas.prop("boolean", "跨行匹配，按整文件读入，限 2MB"),
                        "head_limit", Schemas.prop("integer", "默认 100")),
                List.of("pattern"));
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    /** 检索结果上限：命中行原文进历史后每轮重发，12k 字符足够定位，余量靠收窄 pattern。 */
    @Override
    public int resultLimit() {
        return 12_000;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object p = args.get("pattern");
        if (!(p instanceof String pattern) || pattern.isEmpty()) {
            return ToolResult.fail("缺少参数 pattern（正则字符串）。");
        }
        String mode = args.get("output_mode") instanceof String s ? s : "files_with_matches";
        if (!List.of("content", "files_with_matches", "count").contains(mode)) {
            return ToolResult.fail("output_mode 取值非法：" + mode + "。只能是 content / files_with_matches / count。");
        }
        int flags = ReadFileTool.boolArg(args, "-i", false) ? Pattern.CASE_INSENSITIVE : 0;
        boolean multiline = ReadFileTool.boolArg(args, "multiline", false);
        if (multiline) {
            flags |= Pattern.DOTALL;
        }
        Pattern re;
        try {
            re = Pattern.compile(pattern, flags);
        } catch (PatternSyntaxException e) {
            return ToolResult.fail("正则非法：" + e.getMessage());
        }
        Path base = ctx.resolve(args.get("path") instanceof String s && !s.isBlank() ? s : ".");
        if (!Files.exists(base)) {
            return ToolResult.fail("搜索根不存在：" + base);
        }
        String globPattern = args.get("glob") instanceof String g && !g.isBlank() ? g : null;
        PathMatcher glob = null;
        if (globPattern != null) {
            try {
                glob = FileSystems.getDefault().getPathMatcher("glob:" + globPattern);
            } catch (RuntimeException e) {
                return ToolResult.fail("glob 语法非法：" + globPattern + "，原因 " + e.getMessage());
            }
        }
        int headLimit = ReadFileTool.intArg(args, "head_limit", 100);
        int context = ReadFileTool.intArg(args, "-C", 0);
        boolean lineNo = ReadFileTool.boolArg(args, "-n", true);
        if (!multiline) {
            ToolResult fast = tryRipgrep(ctx, base, pattern, globPattern, mode,
                    ReadFileTool.boolArg(args, "-i", false), lineNo, context, headLimit);
            if (fast != null) {
                return fast;
            }
        }
        List<String> out = new ArrayList<>();
        int[] total = {0};
        final PathMatcher gm = glob;
        try {
            List<Path> files = new ArrayList<>();
            if (Files.isRegularFile(base)) {
                files.add(base);
            } else {
                Files.walkFileTree(base, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                        return GlobTool.IGNORED.contains(dir.getFileName().toString())
                                ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes a) {
                        if (gm == null || gm.matches(file.getFileName()) || gm.matches(base.relativize(file))) {
                            files.add(file);
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException e) {
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
            for (Path f : files) {
                if (out.size() >= headLimit) {
                    break;
                }
                if (isBinary(f)) {
                    continue;
                }
                String text;
                try {
                    if (multiline && Files.size(f) > MULTILINE_MAX_BYTES) {
                        continue;
                    }
                    text = Files.readString(f);
                } catch (Exception e) {
                    continue;
                }
                String rel = ctx.workspaceRoot.relativize(f).toString();
                if (multiline) {
                    Matcher m = re.matcher(text);
                    int n = 0;
                    while (m.find()) {
                        n++;
                        total[0]++;
                        if ("content".equals(mode) && out.size() < headLimit) {
                            int line = text.substring(0, m.start()).split("\n", -1).length;
                            out.add(rel + ":" + line + ":" + m.group().replace("\n", "\\n"));
                        }
                    }
                    if (n > 0) {
                        if ("files_with_matches".equals(mode)) {
                            out.add(rel);
                        } else if ("count".equals(mode)) {
                            out.add(rel + ":" + n);
                        }
                    }
                    continue;
                }
                String[] lines = text.split("\n", -1);
                int fileHits = 0;
                for (int i = 0; i < lines.length; i++) {
                    if (!re.matcher(lines[i]).find()) {
                        continue;
                    }
                    fileHits++;
                    total[0]++;
                    if ("content".equals(mode)) {
                        int from = Math.max(0, i - context);
                        int to = Math.min(lines.length - 1, i + context);
                        for (int j = from; j <= to && out.size() < headLimit; j++) {
                            out.add(rel + (lineNo ? ":" + (j + 1) : "") + ":" + lines[j]);
                        }
                    }
                }
                if (fileHits > 0) {
                    if ("files_with_matches".equals(mode) && out.size() < headLimit) {
                        out.add(rel);
                    } else if ("count".equals(mode) && out.size() < headLimit) {
                        out.add(rel + ":" + fileHits);
                    }
                }
            }
        } catch (Exception e) {
            return ToolResult.fail("搜索失败：" + e.getMessage() + "。请收窄 path 或 glob 后重试。");
        }
        if (out.isEmpty()) {
            return ToolResult.ok("[无匹配] pattern=" + pattern);
        }
        String body = String.join("\n", out);
        if (total[0] > out.size() || out.size() >= headLimit) {
            return new ToolResult(true, body + "\n[命中 " + total[0] + " 处，已显示 " + out.size()
                    + " 条（head_limit=" + headLimit + "），请收窄 pattern/glob 或调高 head_limit]").truncated();
        }
        return ToolResult.ok(body);
    }

    /** ripgrep 可执行路径缓存："" 表示探测过但不存在。CODEAGENT_RG 可显式指定。 */
    private static volatile String rgCached;

    /** 测试用：清探测缓存，让 codeagent.rg 属性重新生效。 */
    static void resetRgCache() {
        rgCached = null;
    }

    private static String rgPath() {
        String c = rgCached;
        if (c != null) {
            return c.isEmpty() ? null : c;
        }
        synchronized (GrepTool.class) {
            if (rgCached != null) {
                return rgCached.isEmpty() ? null : rgCached;
            }
            String found = probeRg();
            rgCached = found == null ? "" : found;
            return found;
        }
    }

    private static String probeRg() {
        String prop = System.getProperty("codeagent.rg");
        if (prop != null && !prop.isBlank() && Files.isExecutable(Path.of(prop))) {
            return prop;
        }
        String env = System.getenv("CODEAGENT_RG");
        if (env != null && !env.isBlank() && Files.isExecutable(Path.of(env))) {
            return env;
        }
        for (String p : new String[]{"/opt/homebrew/bin/rg", "/usr/local/bin/rg", "/usr/bin/rg"}) {
            if (Files.isExecutable(Path.of(p))) {
                return p;
            }
        }
        try {
            Process pr = new ProcessBuilder("which", "rg").redirectErrorStream(true).start();
            String out = new String(pr.getInputStream().readAllBytes()).strip();
            if (pr.waitFor(5, TimeUnit.SECONDS) && pr.exitValue() == 0
                    && !out.isEmpty() && Files.isExecutable(Path.of(out.lines().findFirst().orElse(""))) ) {
                return out.lines().findFirst().orElseThrow();
            }
        } catch (Exception ignored) {
            // PATH 探测失败按无 rg 处理
        }
        return null;
    }

    /** Java 专属语法 rg（Rust regex）不支持：含这些构造时直接走 Java 引擎。 */
    private static boolean javaOnlySyntax(String pattern) {
        for (String s : new String[]{"(?=", "(?!", "(?<=", "(?<!", "*+", "++", "?+", "}+",
                "\\p{java", "\\Z", "\\G", "\\h", "\\v", "\\R"}) {
            if (pattern.contains(s)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 系统 ripgrep 快路径：不可用/语法不兼容/执行出错一律返回 null 回退 Java 引擎。
     * --hidden --no-ignore 对齐 Java 遍历语义（含隐藏与 gitignore 文件），IGNORED 目录用负向 glob 排除。
     */
    private ToolResult tryRipgrep(ToolContext ctx, Path base, String pattern, String glob, String mode,
                                  boolean ignoreCase, boolean lineNo, int context, int headLimit) {
        String rg = rgPath();
        if (rg == null || javaOnlySyntax(pattern)) {
            return null;
        }
        List<String> cmd = new ArrayList<>(List.of(rg, "--color", "never", "--no-heading",
                "--hidden", "--no-ignore", "--no-messages"));
        for (String dir : GlobTool.IGNORED) {
            cmd.add("--glob");
            cmd.add("!" + dir + "/");
        }
        if (ignoreCase) {
            cmd.add("-i");
        }
        if (glob != null && !glob.isBlank()) {
            cmd.add("--glob");
            cmd.add(glob);
        }
        switch (mode) {
            case "files_with_matches" -> cmd.add("-l");
            case "count" -> cmd.add("-c");
            default -> {
                cmd.add(lineNo ? "-n" : "--no-line-number");
                if (context > 0) {
                    cmd.add("-C");
                    cmd.add(String.valueOf(context));
                }
            }
        }
        cmd.add("-e");
        cmd.add(pattern);
        cmd.add(base.toAbsolutePath().toString());
        Process pr = null;
        try {
            pr = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            List<String> out = new ArrayList<>();
            boolean truncated = false;
            try (BufferedReader rd = new BufferedReader(
                    new InputStreamReader(pr.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = rd.readLine()) != null) {
                    if ("--".equals(line)) {
                        continue;
                    }
                    if (out.size() >= headLimit) {
                        truncated = true;
                        break;
                    }
                    out.add(relativize(ctx, line, mode));
                }
            }
            if (!pr.waitFor(60, TimeUnit.SECONDS)) {
                pr.destroyForcibly();
                return null;
            }
            int code = pr.exitValue();
            if (code == 2) {
                return null;
            }
            if (out.isEmpty()) {
                return ToolResult.ok("[无匹配] pattern=" + pattern);
            }
            String body = String.join("\n", out);
            if (truncated) {
                return new ToolResult(true, body + "\n[已显示 " + out.size() + " 条（head_limit=" + headLimit
                        + "），请收窄 pattern/glob 或调高 head_limit]").truncated();
            }
            return ToolResult.ok(body);
        } catch (Exception e) {
            return null;
        } finally {
            if (pr != null && pr.isAlive()) {
                pr.destroyForcibly();
            }
        }
    }

    /** rg 输出的是绝对路径；content/count 模式带 :line(:text) 后缀，只相对化路径段。 */
    private static String relativize(ToolContext ctx, String line, String mode) {
        Path root = ctx.workspaceRoot.toAbsolutePath();
        if ("files_with_matches".equals(mode)) {
            Path p = Path.of(line);
            return p.startsWith(root) ? root.relativize(p).toString() : line;
        }
        int colon = line.indexOf(':');
        if (colon <= 0) {
            return line;
        }
        String pathPart = line.substring(0, colon);
        Path p = Path.of(pathPart);
        return p.startsWith(root) ? root.relativize(p) + line.substring(colon) : line;
    }

    private boolean isBinary(Path f) {
        try (InputStream in = Files.newInputStream(f)) {
            byte[] buf = in.readNBytes(4000);
            for (byte b : buf) {
                if (b == 0) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return true;
        }
    }
}
