package com.codeagent.tool.builtin;

import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** EditFile 工具：按精确原文替换文件内容，要求先读取且保持唯一匹配。 */
@Component
public class EditFileTool implements Tool {

    @Override
    public String name() {
        return "EditFile";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "精确替换文件中的原文。必须先 ReadFile。old_string 严格按原文匹配（含缩进与空白），不做模糊匹配。",
                Schemas.props(
                        "path", Schemas.prop("string", "相对工作区路径"),
                        "old_string", Schemas.prop("string", "被替换的精确原文，须含足够上下文以保证唯一"),
                        "new_string", Schemas.prop("string", "替换后的文本"),
                        "replace_all", Schemas.prop("boolean", "默认 false")),
                List.of("path", "old_string", "new_string"));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object p = args.get("path");
        Object o = args.get("old_string");
        Object n = args.get("new_string");
        if (!(p instanceof String path) || !(o instanceof String oldStr) || !(n instanceof String newStr)) {
            return ToolResult.fail("缺少参数：path / old_string / new_string 均为 string 且必填。");
        }
        if (oldStr.equals(newStr)) {
            return ToolResult.fail("old_string 与 new_string 相同，这是空操作。请给出真正要改的内容。");
        }
        if (oldStr.isEmpty()) {
            return ToolResult.fail("old_string 不能为空。新建文件请用 WriteFile。");
        }
        Path file = ctx.resolve(path);
        if (!Files.exists(file)) {
            return ToolResult.fail("文件不存在：" + path + "。新建请用 WriteFile。");
        }
        synchronized (ctx.session.fileLock(path)) {
            try {
                ToolResult guard = PreWriteGuard.check(ctx.session, path, file);
                if (guard != null) {
                    return guard;
                }
                String text = Files.readString(file);
                boolean crlf = text.contains("\r\n");
                String normalized = crlf ? text.replace("\r\n", "\n") : text;
                String oldNorm = oldStr.replace("\r\n", "\n");
                String newNorm = newStr.replace("\r\n", "\n");
                int count = countOccurrences(normalized, oldNorm);
                boolean all = ReadFileTool.boolArg(args, "replace_all", false);
                if (count == 0) {
                    return ToolResult.fail("匹配不到 old_string：" + path
                            + "。可能缩进/空白不一致（本工具不做 trim 与缩进归一），请重读确认原文。");
                }
                if (!all && count != 1) {
                    return ToolResult.fail("old_string 在 " + path + " 中匹配 " + count
                            + " 处，不唯一。请补充上下文使其唯一，或显式 replace_all=true。");
                }
                int firstLine = normalized.substring(0, normalized.indexOf(oldNorm)).split("\n", -1).length;
                String updated = all ? normalized.replace(oldNorm, newNorm)
                        : replaceFirst(normalized, oldNorm, newNorm);
                String outText = crlf ? updated.replace("\n", "\r\n") : updated;
                Files.writeString(file, outText);
                byte[] bytes = Files.readAllBytes(file);
                ReadFileTool.recordRead(ctx.session, path, file, bytes, true);
                int changedLines = Math.max(1, newNorm.split("\n", -1).length);
                return ToolResult.ok("已替换 " + (all ? count : 1) + " 处：" + path
                        + "，变更行号范围约 " + firstLine + "-" + (firstLine + changedLines - 1))
                        .change(path, "modified", text, updated);
            } catch (Exception e) {
                return ToolResult.fail("编辑失败：" + path + "，原因 " + e.getMessage() + "。请重读文件确认现状。");
            }
        }
    }

    private String replaceFirst(String text, String oldStr, String newStr) {
        int i = text.indexOf(oldStr);
        return text.substring(0, i) + newStr + text.substring(i + oldStr.length());
    }

    private int countOccurrences(String text, String sub) {
        int n = 0;
        int i = text.indexOf(sub);
        while (i >= 0) {
            n++;
            i = text.indexOf(sub, i + sub.length());
        }
        return n;
    }
}
