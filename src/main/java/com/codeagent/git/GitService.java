package com.codeagent.git;

import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 只按用户勾选的文件提交：参数走 ProcessBuilder 列表（不经 shell），路径限工作区内且拒绝敏感文件。
 */
@Component
public class GitService {

    private static final long TIMEOUT_MS = 60_000L;
    private static final int MAX_DIFF_FILES = 300;
    private static final long MAX_DIFF_FILE_BYTES = 2_000_000L;
    private static final List<String> BINARY_EXT = List.of(
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".pdf", ".zip", ".gz", ".tar", ".jar",
            ".woff", ".woff2", ".ttf", ".otf", ".mp3", ".mp4", ".mov", ".avi", ".so", ".dylib", ".class",
            ".exe", ".bin", ".dat", ".sqlite", ".db");

    public Map<String, Object> commit(Path workspace, List<String> files, String message, boolean push) {
        Path ws = workspace.toAbsolutePath().normalize();
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("提交说明不能为空");
        }
        String msg = message.trim();
        if (msg.length() > 2000) {
            throw new IllegalArgumentException("提交说明最长 2000 字符");
        }
        if (msg.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("提交说明含非法字符");
        }
        List<String> rels = validateFiles(ws, files);
        synchronized (this) {
            Map<String, Object> rev = run(ws, List.of("git", "rev-parse", "--is-inside-work-tree"));
            if ((int) rev.get("exit") != 0 || !"true".equals(String.valueOf(rev.get("output")).trim())) {
                throw new IllegalArgumentException("工作区不是 git 仓库：" + ws + "。请先 git init 或换到仓库目录。");
            }
            List<Map<String, Object>> steps = new ArrayList<>();
            List<String> add = new ArrayList<>(List.of("git", "add", "-A", "--"));
            add.addAll(rels);
            Map<String, Object> addRes = run(ws, add);
            steps.add(step("git add", addRes));
            if ((int) addRes.get("exit") != 0) {
                return result(false, false, null, false, steps, "暂存失败：" + addRes.get("output"));
            }
            List<String> check = new ArrayList<>(List.of("git", "diff", "--cached", "--name-only", "--"));
            check.addAll(rels);
            Map<String, Object> staged = run(ws, check);
            steps.add(step("git diff --cached", staged));
            if ((int) staged.get("exit") == 0 && String.valueOf(staged.get("output")).trim().isEmpty()) {
                return result(false, false, null, false, steps, "所选文件没有可提交的改动");
            }
            Map<String, Object> commitRes = run(ws, List.of("git", "commit", "-m", msg));
            steps.add(step("git commit", commitRes));
            if ((int) commitRes.get("exit") != 0) {
                return result(false, false, null, false, steps, "提交失败：" + commitRes.get("output"));
            }
            Map<String, Object> head = run(ws, List.of("git", "rev-parse", "--short", "HEAD"));
            String sha = String.valueOf(head.get("output")).trim();
            if (!push) {
                return result(true, true, sha, false, steps, "已提交 " + sha);
            }
            Map<String, Object> pushRes = run(ws, List.of("git", "push"));
            steps.add(step("git push", pushRes));
            boolean pushed = (int) pushRes.get("exit") == 0;
            return result(pushed, true, sha, pushed, steps,
                    pushed ? "已提交并推送 " + sha : "已提交 " + sha + "，但推送失败：" + pushRes.get("output"));
        }
    }

    public Map<String, Object> status(Path workspace) {
        Path ws = workspace.toAbsolutePath().normalize();
        Map<String, Object> rev = run(ws, List.of("git", "rev-parse", "--is-inside-work-tree"));
        boolean repo = (int) rev.get("exit") == 0 && "true".equals(String.valueOf(rev.get("output")).trim());
        Map<String, Object> branch = run(ws, List.of("git", "rev-parse", "--abbrev-ref", "HEAD"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("workspace", ws.toString());
        out.put("is_repo", repo);
        out.put("branch", repo ? String.valueOf(branch.get("output")).trim() : null);
        return out;
    }

    private List<String> validateFiles(Path ws, List<String> files) {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("至少勾选一个文件");
        }
        List<String> out = new ArrayList<>();
        for (String raw : files) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String rel = raw.trim().replace('\\', '/');
            if (rel.length() > 500 || rel.indexOf('\0') >= 0 || rel.startsWith("-")) {
                throw new IllegalArgumentException("非法文件路径：" + raw);
            }
            Path target = ws.resolve(rel).normalize();
            if (!target.startsWith(ws) || target.equals(ws)) {
                throw new IllegalArgumentException("路径越出工作区：" + raw);
            }
            for (String seg : ws.relativize(target).toString().replace('\\', '/').split("/")) {
                if (seg.equals("..") || seg.equals(".git") || seg.equals(".ssh")) {
                    throw new IllegalArgumentException("拒绝提交敏感路径：" + raw);
                }
            }
            String name = target.getFileName().toString().toLowerCase();
            if (name.equals(".env") || name.endsWith(".pem") || name.equals("id_rsa") || name.startsWith(".env.")) {
                throw new IllegalArgumentException("拒绝提交敏感文件：" + raw);
            }
            if (!out.contains(rel)) {
                out.add(rel);
            }
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("至少勾选一个文件");
        }
        return out;
    }

    private Map<String, Object> step(String name, Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cmd", name);
        m.put("exit", r.get("exit"));
        m.put("output", r.get("output"));
        return m;
    }

    private Map<String, Object> result(boolean ok, boolean committed, String sha, boolean pushed,
                                       List<Map<String, Object>> steps, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", ok);
        m.put("committed", committed);
        m.put("commit", sha);
        m.put("pushed", pushed);
        m.put("message", message);
        m.put("steps", steps);
        return m;
    }

    private Map<String, Object> run(Path cwd, List<String> cmd) {
        return run(cwd, cmd, 20_000);
    }

    private Map<String, Object> run(Path cwd, List<String> cmd, int cap) {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true);
        try {
            Process p = pb.start();
            byte[] head = new byte[cap];
            int headLen = 0;
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    int copy = Math.min(n, head.length - headLen);
                    if (copy > 0) {
                        System.arraycopy(buf, 0, head, headLen, copy);
                        headLen += copy;
                    }
                }
            }
            /* 不能 trim：-z 状态流首条目的前导空格、git show 内容的首空行都是有效数据；
               调用方各自按需 trim 展示用字段 */
            String output = new String(head, 0, headLen, StandardCharsets.UTF_8);
            boolean done = p.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!done) {
                p.destroyForcibly();
                output = output + "\n[超时 " + TIMEOUT_MS + "ms 已终止]";
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("exit", done ? p.exitValue() : -1);
            m.put("output", output);
            return m;
        } catch (Exception e) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("exit", -1);
            m.put("output", "执行失败：" + e.getMessage());
            return m;
        }
    }

    /**
     * 工作区 vs HEAD 的逐文件前后内容：客户端自己渲染 diff，不依赖 git 的文本 diff 格式。
     * 全是只读命令；路径限工作区内，敏感文件与二进制只回状态不回内容。
     */
    public Map<String, Object> diff(Path workspace, String pathFilter) {
        Path ws = workspace.toAbsolutePath().normalize();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("workspace", ws.toString());
        boolean repo = (int) run(ws, List.of("git", "rev-parse", "--is-inside-work-tree")).get("exit") == 0;
        out.put("is_repo", repo);
        if (!repo) {
            out.put("files", List.of());
            out.put("note", "工作区不是 git 仓库");
            return out;
        }
        out.put("branch", String.valueOf(run(ws, List.of("git", "rev-parse", "--abbrev-ref", "HEAD"))
                .get("output")).trim());
        out.put("base", "HEAD");

        List<String> cmd = new ArrayList<>(List.of("git", "status", "--porcelain", "-z", "--untracked-files=all"));
        String filter = normalizeFilter(ws, pathFilter);
        if (filter != null) {
            cmd.add("--");
            cmd.add(filter);
        }
        String raw = String.valueOf(run(ws, cmd, 1_000_000).get("output"));
        List<Map<String, Object>> files = new ArrayList<>();
        boolean truncated = false;
        String[] entries = raw.split("\u0000");
        for (int i = 0; i < entries.length; i++) {
            String e = entries[i];
            if (e.length() < 4) {
                continue;
            }
            String xy = e.substring(0, 2);
            String rel = e.substring(3).trim();
            /* 重命名/复制在 -z 格式里多一条原路径记录，跳过 */
            if (xy.indexOf('R') >= 0 || xy.indexOf('C') >= 0) {
                i++;
            }
            if (files.size() >= MAX_DIFF_FILES) {
                truncated = true;
                break;
            }
            files.add(fileDiff(ws, rel, xy));
        }
        out.put("files", files);
        out.put("truncated", truncated);
        out.put("count", files.size());
        return out;
    }

    private Map<String, Object> fileDiff(Path ws, String rel, String xy) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", rel);
        m.put("status", statusName(xy));
        m.put("codes", xy);
        Path target = ws.resolve(rel).normalize();
        boolean inside = target.startsWith(ws) && !target.equals(ws);
        if (!inside) {
            m.put("skipped", "路径越出工作区，不读取内容");
            return m;
        }
        if (sensitive(rel)) {
            m.put("skipped", "敏感路径，不读取内容");
            return m;
        }
        if (binaryExt(rel)) {
            m.put("binary", true);
            m.put("skipped", "二进制文件，不比对内容");
            return m;
        }
        boolean deleted = xy.indexOf('D') >= 0;
        Map<String, Object> show = run(ws, List.of("git", "show", "HEAD:" + rel), (int) MAX_DIFF_FILE_BYTES + 1);
        if ((int) show.get("exit") == 0) {
            String before = String.valueOf(show.get("output"));
            m.put("before", before);
            m.put("before_bytes", before.length());
        } else {
            m.put("before", null);
        }
        if (!deleted && Files.isRegularFile(target)) {
            try {
                long size = Files.size(target);
                if (size > MAX_DIFF_FILE_BYTES) {
                    m.put("skipped", "文件超过 2MB，不比对内容");
                    m.put("after_bytes", size);
                    return m;
                }
                byte[] bytes = Files.readAllBytes(target);
                if (hasNul(bytes)) {
                    m.put("binary", true);
                    m.put("skipped", "二进制内容，不比对");
                    return m;
                }
                String after = new String(bytes, StandardCharsets.UTF_8);
                m.put("after", after);
                m.put("after_bytes", size);
            } catch (Exception e) {
                m.put("skipped", "读取失败：" + e.getMessage());
            }
        } else {
            m.put("after", null);
        }
        return m;
    }

    private String statusName(String xy) {
        if (xy.equals("??")) {
            return "untracked";
        }
        if (xy.indexOf('A') >= 0) {
            return "added";
        }
        if (xy.indexOf('D') >= 0) {
            return "deleted";
        }
        if (xy.indexOf('R') >= 0) {
            return "renamed";
        }
        if (xy.indexOf('M') >= 0) {
            return "modified";
        }
        if (xy.indexOf('T') >= 0) {
            return "typechange";
        }
        return "changed";
    }

    private String normalizeFilter(Path ws, String pathFilter) {
        if (pathFilter == null || pathFilter.isBlank()) {
            return null;
        }
        String rel = pathFilter.trim().replace('\\', '/');
        if (rel.startsWith("-") || rel.indexOf('\0') >= 0 || rel.length() > 500) {
            throw new IllegalArgumentException("非法路径过滤：" + pathFilter);
        }
        Path t = ws.resolve(rel).normalize();
        if (!t.startsWith(ws)) {
            throw new IllegalArgumentException("路径越出工作区：" + pathFilter);
        }
        String out = ws.relativize(t).toString().replace('\\', '/');
        return out.isEmpty() || out.equals(".") ? null : out;
    }

    private boolean sensitive(String rel) {
        String lower = rel.toLowerCase();
        for (String seg : rel.split("/")) {
            if (seg.equals(".git") || seg.equals(".ssh")) {
                return true;
            }
        }
        String name = rel.substring(rel.lastIndexOf('/') + 1).toLowerCase();
        return name.equals(".env") || name.startsWith(".env.") || name.endsWith(".pem")
                || name.endsWith(".key") || name.equals("id_rsa") || lower.contains("credentials");
    }

    private boolean binaryExt(String rel) {
        int dot = rel.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        return BINARY_EXT.contains(rel.substring(dot).toLowerCase());
    }

    private boolean hasNul(byte[] bytes) {
        int n = Math.min(bytes.length, 8000);
        for (int i = 0; i < n; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }
}
