package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import java.io.IOException;
import java.util.regex.Matcher;
import org.springframework.stereotype.Component;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** WriteFile 工具：原子写入或覆盖工作区文件，并校验占位内容与写入截断。 */
@Component
public class WriteFileTool implements Tool {

    private static final Pattern PLACEHOLDER = Pattern.compile(
            "//\\s*\\.\\.\\.|（其余不变）|\\(其余不变\\)|rest of (the )?(code|file)|此处省略|TODO: 补全其余");

    @Override
    public String name() {
        return "WriteFile";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(), "全量覆盖写入工作区内文件。已存在的文件必须先 ReadFile。content 必须是完整内容，不允许省略占位符。",
                Schemas.props(
                        "path", Schemas.prop("string", "相对工作区路径"),
                        "content", Schemas.prop("string", "完整文件内容，不允许省略占位符")),
                List.of("path", "content"));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object p = args.get("path");
        Object c = args.get("content");
        if (!(p instanceof String path) || path.isBlank()) {
            return ToolResult.fail("缺少参数 path（string）。");
        }
        if (!(c instanceof String content)) {
            return ToolResult.fail("缺少参数 content（string，完整文件内容）。");
        }
        Matcher m = PLACEHOLDER.matcher(content);
        if (m.find()) {
            return ToolResult.fail("content 含省略占位符「" + m.group() + "」。WriteFile 是全量覆盖，必须给出完整内容，否则会把原代码删掉。");
        }
        Path file = ctx.resolve(path);
        try {
            if (Files.exists(file)) {
                ToolResult guard = PreWriteGuard.check(ctx.session, path, file);
                if (guard != null) {
                    return guard;
                }
            }
            Files.createDirectories(file.getParent());
            String before = "";
            boolean beforeTruncated = false;
            boolean existed = Files.exists(file);
            if (existed) {
                beforeTruncated = Files.size(file) > ToolResult.MAX_CHANGE_CHARS;
                if (!beforeTruncated) {
                    before = Files.readString(file);
                }
            }
            Path tmp = Files.createTempFile(file.getParent(), ".ca-", ".tmp");
            Files.writeString(tmp, content);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            byte[] bytes = Files.readAllBytes(file);
            ReadFileTool.recordRead(ctx.session, path, file, bytes, true);
            long lines = content.isEmpty() ? 0 : content.split("\n", -1).length;
            return ToolResult.ok("已写入 " + path + "，" + content.length() + " 字符 / " + lines + " 行")
                    .change(path, existed ? "modified" : "created", before, content, beforeTruncated, false);
        } catch (IOException e) {
            long usable = usableSpace(file);
            return ToolResult.fail("写入失败：" + path + "，原因 " + e.getMessage()
                    + "。当前可用空间 " + usable + " 字节。若为磁盘满请清理后重试，不得视为已写入。");
        } catch (Exception e) {
            return ToolResult.fail("写入失败：" + path + "，原因 " + e.getMessage() + "。请检查路径与权限。");
        }
    }

    static long usableSpace(Path p) {
        try {
            Path dir = Files.isDirectory(p) ? p : p.getParent();
            return Files.getFileStore(dir == null ? Path.of(".") : dir).getUsableSpace();
        } catch (Exception e) {
            return -1;
        }
    }
}

/** Write/Edit 共用的前置校验：必须先读，且读后未被外部改动。 */
final class PreWriteGuard {

    private PreWriteGuard() {
    }

    static ToolResult check(AgentSession s, String path, Path file) throws Exception {
        AgentSession.ReadState st = s.readState.get(path);
        if (st == null) {
            return ToolResult.fail("先 ReadFile 再写，避免覆盖未读内容：" + path);
        }
        long mtime = Files.getLastModifiedTime(file).toMillis();
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        String hash = HexFormat.of().formatHex(md.digest(Files.readAllBytes(file)));
        if (mtime != st.mtime() || !hash.equals(st.hash())) {
            return ToolResult.fail("文件在读取后被外部修改：" + path + "。请重新 ReadFile 确认现状后再改。");
        }
        return null;
    }
}
