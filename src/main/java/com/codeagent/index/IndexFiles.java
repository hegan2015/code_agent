package com.codeagent.index;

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
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 可索引文件筛选：文本扩展名白名单 + 跳过构建目录 + 大小上限 + 二进制探测，向量与字面召回共用。 */
public final class IndexFiles {

    public static final Set<String> SKIP_DIRS = Set.of(".git", ".codeagent", "node_modules", "target", "build", "dist");
    public static final long MAX_FILE_BYTES = 200 * 1024L;
    public static final int MAX_FILES = 4000;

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
                    if (out.size() >= MAX_FILES) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (a.size() <= MAX_FILE_BYTES && isTextName(file.getFileName().toString()) && !looksBinary(file)) {
                        out.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, java.io.IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception ignored) {
            // 遍历失败按已收集部分处理，索引/检索尽力而为
        }
        out.sort(Path::compareTo);
        return out;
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
            return null;
        } catch (Exception e) {
            return null;
        }
    }
}