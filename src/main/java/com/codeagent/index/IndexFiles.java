package com.codeagent.index;

import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 可索引文件筛选：文本扩展名白名单 + 跳过构建目录 + 大小上限 + 二进制探测，向量与字面召回共用。 */
public final class IndexFiles {

    private static final Logger log = LoggerFactory.getLogger(IndexFiles.class);

    public static final Set<String> SKIP_DIRS = Set.of(".git", ".codeagent", "node_modules", "target", "build", "dist");
    public static final long MAX_FILE_BYTES = 200 * 1024L;
    /** 文件数上限：贴边时先按价值排序再截断，保留实现源码而不是遍历序碰运气的文件。 */
    public static final int MAX_FILES = 8000;

    private static final Set<String> TEXT_EXT = Set.of(
            "java", "js", "jsx", "ts", "tsx", "py", "md", "json", "xml", "yml", "yaml",
            "html", "css", "sh", "sql", "txt", "properties", "go", "rs", "c", "h", "cpp",
            "hpp", "kt", "gradle", "toml", "ini", "cfg", "conf", "csv", "vue", "rb", "php");

    private IndexFiles() {
    }

    public static boolean isTextName(String filename) {
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            return false;
        }
        return TEXT_EXT.contains(filename.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /** 收集工作区内可索引文件（确定性顺序），超过 MAX_FILES 截断。 */
    public static List<Path> collect(Path root) {
        return collect(root, MAX_FILES);
    }

    /**
     * 先全量收集再「按价值排序后截断」：旧实现遍历序到 MAX_FILES 就 TERMINATE，
     * 贴边时静默丢掉排在后面的高价值实现文件。优先级 src/main 实现 &gt; 其他源码 &gt; 测试 &gt; 文档。
     */
    static List<Path> collect(Path root, int maxFiles) {
        List<Path> out = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                    return SKIP_DIRS.contains(dir.getFileName().toString())
                            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes a) {
                    if (a.size() <= MAX_FILE_BYTES && isTextName(file.getFileName().toString()) && !looksBinary(file)) {
                        out.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception e) {
            log.debug("index files walk fail root={} msg={}", root, e.getMessage());
            // 遍历失败按已收集部分处理，索引/检索尽力而为
        }
        // 预计算优先级避免比较器里反复 relativize；同优先级内按路径排序保证确定性
        Map<Path, Integer> pri = new HashMap<>();
        for (Path p : out) {
            pri.put(p, priority(root, p));
        }
        out.sort(Comparator.comparingInt((Path p) -> pri.get(p)).thenComparing(Path::compareTo));
        return out.size() > maxFiles ? new ArrayList<>(out.subList(0, maxFiles)) : out;
    }

    /** 截断优先级：0=src/main 实现，1=其他源码，2=测试，3=文档。 */
    static int priority(Path root, Path f) {
        String rel = root.relativize(f).toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        String name = f.getFileName().toString().toLowerCase(Locale.ROOT);
        if (rel.startsWith("src/main/") || rel.contains("/src/main/")) {
            return 0;
        }
        boolean test = rel.startsWith("src/test/") || rel.contains("/src/test/")
                || rel.startsWith("test/") || rel.startsWith("tests/")
                || rel.contains("/test/") || rel.contains("/tests/")
                || name.endsWith("test.java") || name.endsWith("test.ts") || name.endsWith("test.tsx")
                || name.endsWith("test.js") || name.endsWith("_test.go") || name.endsWith("_test.py")
                || name.startsWith("test_");
        if (test) {
            return 2;
        }
        boolean doc = rel.startsWith("docs/") || rel.startsWith("doc/") || rel.contains("/docs/")
                || name.endsWith(".md") || name.endsWith(".txt");
        return doc ? 3 : 1;
    }

    public static boolean looksBinary(Path f) {
        try (InputStream in = Files.newInputStream(f)) {
            byte[] buf = in.readNBytes(4000);
            for (byte b : buf) {
                if (b == 0) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            log.debug("index binary probe fail file={} msg={}", f, e.getMessage());
            return true;
        }
    }

    /** 严格 UTF-8 读取；解码失败或超限返回 null（调用方跳过该文件）。 */
    public static String readTextOrNull(Path f) {
        try {
            if (Files.size(f) > MAX_FILE_BYTES) {
                return null;
            }
            byte[] bytes = Files.readAllBytes(f);
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            log.debug("index read non-utf8 file={}", f);
            return null;
        } catch (Exception e) {
            log.debug("index read fail file={} msg={}", f, e.getMessage());
            return null;
        }
    }
}