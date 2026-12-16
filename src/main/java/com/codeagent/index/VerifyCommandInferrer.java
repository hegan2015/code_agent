package com.codeagent.index;

import com.codeagent.util.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 验证命令推断增强：在 TestMap 按改动文件找测试的基础上，补全多生态的默认可复现命令。
 * 只做推荐，不执行；证据不足或只改文档时返回 null。
 */
public final class VerifyCommandInferrer {

    private static final int MAKEFILE_SCAN_LINES = 400;

    private VerifyCommandInferrer() {
    }

    public static String infer(Path workspace, Collection<String> changedFiles) {
        if (workspace == null || changedFiles == null || changedFiles.isEmpty()) {
            return null;
        }
        Set<String> exts = new LinkedHashSet<>();
        boolean mentionsTestConfig = false;
        for (String f : changedFiles) {
            if (f == null || f.isBlank()) {
                continue;
            }
            String lower = f.toLowerCase(Locale.ROOT).replace('\\', '/');
            int slash = lower.lastIndexOf('/');
            String name = slash < 0 ? lower : lower.substring(slash + 1);
            int dot = name.lastIndexOf('.');
            if (dot >= 0) {
                exts.add(name.substring(dot));
            }
            if (name.equals("pom.xml") || name.equals("build.gradle") || name.equals("build.gradle.kts")
                    || name.equals("package.json") || name.equals("cargo.toml") || name.equals("go.mod")
                    || name.equals("pyproject.toml") || name.equals("pytest.ini") || name.equals("gemfile")
                    || name.equals("composer.json") || name.endsWith(".csproj") || name.endsWith(".sln")) {
                mentionsTestConfig = true;
            }
        }
        if (exts.contains(".rs") && Files.exists(workspace.resolve("Cargo.toml"))) {
            return "cargo test";
        }
        if (exts.contains(".cs") && (hasAny(workspace, ".sln") || hasExt(workspace, ".csproj"))) {
            return "dotnet test";
        }
        if (exts.contains(".rb") || mentionsTestConfig) {
            String ruby = rubyCommand(workspace, exts, mentionsTestConfig);
            if (ruby != null) {
                return ruby;
            }
        }
        if (exts.contains(".php") || mentionsTestConfig) {
            String php = phpCommand(workspace, exts, mentionsTestConfig);
            if (php != null) {
                return php;
            }
        }
        if ((exts.contains(".rs") || exts.contains(".cs") || exts.contains(".rb") || exts.contains(".php"))
                && mentionsTestConfig && Files.exists(workspace.resolve("Cargo.toml"))) {
            return "cargo test";
        }
        boolean sourceChanged = exts.stream().anyMatch(e -> !NON_SOURCE_EXTS.contains(e));
        if (sourceChanged) {
            String make = makeTestCommand(workspace);
            if (make != null) {
                return make;
            }
        }
        return null;
    }

    /** Node 项目：按锁文件选包管理器；package.json 无法解析时仍给出 npm test（与旧行为兼容）。 */
    public static String nodeTestCommand(Path workspace) {
        if (workspace == null || !Files.exists(workspace.resolve("package.json"))) {
            return null;
        }
        String mgr = packageManager(workspace);
        String cmd = mgr + " test";
        try {
            Object parsed = Json.read(Files.readString(workspace.resolve("package.json")));
            if (parsed instanceof Map<?, ?> pkg) {
                Object scripts = pkg.get("scripts");
                if (scripts instanceof Map<?, ?> sc) {
                    Object test = sc.get("test");
                    if (test instanceof String t && !t.isBlank()) {
                        String s = t.toLowerCase(Locale.ROOT);
                        if (s.contains("no test specified")) {
                            return null;
                        }
                        if (s.contains("vitest")) {
                            return mgr.equals("npm") ? "npx vitest run" : mgr + " exec vitest run";
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // 非标准 JSON 或读取失败：退回包管理器默认 test 命令
        }
        if ("yarn".equals(mgr)) {
            return "yarn test";
        }
        return cmd;
    }

    private static String packageManager(Path workspace) {
        if (Files.exists(workspace.resolve("pnpm-lock.yaml"))) {
            return "pnpm";
        }
        if (Files.exists(workspace.resolve("yarn.lock"))) {
            return "yarn";
        }
        if (Files.exists(workspace.resolve("bun.lockb")) || Files.exists(workspace.resolve("bun.lock"))) {
            return "bun";
        }
        return "npm";
    }

    private static String rubyCommand(Path workspace, Set<String> exts, boolean mentionsTestConfig) {
        boolean rubyProject = Files.exists(workspace.resolve("Gemfile")) || Files.exists(workspace.resolve("Rakefile"))
                || exts.contains(".rb") || exts.contains(".erb");
        if (!rubyProject) {
            return null;
        }
        if (!mentionsTestConfig && !exts.contains(".rb") && !exts.contains(".erb")) {
            return null;
        }
        if (Files.isDirectory(workspace.resolve("spec"))) {
            return "bundle exec rspec";
        }
        if (Files.isDirectory(workspace.resolve("test"))) {
            return "bundle exec rake test";
        }
        return "bundle exec rake test";
    }

    private static String phpCommand(Path workspace, Set<String> exts, boolean mentionsTestConfig) {
        if (Files.exists(workspace.resolve("artisan"))) {
            return "php artisan test";
        }
        boolean phpProject = Files.exists(workspace.resolve("composer.json")) || exts.contains(".php");
        if (!phpProject || (!exts.contains(".php") && !mentionsTestConfig)) {
            return null;
        }
        if (Files.isRegularFile(workspace.resolve("vendor/bin/phpunit"))) {
            return "vendor/bin/phpunit";
        }
        return null;
    }

    private static String makeTestCommand(Path workspace) {
        Path makefile = workspace.resolve("Makefile");
        if (!Files.isRegularFile(makefile)) {
            return null;
        }
        try {
            List<String> lines = Files.readAllLines(makefile);
            int n = 0;
            for (String line : lines) {
                if (++n > MAKEFILE_SCAN_LINES) {
                    break;
                }
                if (line.matches("^test\\s*:.*")) {
                    return "make test";
                }
            }
        } catch (Exception ignored) {
            // Makefile 不可读时放弃推断
        }
        return null;
    }

    private static boolean hasAny(Path workspace, String suffix) {
        try (var st = Files.list(workspace)) {
            return st.anyMatch(p -> Files.isRegularFile(p)
                    && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(suffix));
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean hasExt(Path workspace, String ext) {
        try (var st = Files.walk(workspace, 3)) {
            List<Path> hits = new ArrayList<>();
            st.filter(Files::isRegularFile).limit(2000).forEach(p -> {
                if (p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(ext)) {
                    hits.add(p);
                }
            });
            return !hits.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private static final Set<String> NON_SOURCE_EXTS = Set.of(
            ".md", ".txt", ".rst", ".adoc", ".json", ".yaml", ".yml", ".toml", ".xml",
            ".lock", ".png", ".jpg", ".jpeg", ".gif", ".svg", ".pdf", ".csv");
}
