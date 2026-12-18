package com.codeagent.tool.builtin;

import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.PathMatcher;
import org.springframework.stereotype.Component;

import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Glob 工具：按文件模式在工作区内查找匹配文件。 */
@Component
public class GlobTool implements Tool {

    static final Set<String> IGNORED = Set.of(".git", "node_modules", "target", "build", "dist");

    @Override
    public String name() {
        return "Glob";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(), "按 glob 模式列举文件，按修改时间倒序。默认跳过 .git/ node_modules/ target/ build/ dist/。",
                Schemas.props(
                        "pattern", Schemas.prop("string", "如 src/**/*.java"),
                        "path", Schemas.prop("string", "搜索根，默认工作区")),
                List.of("pattern"));
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object p = args.get("pattern");
        if (!(p instanceof String pattern) || pattern.isBlank()) {
            return ToolResult.fail("缺少参数 pattern（string）。示例：{\"pattern\":\"src/**/*.java\"}");
        }
        String root = args.get("path") instanceof String s && !s.isBlank() ? s : ".";
        Path base = ctx.resolve(root);
        if (!Files.isDirectory(base)) {
            return ToolResult.fail("搜索根不是目录：" + root + "。请用相对工作区的目录路径。");
        }
        PathMatcher matcher;
        try {
            matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
        } catch (RuntimeException e) {
            return ToolResult.fail("glob 语法非法：" + pattern + "，原因 " + e.getMessage());
        }
        List<Path> hits = new ArrayList<>();
        int[] total = {0};
        try {
            Files.walkFileTree(base, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return IGNORED.contains(dir.getFileName().toString())
                            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    Path rel = base.relativize(file);
                    if (matcher.matches(rel) || matcher.matches(file)) {
                        total[0]++;
                        hits.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception e) {
            return ToolResult.fail("遍历失败：" + root + "，原因 " + e.getMessage());
        }
        if (hits.isEmpty()) {
            return ToolResult.ok("[无匹配] pattern=" + pattern + " root=" + root);
        }
        hits.sort(Comparator.comparingLong((Path x) -> x.toFile().lastModified()).reversed());
        StringBuilder sb = new StringBuilder();
        for (Path f : hits.subList(0, Math.min(500, hits.size()))) {
            sb.append(ctx.workspaceRoot.relativize(f)).append('\n');
        }
        if (hits.size() > 500) {
            sb.append("[共 ").append(hits.size()).append(" 条，已列前 500 条，请收窄 pattern]");
            return new ToolResult(true, sb.toString()).truncated();
        }
        return ToolResult.ok(sb.toString());
    }
}
