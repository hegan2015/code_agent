package com.codeagent.subagent;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.context.ResourceGuard;
import com.codeagent.error.ErrorCode;
import org.springframework.stereotype.Component;

import java.io.File;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Git Worktree 隔离（详细设计 §11）。
 * 不 stash、不切主仓库分支、不自动 merge；磁盘不足直接拒绝并回字节数。
 */
@Component
public class WorktreeManager {

    private final AppProps props;
    private final ResourceGuard guard;
    private final AtomicInteger seq = new AtomicInteger();

    public WorktreeManager(AppProps props, ResourceGuard guard) {
        this.props = props;
        this.guard = guard;
    }

    public record Worktree(Path repo, Path path, String branch, String baseRef, String baselineStatus) {
    }

    public record Created(Worktree worktree, String error) {
    }

    public Created create(AgentSession s, String taskSlug) {
        Path repo = s.workspace;
        String top = git(repo, "rev-parse", "--show-toplevel");
        if (top == null || top.isBlank()) {
            return new Created(null, "worktree 需要 git 仓库，当前工作区不是：" + repo);
        }
        repo = Path.of(top.trim());
        if (count(repo) >= props.getMaxWorktrees()) {
            return new Created(null, "工作树数已达上限 " + props.getMaxWorktrees()
                    + "，请先回收无变更工作树或改串行执行。");
        }
        String baseline = git(repo, "status", "--porcelain");
        Path parent = repo.getParent() == null ? repo : repo.getParent();
        Path root = parent.resolve(".codeagent-worktrees");
        ResourceGuard.DiskCheck disk = guard.precheckWorktree(repo, root);
        if (!disk.ok()) {
            return new Created(null, ErrorCode.E_DISK_QUOTA_EXCEEDED + ": " + disk.reason());
        }
        String baseRef = git(repo, "rev-parse", "HEAD");
        if (baseRef == null || baseRef.isBlank()) {
            return new Created(null, "仓库无 HEAD（空仓库），无法建工作树。请先提交一次。");
        }
        baseRef = baseRef.trim();
        String shortId = s.id.length() > 10 ? s.id.substring(2, 10) : s.id;
        String slug = taskSlug == null || taskSlug.isBlank() ? "task"
                : taskSlug.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
        if (slug.length() > 24) {
            slug = slug.substring(0, 24);
        }
        Path lockFile = repo.resolve(".git/codeagent.lock");
        try {
            Files.createDirectories(lockFile.getParent());
            Files.createDirectories(root);
        } catch (Exception e) {
            return new Created(null, "准备工作树目录失败：" + e.getMessage());
        }
        try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = ch.lock()) {
            for (int attempt = 0; attempt < 5; attempt++) {
                int n = seq.incrementAndGet();
                String branch = "agent/" + shortId + "-" + slug + "-" + n;
                Path path = root.resolve(shortId + "-" + n);
                String err = gitErr(repo, "worktree", "add", "-b", branch, path.toString(), baseRef);
                if (err == null) {
                    return new Created(new Worktree(repo, path, branch, baseRef, baseline), null);
                }
                if (!err.contains("already exists") && !err.contains("is already used")) {
                    return new Created(null, ErrorCode.E_WORKTREE_CONFLICT + ": " + err);
                }
            }
            return new Created(null, ErrorCode.E_WORKTREE_CONFLICT + ": 分支名连续 5 次冲突，请换任务名或清理旧分支");
        } catch (Exception e) {
            return new Created(null, "取仓库锁失败：" + e.getMessage());
        }
    }

    public record Finish(boolean removed, boolean hasChanges, String branch, String changedFiles, String note) {
    }

    /** 无变更自动清理；有变更保留分支交用户决定，绝不自动 merge。 */
    public Finish finish(Worktree w) {
        String status = git(w.path(), "status", "--porcelain");
        String diff = git(w.repo(), "diff", "--name-status", w.baseRef() + ".." + w.branch());
        boolean hasChanges = (status != null && !status.isBlank()) || (diff != null && !diff.isBlank());
        if (!hasChanges) {
            String err = gitErr(w.repo(), "worktree", "remove", "--force", w.path().toString());
            gitErr(w.repo(), "branch", "-D", w.branch());
            return new Finish(err == null, false, w.branch(), "", err == null ? "无变更，已自动清理工作树与分支"
                    : "无变更但清理失败：" + err);
        }
        return new Finish(false, true, w.branch(), diff == null ? status : diff,
                "有变更，已保留工作树与分支 " + w.branch() + "。合并是用户的决定，Agent 不自动 merge。");
    }

    /** 只读冲突预判，不改工作区、不解决冲突。 */
    public String predictConflicts(Worktree w) {
        String out = git(w.repo(), "merge-tree", w.baseRef(), w.branch());
        if (out == null) {
            return "merge-tree 不可用（git 版本较旧），无法预判冲突";
        }
        List<String> conflicts = new ArrayList<>();
        for (String line : out.split("\n")) {
            if (line.contains("CONFLICT") || line.startsWith("<<<<<<<")) {
                conflicts.add(line.trim());
            }
        }
        return conflicts.isEmpty() ? "预判无冲突（只读计算，未改工作区）"
                : "预判有冲突，交用户决定处置顺序：\n" + String.join("\n", conflicts);
    }

    public int count(Path repo) {
        String out = git(repo, "worktree", "list", "--porcelain");
        if (out == null) {
            return 0;
        }
        int n = 0;
        for (String line : out.split("\n")) {
            if (line.startsWith("worktree ")) {
                n++;
            }
        }
        return Math.max(0, n - 1);
    }

    public Map<String, Object> report(AgentSession s) {
        Map<String, Object> m = new LinkedHashMap<>();
        Path repo = s.workspace;
        m.put("count", count(repo));
        m.put("max", props.getMaxWorktrees());
        String list = git(repo, "worktree", "list");
        m.put("list", list == null ? "非 git 仓库" : list);
        long bytes = 0;
        Path root = (repo.getParent() == null ? repo : repo.getParent()).resolve(".codeagent-worktrees");
        if (Files.isDirectory(root)) {
            try (var st = Files.walk(root)) {
                for (Path p : st.filter(Files::isRegularFile).toList()) {
                    bytes += Files.size(p);
                }
            } catch (Exception ignored) {
                bytes = -1;
            }
        }
        m.put("bytes", bytes);
        m.put("dir", root.toString());
        m.put("note", "worktree 只隔离文件，不隔离端口/数据库/外部服务");
        return m;
    }

    private String git(Path cwd, String... args) {
        List<String> argv = new ArrayList<>(List.of("git", "-C", cwd.toString()));
        argv.addAll(List.of(args));
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.directory(cwd.toFile());
            pb.redirectErrorStream(false);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes());
            boolean ok = p.waitFor(30, TimeUnit.SECONDS);
            if (!ok) {
                p.destroyForcibly();
                return null;
            }
            return p.exitValue() == 0 ? out : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 返回 null 表示成功，否则返回 git 错误原文。 */
    private String gitErr(Path cwd, String... args) {
        List<String> argv = new ArrayList<>(List.of("git", "-C", cwd.toString()));
        argv.addAll(List.of(args));
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.directory(new File(cwd.toString()));
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes());
            String err = new String(p.getErrorStream().readAllBytes());
            boolean ok = p.waitFor(60, TimeUnit.SECONDS);
            if (!ok) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                return "git 超时： " + String.join(" ", args);
            }
            return p.exitValue() == 0 ? null : (err.isBlank() ? out : err).trim();
        } catch (Exception e) {
            return String.valueOf(e.getMessage());
        }
    }
}