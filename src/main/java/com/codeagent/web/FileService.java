package com.codeagent.web;

import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SessionManager;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** 文件接口的路径守卫与读取：越界、符号链接逃逸、二进制/编码与容量上限集中在此。 */
@Service
public class FileService {

    private final SessionManager sessions;

    public FileService(SessionManager sessions) {
        this.sessions = sessions;
    }

    public AgentSession session(String id) {
        return sessions.get(id);
    }

    /** 解析会话工作区真实根目录。 */
    public Path realRoot(String sessionId) throws IOException {
        return sessions.get(sessionId).root().toRealPath();
    }

    /** 工作区内的普通文件；拒绝目录穿越与指向工作区外的符号链接。 */
    public Path resolveInside(String sessionId, String path) throws IOException {
        Path base = realRoot(sessionId);
        Path f = base.resolve(path).normalize();
        if (!f.startsWith(base) || !Files.isRegularFile(f)) {
            throw new IllegalArgumentException("文件不存在或越界：" + path);
        }
        if (!f.toRealPath().startsWith(base)) {
            throw new IllegalArgumentException("符号链接越界：" + path);
        }
        return f;
    }

    /** 文本预览：默认 200KB，可按 cap 提升至 1MB；二进制与非 UTF-8 拒绝。 */
    public Map<String, Object> content(String sessionId, String path, int requestedCap) throws IOException {
        Path f = resolveInside(sessionId, path);
        long size = Files.size(f);
        int cap = Math.max(200_000, Math.min(1_000_000, requestedCap));
        byte[] bytes;
        try (var in = Files.newInputStream(f)) {
            bytes = in.readNBytes(cap + 1);
        }
        for (int i = 0; i < Math.min(bytes.length, 8000); i++) {
            if (bytes[i] == 0) {
                throw new IllegalArgumentException("二进制文件不支持预览：" + path);
            }
        }
        boolean truncated = bytes.length > cap;
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, 0, Math.min(bytes.length, cap))).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("文件不是有效的 UTF-8 文本，不支持预览：" + path);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", path);
        out.put("bytes", size);
        out.put("cap", cap);
        out.put("truncated", truncated);
        out.put("content", text);
        return out;
    }

    /** 原始字节预览：扩展名白名单 + 10MB 上限，流式返回避免整文件进堆。 */
    public ResponseEntity<Resource> raw(String sessionId, String path) throws IOException {
        Path f = resolveInside(sessionId, path);
        String name = f.getFileName().toString().toLowerCase();
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1);
        String type = switch (ext) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "bmp" -> "image/bmp";
            case "ico" -> "image/x-icon";
            case "svg" -> "image/svg+xml";
            case "pdf" -> "application/pdf";
            default -> throw new IllegalArgumentException("该格式不支持原始预览：" + path);
        };
        long size = Files.size(f);
        if (size > 10_000_000L) {
            throw new IllegalArgumentException("文件超过 10MB 原始预览上限：" + path);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.set("Content-Type", type);
        headers.set("Content-Length", String.valueOf(size));
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Content-Disposition", "inline");
        if ("svg".equals(ext)) {
            // SVG 可携带脚本，sandbox 使其即使被直接打开也不执行
            headers.set("Content-Security-Policy", "sandbox");
        }
        InputStreamResource body = new InputStreamResource(Files.newInputStream(f));
        return new ResponseEntity<>(body, headers, HttpStatus.OK);
    }
}
