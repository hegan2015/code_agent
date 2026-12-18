package com.codeagent.subagent;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.context.ResourceGuard;
import com.codeagent.error.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    private static final Logger log = LoggerFactory.getLogger(WorktreeManager.class);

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
        Path repo = s.root();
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
                    log.info("worktree create session={} branch={} path={} base={}", s.id, branch, path, baseRef);
                    return new Created(new Worktree(repo, path, branch, baseRef, baseline), null);
                }
                if (!err.contains("already exists") && !err.contains("is already used")) {
                    return new Created(null, ErrorCode.E_WORKTREE_CONFLICT + ": " + err);
                }
            }
            log.warn("worktree create fail session={} slug={} reason=branch conflict x5", s.id, slug);
            return new Created(null, ErrorCode.E_WORKTREE_CONFLICT + ": 分支名连续 5 次冲突，请换任务名或清理旧分支");
        } catch (Exception e) {
            log.warn("worktree create fail session={} slug={} reason={}", s.id, slug, e.toString());
            return new Created(null, "取仓库锁失败：" + e.getMessage());
        }
    }

    public record Finish(boolean removed, boolean hasChanges, String branch, String changedFiles, String note) {
    }

    // ---------- 顶层会话隔离：工作区本身为仓库根，每会话一棵工作树 ----------

    public Created createForSession(AgentSession s) {
        if (s.worktreePath != null) {
            return new Created(existingWorktree(s), null);
        }
        Path ws = s.workspace;
        String top = git(ws, "rev-parse", "--show-toplevel");
        if (top == null || top.isBlank()) {
            return new Created(null, "工作区不是 git 仓库。请先执行 git init 并提交一次基线，"
                    + "或取消「隔离」后在本机串行执行。");
        }
        Path repo;
        Path wsReal;
        try {
            repo = Path.of(top.trim()).toRealPath();
            wsReal = ws.toRealPath();
        } catch (Exception e) {
            return new Created(null, "解析工作区路径失败：" + e.getMessage());
        }
        if (!repo.equals(wsReal)) {
            return new Created(null, "隔离要求工作区本身是仓库根目录（当前仓库根为 " + repo
                    + "）。请在「工作区」面板对所选目录执行 git init 后再启用。");
        }
        if (count(repo) >= props.getMaxWorktrees()) {
            return new Created(null, "工作树数已达上限 " + props.getMaxWorktrees()
                    + "，请先清理无变更工作树或改串行执行。");
        }
        String dirty = git(repo, "status", "--porcelain");
        if (dirty == null) {
            return new Created(null, "读取 git 状态失败，无法确认干净基线");
        }
        if (!dirty.isBlank()) {
            return new Created(null, "工作区有未提交改动，隔离会话要求干净基线。"
                    + "请先提交或暂存后再启用：\n" + firstLines(dirty, 10));
        }
        String baseRef = git(repo, "rev-parse", "HEAD");
        if (baseRef == null || baseRef.isBlank()) {
            return new Created(null, "仓库无 HEAD（空仓库），请先提交一次基线。");
        }
        baseRef = baseRef.trim();
        Path root = Path.of(props.getHome(), "worktrees", hash12(repo));
        ResourceGuard.DiskCheck disk = guard.precheckWorktree(repo, root);
        if (!disk.ok()) {
            return new Created(null, ErrorCode.E_DISK_QUOTA_EXCEEDED + ": " + disk.reason());
        }
        Path lockFile = repo.resolve(".git/codeagent.lock");
        try {
            Files.createDirectories(lockFile.getParent());
            Files.createDirectories(root);
        } catch (Exception e) {
            return new Created(null, "准备工作树目录失败：" + e.getMessage());
        }
        String sid = s.id.replaceAll("[^A-Za-z0-9_-]", "-");
        try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = ch.lock()) {
            for (int n = 1; n <= 5; n++) {
                String branch = n == 1 ? "agent/" + sid : "agent/" + sid + "-" + n;
                Path path = root.resolve(sid + (n == 1 ? "" : "-" + n));
                String err = gitErr(repo, "worktree", "add", "-b", branch, path.toString(), baseRef);
                if (err == null) {
                    s.worktreeRepo = repo;
                    s.worktreePath = path;
                    s.worktreeBranch = branch;
                    s.worktreeBase = baseRef;
                    return new Created(new Worktree(repo, path, branch, baseRef, ""), null);
                }
                if (!err.contains("already exists") && !err.contains("is already used")) {
                    return new Created(null, ErrorCode.E_WORKTREE_CONFLICT + ": " + err);
                }
            }
            return new Created(null, ErrorCode.E_WORKTREE_CONFLICT + ": 分支名连续 5 次冲突，请稍后重试");
        } catch (Exception e) {
            return new Created(null, "取仓库锁失败：" + e.getMessage());
        }
    }

    /** 合并会话工作树到主工作区：自动提交工作树、敏感文件拦截、冲突中止不留半合并。 */
    public Map<String, Object> mergeSession(AgentSession s, String commitMessage) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (s.worktreePath == null) {
            return fail(out, "当前会话未启用隔离，没有可合并的工作树");
        }
        Worktree w = existingWorktree(s);
        if (!Files.isDirectory(w.path())) {
            return fail(out, "工作树目录不存在（可能已被清理）：" + w.path());
        }
        String status = git(w.path(), "status", "--porcelain");
        if (status == null) {
            return fail(out, "读取工作树状态失败");
        }
        List<String> changed = changedNames(status);
        List<String> sensitive = changed.stream().filter(WorktreeManager::isSensitive).toList();
        if (!sensitive.isEmpty()) {
            out.put("sensitive", sensitive);
            return fail(out, "工作树含敏感文件，已阻止合并：" + String.join(", ", sensitive)
                    + "。请删除或加入 .gitignore 后再合并。");
        }
        String msg = commitMessage == null || commitMessage.isBlank()
                ? "codeagent: 会话 " + s.id + " 变更" : commitMessage.trim();
        String addErr = gitErr(w.path(), "add", "-A");
        if (addErr != null) {
            return fail(out, "暂存工作树改动失败：" + addErr);
        }
        String commitErr = gitErr(w.path(), "-c", "user.name=CodeAgent", "-c", "user.email=codeagent@local",
                "commit", "-m", msg);
        if (commitErr != null && !commitErr.contains("nothing to commit")) {
            return fail(out, "自动提交失败：" + commitErr);
        }
        String ahead = git(w.repo(), "rev-list", "--count", w.baseRef() + ".." + w.branch());
        if (ahead == null || ahead.trim().equals("0")) {
            return fail(out, "工作树没有新提交，无需合并");
        }
        String mainStatus = git(w.repo(), "status", "--porcelain");
        if (mainStatus == null) {
            return fail(out, "读取主工作区状态失败");
        }
        if (!mainStatus.isBlank()) {
            return fail(out, "主工作区有未提交改动，请先处理再合并（隔离改动仍保留在工作树，不会丢）。");
        }
        Path mergeLock = w.repo().resolve(".git/codeagent-merge.lock");
        try (FileChannel ch = FileChannel.open(mergeLock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = ch.lock()) {
            String err = gitErr(w.repo(), "-c", "user.name=CodeAgent", "-c", "user.email=codeagent@local",
                    "merge", "--no-ff", w.branch(), "-m", msg);
            if (err != null) {
                String u = git(w.repo(), "diff", "--name-only", "--diff-filter=U");
                List<String> conflicts = u == null ? List.of() : u.lines().filter(l -> !l.isBlank()).toList();
                gitErr(w.repo(), "merge", "--abort");
                out.put("conflicts", conflicts);
                return fail(out, "合并冲突，已中止（未留下半合并状态）。请先解决，冲突文件："
                        + (conflicts.isEmpty() ? "未知" : String.join(", ", conflicts)));
            }
            String sha = git(w.repo(), "rev-parse", "HEAD");
            out.put("ok", true);
            out.put("commit", sha == null ? null : sha.trim());
            out.put("branch", w.branch());
            out.put("files", changed);
            out.put("message", "已合并到主工作区（合并提交）。工作树与分支保留，可继续在该会话工作或丢弃。");
            return out;
        } catch (Exception e) {
            return fail(out, "合并锁失败：" + e.getMessage());
        }
    }

    /** 丢弃会话工作树与分支；有未提交改动或未合并提交时必须 force。 */
    public Map<String, Object> discardSession(AgentSession s, boolean force) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (s.worktreePath == null) {
            return fail(out, "当前会话未启用隔离");
        }
        Worktree w = existingWorktree(s);
        String status = git(w.path(), "status", "--porcelain");
        boolean dirty = status != null && !status.isBlank();
        String ahead = git(w.repo(), "rev-list", "--count", w.baseRef() + ".." + w.branch());
        boolean unmerged = ahead != null && !ahead.trim().equals("0");
        out.put("dirty", dirty);
        out.put("unmerged", unmerged);
        if ((dirty || unmerged) && !force) {
            return fail(out, "工作树有" + (dirty ? "未提交改动" : "未合并提交")
                    + "，确认丢弃请二次确认（force=true，丢弃后不可恢复）");
        }
        if (Files.isDirectory(w.path())) {
            String err = gitErr(w.repo(), "worktree", "remove", "--force", w.path().toString());
            if (err != null) {
                return fail(out, "移除工作树失败：" + err);
            }
        }
        gitErr(w.repo(), "branch", "-D", w.branch());
        s.worktreePath = null;
        s.worktreeRepo = null;
        s.worktreeBranch = null;
        s.worktreeBase = null;
        out.put("ok", true);
        out.put("removed", true);
        out.put("message", "工作树与分支已丢弃");
        return out;
    }

    /** 会话归档：无改动清理工作树；有改动保留（绝不删用户数据、绝不自动合并）。 */
    public Finish finishSession(AgentSession s) {
        if (s.worktreePath == null) {
            return new Finish(false, false, null, null, "未启用隔离");
        }
        Worktree w = existingWorktree(s);
        String status = git(w.path(), "status", "--porcelain");
        String diff = git(w.repo(), "diff", "--name-status", w.baseRef() + ".." + w.branch());
        boolean hasChanges = (status != null && !status.isBlank()) || (diff != null && !diff.isBlank());
        if (hasChanges) {
            return new Finish(false, true, w.branch(), diff == null ? status : diff,
                    "有改动，已保留工作树与分支 " + w.branch() + "。合并不自动执行。");
        }
        if (Files.isDirectory(w.path())) {
            gitErr(w.repo(), "worktree", "remove", "--force", w.path().toString());
        }
        gitErr(w.repo(), "branch", "-D", w.branch());
        s.worktreePath = null;
        s.worktreeRepo = null;
        s.worktreeBranch = null;
        s.worktreeBase = null;
        return new Finish(true, false, w.branch(), "", "无改动，已清理工作树与分支");
    }

    public record SessionRepoProbe(boolean repoRoot, boolean clean, String dirty, String message) {
    }

    /** 工作区可隔离性探针：只读，不改动任何文件。 */
    public SessionRepoProbe probe(Path ws) {
        String top = git(ws, "rev-parse", "--show-toplevel");
        if (top == null || top.isBlank()) {
            return new SessionRepoProbe(false, false, "", "不是 git 仓库，可一键初始化基线");
        }
        boolean root;
        try {
            root = Path.of(top.trim()).toRealPath().equals(ws.toRealPath());
        } catch (Exception e) {
            root = false;
        }
        if (!root) {
            return new SessionRepoProbe(false, false, "", "位于外层仓库 " + top.trim() + " 内，隔离需要独立目录");
        }
        String status = git(ws, "status", "--porcelain");
        boolean clean = status != null && status.isBlank();
        return new SessionRepoProbe(true, clean, clean ? "" : firstLines(status == null ? "" : status, 20),
                clean ? "可作为隔离基线" : "有未提交改动，需先提交后再启用隔离");
    }

    public Map<String, Object> sessionInfo(AgentSession s) {
        Map<String, Object> m = new LinkedHashMap<>();
        boolean enabled = s.worktreePath != null;
        m.put("enabled", enabled);
        if (!enabled) {
            return m;
        }
        Worktree w = existingWorktree(s);
        m.put("repo", w.repo().toString());
        m.put("path", w.path().toString());
        m.put("branch", w.branch());
        m.put("base", w.baseRef());
        m.put("exists", Files.isDirectory(w.path()));
        String status = git(w.path(), "status", "--porcelain");
        m.put("dirty", status != null && !status.isBlank());
        m.put("changed", status == null ? List.of() : changedNames(status));
        String ahead = git(w.repo(), "rev-list", "--count", w.baseRef() + ".." + w.branch());
        m.put("unmerged_commits", ahead == null ? null : Integer.parseInt(ahead.trim()));
        m.put("note", "工作树只隔离文件，不隔离端口/数据库/外部服务；合并需干净的主工作区。");
        return m;
    }

    /** 为工作区建立 git 基线：写 .gitignore（含嵌入仓库）、提交初始版本。 */
    public Map<String, Object> initRepo(Path ws) {
        Map<String, Object> out = new LinkedHashMap<>();
        String top = git(ws, "rev-parse", "--show-toplevel");
        Path wsReal;
        try {
            wsReal = ws.toRealPath();
        } catch (Exception e) {
            return fail(out, "目录不存在：" + e.getMessage());
        }
        if (top != null && !top.isBlank()) {
            try {
                if (Path.of(top.trim()).toRealPath().equals(wsReal)) {
                    out.put("ok", true);
                    out.put("already", true);
                    out.put("message", "已是 git 仓库，无需初始化");
                    return out;
                }
            } catch (Exception ignored) {
            }
            return fail(out, "该目录位于外层仓库（" + top.trim() + "）内，无法独立初始化。请选择独立目录作为工作区。");
        }
        String err = gitErr(ws, "init", "-q");
        if (err != null) {
            return fail(out, "git init 失败：" + err);
        }
        List<String> entries = new ArrayList<>();
        entries.add(".codeagent/");
        entries.add("*.log");
        entries.add(".DS_Store");
        try (var st = Files.list(ws)) {
            for (Path child : st.filter(Files::isDirectory).toList()) {
                if (Files.exists(child.resolve(".git"))) {
                    entries.add(child.getFileName() + "/");
                }
            }
        } catch (Exception ignored) {
        }
        Path ignore = ws.resolve(".gitignore");
        try {
            StringBuilder sb = new StringBuilder();
            if (Files.exists(ignore)) {
                sb.append(Files.readString(ignore));
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') {
                    sb.append('\n');
                }
            }
            String existing = sb.toString();
            List<String> added = new ArrayList<>();
            for (String e : entries) {
                boolean present = existing.lines().map(String::trim).anyMatch(e::equals);
                if (!present) {
                    sb.append(e).append('\n');
                    added.add(e);
                }
            }
            Files.writeString(ignore, sb.toString());
            out.put("gitignore_added", added);
        } catch (Exception e) {
            return fail(out, "写 .gitignore 失败：" + e.getMessage());
        }
        String addErr = gitErr(ws, "add", "-A");
        if (addErr != null) {
            return fail(out, "暂存失败：" + addErr);
        }
        String commitErr = gitErr(ws, "-c", "user.name=CodeAgent", "-c", "user.email=codeagent@local",
                "commit", "--allow-empty", "-m", "codeagent: 初始化工作区基线");
        if (commitErr != null) {
            return fail(out, "基线提交失败：" + commitErr);
        }
        String sha = git(ws, "rev-parse", "HEAD");
        out.put("ok", true);
        out.put("already", false);
        out.put("commit", sha == null ? null : sha.trim());
        out.put("gitignore", entries);
        out.put("message", "已初始化并提交基线，可启用会话隔离");
        return out;
    }

    private Worktree existingWorktree(AgentSession s) {
        return new Worktree(s.worktreeRepo, s.worktreePath, s.worktreeBranch, s.worktreeBase, "");
    }

    private static List<String> changedNames(String status) {
        List<String> names = new ArrayList<>();
        for (String line : status.split("\n")) {
            if (line.length() < 4) {
                continue;
            }
            String p = line.substring(3).trim();
            int arrow = p.lastIndexOf(" -> ");
            if (arrow >= 0) {
                p = p.substring(arrow + 4);
            }
            if (p.startsWith("\"") && p.endsWith("\"") && p.length() >= 2) {
                p = p.substring(1, p.length() - 1);
            }
            if (!p.isBlank()) {
                names.add(p);
            }
        }
        return names;
    }

    static boolean isSensitive(String path) {
        String base = Path.of(path).getFileName().toString().toLowerCase();
        return base.equals(".env") || base.startsWith(".env.")
                || base.equals(".npmrc") || base.equals(".netrc")
                || base.endsWith(".key") || base.endsWith(".pem") || base.endsWith(".p12")
                || base.endsWith(".pfx") || base.endsWith(".jks")
                || base.equals("id_rsa") || base.equals("id_ed25519")
                || base.equals("id_dsa") || base.equals("id_ecdsa")
                || base.contains("credential");
    }

    private static String hash12(Path repo) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(repo.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(repo.toString().hashCode());
        }
    }

    private static String firstLines(String text, int n) {
        return text.lines().limit(n).reduce((a, b) -> a + "\n" + b).orElse("");
    }

    private static Map<String, Object> fail(Map<String, Object> out, String message) {
        out.put("ok", false);
        out.put("message", message);
        return out;
    }

    /** 无变更自动清理；有变更保留分支交用户决定，绝不自动 merge。 */
    public Finish finish(Worktree w) {
        String status = git(w.path(), "status", "--porcelain");
        String diff = git(w.repo(), "diff", "--name-status", w.baseRef() + ".." + w.branch());
        boolean hasChanges = (status != null && !status.isBlank()) || (diff != null && !diff.isBlank());
        if (!hasChanges) {
            String err = gitErr(w.repo(), "worktree", "remove", "--force", w.path().toString());
            gitErr(w.repo(), "branch", "-D", w.branch());
            if (err != null) {
                log.warn("worktree finish cleanup fail branch={} path={} err={}", w.branch(), w.path(), err);
            } else {
                log.info("worktree finish branch={} result=cleanup(no changes)", w.branch());
            }
            return new Finish(err == null, false, w.branch(), "", err == null ? "无变更，已自动清理工作树与分支"
                    : "无变更但清理失败：" + err);
        }
        log.info("worktree finish branch={} result=kept(dirty) path={}", w.branch(), w.path());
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
        Path repo = s.root();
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