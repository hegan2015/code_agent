package com.codeagent.tool.builtin;

import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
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
                "正则搜索文件内容。content 模式必带 file:line。使用 Java 正则引擎，与 ripgrep 语法不完全等价（如 lookbehind 支持差异）。",
                Schemas.props(
                        "pattern", Schemas.prop("string", "正则"),
                        "path", Schemas.prop("string", "搜索根，默认工作区"),
                        "glob", Schemas.prop("string", "文件过滤，如 *.java"),
                        "output_mode", Schemas.prop("string", "content / files_with_matches / count，默认 files_with_matches"),
                        "-i", Schemas.prop("boolean", "忽略大小写"),
                        "-n", Schemas.prop("boolean", "显示行号"),
                        "-C", Schemas.prop("integer", "上下文行数"),
                        "multiline", Schemas.prop("boolean", "跨行匹配，按整文件读入，限 2MB"),
                        "head_limit", Schemas.prop("integer", "默认 250")),
                List.of("pattern"));
    }

    @Override
    public boolean readOnly() {
        return true;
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
        java.nio.file.PathMatcher glob = null;
        if (args.get("glob") instanceof String g && !g.isBlank()) {
            try {
                glob = java.nio.file.FileSystems.getDefault().getPathMatcher("glob:" + g);
            } catch (RuntimeException e) {
                return ToolResult.fail("glob 语法非法：" + g + "，原因 " + e.getMessage());
            }
        }
        int headLimit = ReadFileTool.intArg(args, "head_limit", 250);
        int context = ReadFileTool.intArg(args, "-C", 0);
        boolean lineNo = ReadFileTool.boolArg(args, "-n", true);
        List<String> out = new ArrayList<>();
        int[] total = {0};
        final java.nio.file.PathMatcher gm = glob;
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
                    public FileVisitResult visitFileFailed(Path file, java.io.IOException e) {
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
                    java.util.regex.Matcher m = re.matcher(text);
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

    private boolean isBinary(Path f) {
        try (java.io.InputStream in = Files.newInputStream(f)) {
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