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
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true);
        try {
            Process p = pb.start();
            byte[] head = new byte[20_000];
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
            String output = new String(head, 0, headLen, StandardCharsets.UTF_8).trim();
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
}
