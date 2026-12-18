package com.codeagent.subagent;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.context.ResourceGuard;
import com.codeagent.permission.PermissionMode;
import java.util.ArrayList;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionWorktreeTest {

    @TempDir
    Path temp;

    private AppProps props;
    private WorktreeManager wm;
    private Path ws;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(hasGit(), "本机无 git，跳过");
        props = new AppProps();
        props.setHome(temp.resolve("home").toString());
        props.setWorkspace(temp.resolve("repo").toString());
        wm = new WorktreeManager(props, new ResourceGuard(props));
        ws = Files.createDirectories(temp.resolve("repo"));
        git(ws, "init", "-q");
        git(ws, "config", "user.email", "test@example.com");
        git(ws, "config", "user.name", "test");
        Files.writeString(ws.resolve("a.txt"), "1\n");
        git(ws, "add", "-A");
        git(ws, "commit", "-q", "-m", "init");
    }

    @Test
    void nonRepoWorkspaceIsRejectedWithActionableMessage() throws Exception {
        Path plain = Files.createDirectories(temp.resolve("plain"));
        AgentSession s = session("s_plain01");
        s.workspace = plain;
        WorktreeManager.Created c = wm.createForSession(s);
        assertNull(c.worktree());
        assertTrue(c.error().contains("git init"), "错误应给出初始化指引：" + c.error());
    }

    @Test
    void dirtyWorkspaceIsRejected() throws Exception {
        Files.writeString(ws.resolve("b.txt"), "dirty\n");
        AgentSession s = session("s_dirty01");
        WorktreeManager.Created c = wm.createForSession(s);
        assertNull(c.worktree());
        assertTrue(c.error().contains("未提交"), "脏工作区必须拒绝且说明原因：" + c.error());
    }

    @Test
    void worktreeIsolatesWritesAndMergeBringsThemBack() throws Exception {
        AgentSession s = session("s_iso0001");
        WorktreeManager.Created c = wm.createForSession(s);
        assertNull(c.error());
        attach(s, c.worktree());
        assertTrue(Files.isDirectory(s.root()));
        assertEquals(c.worktree().path(), s.root());

        Files.writeString(s.root().resolve("feature.txt"), "made in worktree\n");
        assertFalse(Files.exists(ws.resolve("feature.txt")), "隔离写入不得出现在主工作区");

        Map<String, Object> m = wm.mergeSession(s, "codeagent: 会话 s_iso0001 变更");
        assertEquals(true, m.get("ok"), "干净主工作区上合并应成功：" + m);
        assertTrue(Files.exists(ws.resolve("feature.txt")), "合并后主工作区应拿到工作树文件");
        assertEquals("", git(ws, "status", "--porcelain").trim(), "合并后主工作区应保持干净");
    }

    @Test
    void mergeRefusesSensitiveFiles() throws Exception {
        AgentSession s = session("s_sens001");
        WorktreeManager.Created c = wm.createForSession(s);
        assertNull(c.error());
        attach(s, c.worktree());
        Files.writeString(s.root().resolve(".env"), "SECRET=1\n");

        Map<String, Object> m = wm.mergeSession(s, "codeagent: 会话 s_sens001 变更");
        assertEquals(false, m.get("ok"));
        assertTrue(String.valueOf(m.get("message")).contains("敏感"), "必须拦下敏感文件：" + m);
        assertFalse(Files.exists(ws.resolve(".env")), "敏感文件不得进入主工作区");
    }

    @Test
    void mergeConflictAbortsWithoutHalfMergedState() throws Exception {
        AgentSession s = session("s_conf001");
        WorktreeManager.Created c = wm.createForSession(s);
        assertNull(c.error());
        attach(s, c.worktree());
        Files.writeString(s.root().resolve("a.txt"), "worktree side\n");

        Files.writeString(ws.resolve("a.txt"), "main side\n");
        git(ws, "add", "-A");
        git(ws, "commit", "-q", "-m", "main side change");

        Map<String, Object> m = wm.mergeSession(s, "codeagent: 会话 s_conf001 变更");
        assertEquals(false, m.get("ok"));
        assertTrue(String.valueOf(m.get("conflicts")).contains("a.txt"), "应返回冲突文件清单：" + m);
        assertFalse(git(ws, "rev-parse", "-q", "--verify", "MERGE_HEAD").trim().length() > 0,
                "冲突后不得残留半合并状态");
        assertEquals("", git(ws, "status", "--porcelain").trim(), "中止后主工作区应干净");
    }

    @Test
    void discardRequiresForceWhenDirtyOrAhead() throws Exception {
        AgentSession s = session("s_disc001");
        WorktreeManager.Created c = wm.createForSession(s);
        assertNull(c.error());
        attach(s, c.worktree());
        Files.writeString(s.root().resolve("x.txt"), "uncommitted\n");

        Map<String, Object> no = wm.discardSession(s, false);
        assertEquals(false, no.get("ok"), "有未提交改动时丢弃必须二次确认");
        assertTrue(Files.isDirectory(c.worktree().path()));

        Map<String, Object> yes = wm.discardSession(s, true);
        assertEquals(true, yes.get("ok"), "确认后应可丢弃：" + yes);
        assertFalse(Files.exists(c.worktree().path()));
        assertFalse(git(ws, "branch", "--list", c.worktree().branch()).contains(c.worktree().branch()));
    }

    @Test
    void finishRemovesCleanWorktreeAndKeepsDirty() throws Exception {
        AgentSession clean = session("s_fin0001");
        WorktreeManager.Created c1 = wm.createForSession(clean);
        assertNull(c1.error());
        attach(clean, c1.worktree());
        WorktreeManager.Finish f1 = wm.finishSession(clean);
        assertTrue(f1.removed(), "无改动会话归档时应清理工作树");
        assertFalse(Files.exists(c1.worktree().path()));

        AgentSession dirty = session("s_fin0002");
        WorktreeManager.Created c2 = wm.createForSession(dirty);
        assertNull(c2.error());
        attach(dirty, c2.worktree());
        Files.writeString(dirty.root().resolve("keep.txt"), "keep me\n");
        WorktreeManager.Finish f2 = wm.finishSession(dirty);
        assertFalse(f2.removed(), "有改动必须保留工作树，不能删用户数据");
        assertTrue(f2.hasChanges());
        assertTrue(Files.exists(c2.worktree().path().resolve("keep.txt")));
    }

    @Test
    void initRepoCreatesBaselineAndIgnoresEmbeddedRepos() throws Exception {
        Path fresh = Files.createDirectories(temp.resolve("fresh"));
        Files.writeString(fresh.resolve("readme.txt"), "hello\n");
        Path embedded = Files.createDirectories(fresh.resolve("inner"));
        git(embedded, "init", "-q");
        Files.writeString(embedded.resolve("i.txt"), "inner\n");

        Map<String, Object> r = wm.initRepo(fresh);
        assertEquals(true, r.get("ok"), "初始化应成功：" + r);
        assertTrue(Files.isDirectory(fresh.resolve(".git")));
        assertEquals("", git(fresh, "status", "--porcelain").trim(), "基线提交后应干净");
        String ignore = Files.readString(fresh.resolve(".gitignore"));
        assertTrue(ignore.contains("inner/"), "嵌入仓库应写入忽略，避免变成空目录：" + ignore);

        AgentSession s = session("s_fresh01");
        s.workspace = fresh;
        WorktreeManager.Created c = wm.createForSession(s);
        assertNull(c.error(), "初始化后隔离应可用：" + (c.error() == null ? "" : c.error()));
    }

    private AgentSession session(String id) {
        AgentSession s = new AgentSession(id, ws, "local-stub");
        s.mode = PermissionMode.AUTO;
        s.title = "测试会话";
        return s;
    }

    private void attach(AgentSession s, WorktreeManager.Worktree w) {
        s.worktreeRepo = w.repo();
        s.worktreePath = w.path();
        s.worktreeBranch = w.branch();
        s.worktreeBase = w.baseRef();
    }

    private boolean hasGit() {
        try {
            return git(temp, "--version").contains("git version");
        } catch (Exception e) {
            return false;
        }
    }

    private String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        int code = p.waitFor();
        if (code != 0 && !args[0].equals("rev-parse") && !args[0].equals("branch")
                && !args[0].equals("status")) {
            throw new IllegalStateException("git " + String.join(" ", args) + " 失败：" + out);
        }
        return out;
    }
}
