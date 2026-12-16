package com.codeagent.web;

import com.codeagent.agent.AgentSession;
import com.codeagent.index.FileIndex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** 文件浏览：@ 补全、目录树、文件名搜索、文本与原图/PDF 预览。 */
@RestController
@RequestMapping("/api/files")
public class FileController {

    private static final Logger log = LoggerFactory.getLogger(FileController.class);

    private final FileIndex fileIndex;
    private final FileService files;

    public FileController(FileIndex fileIndex, FileService files) {
        this.fileIndex = fileIndex;
        this.files = files;
    }

    /** @ 文件补全：只列工作区内、不跟随符号链接越界。 */
    @GetMapping
    public Map<String, Object> files(@RequestParam("session_id") String id,
                                     @RequestParam(value = "prefix", required = false) String prefix) {
        AgentSession s = files.session(id);
        String p = prefix == null ? "" : prefix;
        Path base = s.root();
        Path dir = p.contains("/") ? base.resolve(p.substring(0, p.lastIndexOf('/') + 1)).normalize() : base;
        String stem = p.contains("/") ? p.substring(p.lastIndexOf('/') + 1) : p;
        List<String> out = new ArrayList<>();
        if (!dir.startsWith(base) || !Files.isDirectory(dir)) {
            return Map.of("prefix", p, "entries", out);
        }
        try (Stream<Path> st = Files.list(dir)) {
            st.sorted().limit(400).forEach(f -> {
                String n = f.getFileName().toString();
                if (!n.startsWith(stem) || n.startsWith(".git")) {
                    return;
                }
                String rel = base.relativize(f).toString();
                out.add(Files.isDirectory(f) ? rel + "/" : rel);
            });
        } catch (Exception e) {
            log.debug("file completions fail session={} dir={} msg={}", id, dir, e.getMessage());
            return Map.of("prefix", p, "entries", out, "error", String.valueOf(e.getMessage()));
        }
        return Map.of("prefix", p, "entries", out);
    }

    /** 文件树：本地索引缓存，path 下 depth 层（1..4），目录可懒加载展开。 */
    @GetMapping("/tree")
    public Map<String, Object> fileTree(@RequestParam("session_id") String id,
                                        @RequestParam(value = "path", required = false) String path,
                                        @RequestParam(value = "depth", defaultValue = "2") int depth,
                                        @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        AgentSession s = files.session(id);
        String p = path == null ? "" : path;
        Path base = s.root();
        if (refresh) {
            fileIndex.invalidate(base);
        }
        if (!p.isEmpty()) {
            Path dir = base.resolve(p).normalize();
            if (!dir.startsWith(base) || !Files.isDirectory(dir)) {
                throw new IllegalArgumentException("目录不存在或越界：" + p);
            }
        }
        return fileIndex.tree(base, p, Math.max(1, Math.min(4, depth)));
    }

    /** 文件名搜索：索引子串匹配，供浏览面板过滤。 */
    @GetMapping("/search")
    public Map<String, Object> fileSearch(@RequestParam("session_id") String id,
                                          @RequestParam("q") String q) {
        AgentSession s = files.session(id);
        if (q == null || q.isBlank()) {
            return Map.of("q", "", "entries", List.of());
        }
        return Map.of("q", q, "entries", fileIndex.search(s.root(), q, 100));
    }

    @GetMapping("/content")
    public Map<String, Object> fileContent(@RequestParam("session_id") String id,
                                           @RequestParam("path") String path,
                                           @RequestParam(name = "cap", defaultValue = "200000") int requestedCap)
            throws Exception {
        return files.content(id, path, requestedCap);
    }

    @GetMapping("/raw")
    public ResponseEntity<Resource> fileRaw(@RequestParam("session_id") String id,
                                            @RequestParam("path") String path) throws Exception {
        return files.raw(id, path);
    }
}
