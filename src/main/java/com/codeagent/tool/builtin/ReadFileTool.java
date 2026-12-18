package com.codeagent.tool.builtin;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import java.nio.ByteBuffer;
import java.util.HexFormat;
import org.springframework.stereotype.Component;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** ReadFile 工具：读取工作区文本文件并支持行范围、编码校验与内容摘要。 */
@Component
public class ReadFileTool implements Tool {

    @Override
    public String name() {
        return "ReadFile";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(),
                "读取工作区内的文件。涉及已有文件的内容必须先读，禁止凭记忆复述。大文件用 offset/limit 分段读。",
                Schemas.props(
                        "path", Schemas.prop("string", "相对工作区路径"),
                        "offset", Schemas.prop("integer", "起始行号，从 1 开始，默认 1"),
                        "limit", Schemas.prop("integer", "读取行数，默认 2000"),
                        "force", Schemas.prop("boolean", "文件未变更时也强制重发全文，默认 false")),
                List.of("path"));
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    /** 单次读取上限：整文件正文进历史后每轮重发，12k 字符足够定位，余量用 offset 续读。 */
    @Override
    public int resultLimit() {
        return 12_000;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object p = args.get("path");
        if (!(p instanceof String path) || path.isBlank()) {
            return ToolResult.fail("缺少参数 path（string，相对工作区路径）。示例：{\"path\":\"src/A.java\"}");
        }
        Path file = ctx.resolve(path);
        if (Files.isDirectory(file)) {
            return ToolResult.fail("这是目录，不是文件：" + path + "。用 Glob 列举目录内容。");
        }
        if (!Files.exists(file)) {
            return ToolResult.fail("文件不存在：" + path + "。当前目录文件：" + siblings(file)
                    + "。如需新建请用 WriteFile。");
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            for (int i = 0; i < Math.min(bytes.length, 8000); i++) {
                if (bytes[i] == 0) {
                    return ToolResult.fail("二进制文件，无法按文本读取：" + path + "。请用 Bash 配合专用工具处理。");
                }
            }
            String text;
            try {
                text = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException e) {
                return ToolResult.fail("UTF-8 解码失败：" + path + "。该文件可能是 GBK 等其他编码，请用 Bash iconv 转码后再读。");
            }
            if (text.isEmpty()) {
                recordRead(ctx.session, path, file, bytes, true);
                return ToolResult.ok("[文件为空] " + path);
            }
            String[] lines = text.split("\n", -1);
            int offset = Math.max(1, intArg(args, "offset", 1));
            int limit = Math.max(1, intArg(args, "limit", 2000));
            int from = Math.min(offset - 1, lines.length);
            int to = Math.min(from + limit, lines.length);
            boolean rangeRead = args.containsKey("offset") || args.containsKey("limit");
            boolean fullRead = !rangeRead && to >= lines.length;
            if (fullRead && !boolArg(args, "force", false)) {
                AgentSession.ReadState prev = ctx.session.readState.get(path);
                if (prev != null && prev.full() && prev.hash().equals(sha256(bytes))) {
                    recordRead(ctx.session, path, file, bytes, true);
                    return ToolResult.ok("[未变更] " + path + "（" + lines.length
                            + " 行，与上次完整读取内容一致，正文未重发；若上下文中已无该内容，传 force=true 重读）");
                }
            }
            /* 按行装到预算为止，而不是让执行侧对整段正文做 substring：
               截在半行会丢掉续读提示，模型既不知道少了什么也不知道怎么取余量。 */
            StringBuilder sb = new StringBuilder();
            int budget = resultLimit() - 200;
            int delivered = from;
            for (int i = from; i < to; i++) {
                String line = lines[i];
                if (line.length() > 2000) {
                    line = line.substring(0, 2000) + "[行内截断]";
                }
                String row = (i + 1) + "\t" + line + "\n";
                if (i > from && sb.length() + row.length() > budget) {
                    break;
                }
                sb.append(row);
                delivered = i + 1;
            }
            /* 「整篇读过」以实际交付为准：只交付了前半篇却记 full=true，
               下次整读会回「[未变更]」，模型永远看不到后半篇。 */
            recordRead(ctx.session, path, file, bytes, fullRead && delivered >= lines.length);
            if (delivered < lines.length) {
                sb.append("[已读 ").append(from + 1).append('-').append(delivered).append(" 行，共 ")
                        .append(lines.length).append(" 行，用 offset=").append(delivered + 1).append(" 继续]");
                return new ToolResult(true, sb.toString()).truncated();
            }
            return ToolResult.ok(sb.toString());
        } catch (Exception e) {
            return ToolResult.fail("读取失败：" + path + "，原因 " + e.getMessage() + "。请确认路径与权限后重试。");
        }
    }

    static void recordRead(AgentSession s, String path, Path file, byte[] bytes, boolean full) throws Exception {
        String hash = sha256(bytes);
        s.readState.put(path, new AgentSession.ReadState(Files.getLastModifiedTime(file).toMillis(), hash, full));
        int lines = 0;
        for (byte b : bytes) {
            if (b == '\n') {
                lines++;
            }
        }
        if (bytes.length > 0 && bytes[bytes.length - 1] != '\n') {
            lines++;
        }
        s.recordReadLedger(path, hash, lines, full);
    }

    static String sha256(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(bytes));
    }

    private String siblings(Path file) {
        Path dir = file.getParent();
        if (dir == null || !Files.isDirectory(dir)) {
            return "（目录不存在）";
        }
        try (Stream<Path> st = Files.list(dir)) {
            return st.limit(20).map(x -> x.getFileName().toString()).reduce((a, b) -> a + ", " + b).orElse("（空目录）");
        } catch (Exception e) {
            return "（列举失败：" + e.getMessage() + "）";
        }
    }

    static int intArg(Map<String, Object> args, String key, int def) {
        Object v = args.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    static boolean boolArg(Map<String, Object> args, String key, boolean def) {
        Object v = args.get(key);
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s) {
            return Boolean.parseBoolean(s);
        }
        return def;
    }
}
