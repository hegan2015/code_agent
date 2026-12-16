package com.codeagent.index;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 文件→测试映射：按命名/目录约定找候选测试，再给出可复现的验证命令。
 * 只做推荐，不替模型决定；映射不到时返回空，不猜。
 */
public final class TestMap {

    public static final int MAX_TESTS = 20;
    private static final int MAX_SCAN = 4000;

    private TestMap() {
    }

    public static List<String> testsFor(Path workspace, String relPath) {
        if (workspace == null || relPath == null || relPath.isBlank()) {
            return List.of();
        }
        String rel = relPath.replace('\\', '/');
        while (rel.startsWith("./")) {
            rel = rel.substring(2);
        }
        int slash = rel.lastIndexOf('/');
        String dir = slash < 0 ? "" : rel.substring(0, slash);
        String file = slash < 0 ? rel : rel.substring(slash + 1);
        String lower = file.toLowerCase(Locale.ROOT);
        Set<String> out = new LinkedHashSet<>();
        if (lower.endsWith(".java")) {
            String base = file.substring(0, file.length() - 5);
            String mirroredDir = dir.replaceFirst("(^|/)main(/|$)", "$1test$2");
            if (!mirroredDir.equals(dir)) {
                for (String candidate : List.of(base + "Test.java", "Test" + base + ".java",
                        base + "Tests.java", base + "IT.java")) {
                    addIfExists(workspace, out, join(mirroredDir, candidate));
                }
            }
            scanTestRoot(workspace, out, "src/test/java", base, ".java");
        } else if (lower.endsWith(".ts") || lower.endsWith(".tsx")
                || lower.endsWith(".js") || lower.endsWith(".jsx") || lower.endsWith(".mjs")) {
            String base = file.substring(0, file.lastIndexOf('.'));
            String ext = file.substring(file.lastIndexOf('.'));
            for (String e : List.of(ext, ".ts", ".tsx", ".js")) {
                addIfExists(workspace, out, join(dir, base + ".test" + e));
                addIfExists(workspace, out, join(dir, base + ".spec" + e));
                addIfExists(workspace, out, join(join(dir, "__tests__"), base + ".test" + e));
                addIfExists(workspace, out, join(join(dir, "__tests__"), base + ".spec" + e));
                addIfExists(workspace, out, join("src/__tests__", base + ".test" + e));
                addIfExists(workspace, out, join("__tests__", base + ".test" + e));
                addIfExists(workspace, out, join("test", base + ".test" + e));
                addIfExists(workspace, out, join("tests", base + ".test" + e));
            }
        } else if (lower.endsWith(".py")) {
            String base = file.substring(0, file.length() - 3);
            addIfExists(workspace, out, join(dir, "test_" + base + ".py"));
            addIfExists(workspace, out, join(dir, base + "_test.py"));
            addIfExists(workspace, out, join("tests", "test_" + base + ".py"));
            addIfExists(workspace, out, join("test", "test_" + base + ".py"));
        } else if (lower.endsWith(".go") && !lower.endsWith("_test.go")) {
            String base = file.substring(0, file.length() - 3);
            addIfExists(workspace, out, join(dir, base + "_test.go"));
        }
        List<String> list = new ArrayList<>(out);
        return list.size() > MAX_TESTS ? list.subList(0, MAX_TESTS) : list;
    }

    /** 按改动文件推荐一条验证命令；无法判断返回 null（调用方保持原提示）。 */
    public static String verifyCommand(Path workspace, Collection<String> changedFiles) {
        if (workspace == null || changedFiles == null || changedFiles.isEmpty()) {
            return null;
        }
        Set<String> tests = new LinkedHashSet<>();
        Set<String> exts = new LinkedHashSet<>();
        for (String f : changedFiles) {
            if (f == null || f.isBlank()) {
                continue;
            }
            String lower = f.toLowerCase(Locale.ROOT);
            int dot = lower.lastIndexOf('.');
            if (dot >= 0) {
                exts.add(lower.substring(dot));
            }
            tests.addAll(testsFor(workspace, f));
        }
        boolean java = exts.contains(".java") || exts.contains(".kt");
        boolean js = exts.stream().anyMatch(e -> e.equals(".ts") || e.equals(".tsx")
                || e.equals(".js") || e.equals(".jsx") || e.equals(".vue") || e.equals(".mjs"));
        boolean py = exts.contains(".py");
        boolean go = exts.contains(".go");
        if (java && Files.exists(workspace.resolve("pom.xml"))) {
            String mvn = Files.exists(workspace.resolve("mvnw")) ? "./mvnw" : "mvn";
            if (tests.isEmpty()) {
                return mvn + " -q compile";
            }
            return mvn + " -q test -Dtest=" + String.join(",", simpleNames(tests));
        }
        if (java && (Files.exists(workspace.resolve("build.gradle"))
                || Files.exists(workspace.resolve("build.gradle.kts")))) {
            return (Files.exists(workspace.resolve("gradlew")) ? "./gradlew" : "gradle") + " test";
        }
        if (js && Files.exists(workspace.resolve("package.json"))) {
            String node = VerifyCommandInferrer.nodeTestCommand(workspace);
            if (node != null) {
                return node;
            }
        }
        if (py) {
            Path root = workspace;
            boolean pytest = Files.exists(root.resolve("pytest.ini")) || Files.exists(root.resolve("pyproject.toml"))
                    || Files.exists(root.resolve("tox.ini")) || Files.exists(root.resolve("setup.cfg"))
                    || Files.exists(root.resolve("tests"));
            if (pytest) {
                return tests.isEmpty() ? "python3 -m pytest"
                        : "python3 -m pytest " + String.join(" ", tests);
            }
        }
        if (go && Files.exists(workspace.resolve("go.mod"))) {
            return "go test ./...";
        }
        return VerifyCommandInferrer.infer(workspace, changedFiles);
    }

    private static List<String> simpleNames(Set<String> tests) {
        List<String> out = new ArrayList<>();
        for (String t : tests) {
            String file = t.substring(t.lastIndexOf('/') + 1);
            int dot = file.lastIndexOf('.');
            out.add(dot > 0 ? file.substring(0, dot) : file);
        }
        return out;
    }

    private static void addIfExists(Path workspace, Set<String> out, String rel) {
        if (out.size() >= MAX_TESTS || rel == null || rel.isEmpty()) {
            return;
        }
        if (Files.isRegularFile(workspace.resolve(rel))) {
            out.add(rel);
        }
    }

    /** 同一测试根下按类名兜底（覆盖非镜像包结构）。 */
    private static void scanTestRoot(Path workspace, Set<String> out, String root, String base, String suffix) {
        Path dir = workspace.resolve(root);
        if (!Files.isDirectory(dir)) {
            return;
        }
        Set<String> wanted = Set.of(base + "Test" + suffix, base + "Tests" + suffix,
                "Test" + base + suffix, base + "IT" + suffix);
        try (Stream<Path> walk = Files.walk(dir, 8)) {
            List<Path> files = walk.filter(Files::isRegularFile).limit(MAX_SCAN).toList();
            for (Path f : files) {
                if (out.size() >= MAX_TESTS) {
                    return;
                }
                if (wanted.contains(f.getFileName().toString())) {
                    out.add(workspace.relativize(f).toString());
                }
            }
        } catch (IOException ignored) {
            // 扫描失败就只用约定候选
        }
    }

    private static String join(String dir, String name) {
        return dir == null || dir.isEmpty() ? name : dir + "/" + name;
    }
}
