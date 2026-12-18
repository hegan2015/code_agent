package com.codeagent.context;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 磁盘配额与墙钟时长闸（§4.8 / §4.9）。
 * 不用删除来解决告警：先报数，交用户决定（红线 18）。
 */
@Component
public class ResourceGuard {

    private static final Logger log = LoggerFactory.getLogger(ResourceGuard.class);

    private final AppProps props;

    public ResourceGuard(AppProps props) {
        this.props = props;
    }

    public record DiskCheck(boolean ok, long required, long usable, String reason) {
    }

    /** worktree 创建前置检查：可用空间须 ≥ 工作副本估算 × 1.2。共享 .git 对象库不计入。 */
    public DiskCheck precheckWorktree(Path repo, Path target) {
        long size = workingCopySize(repo);
        long required = (long) (size * 1.2);
        long usable = usable(target);
        if (usable < required) {
            return new DiskCheck(false, required, usable,
                    "磁盘不足：需要约 " + required + " 字节（工作副本 " + size + " × 1.2），可用 " + usable
                            + " 字节。建议改串行执行或清理空间后重试。");
        }
        return new DiskCheck(true, required, usable, null);
    }

    public long workingCopySize(Path repo) {
        long[] total = {0};
        try {
            Files.walkFileTree(repo, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                    String n = dir.getFileName() == null ? "" : dir.getFileName().toString();
                    return n.equals(".git") || n.equals("node_modules") || n.equals("target")
                            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes a) {
                    total[0] += a.size();
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception e) {
            log.debug("disk estimate fail dir={} msg={}", repo, e.getMessage());
            // 估算失败按已知大小返回，宁可低估也不误拒
        }
        return total[0];
    }

    public long usable(Path p) {
        try {
            Path dir = Files.isDirectory(p) ? p : (p.getParent() == null ? Path.of(".") : p.getParent());
            while (!Files.exists(dir) && dir.getParent() != null) {
                dir = dir.getParent();
            }
            return Files.getFileStore(dir).getUsableSpace();
        } catch (Exception e) {
            log.debug("disk usable fail path={} msg={}", p, e.getMessage());
            return -1;
        }
    }

    public Map<String, Object> diskReport(AgentSession s) {
        Map<String, Object> m = new LinkedHashMap<>();
        Path sessions = Path.of(props.getHome(), "sessions");
        Path exports = s.workspace.resolve(".codeagent/exports");
        m.put("workspace_usable_bytes", usable(s.workspace));
        m.put("session_dir", sessions.toString());
        m.put("session_files", countFiles(sessions));
        m.put("session_file_max_bytes", props.getSessionFileMaxBytes());
        m.put("session_retention", props.getSessionRetentionDays() + " 天 或 最近 "
                + props.getSessionRetentionCount() + " 个");
        m.put("exports_dir", exports.toString());
        m.put("export_files", countFiles(exports));
        m.put("export_retention", props.getExportRetentionDays() + " 天 或 最近 " + props.getExportRetentionCount() + " 个");
        m.put("worktree_max", props.getMaxWorktrees());
        m.put("cleanup_policy", "只清自己产生的；memory/todos/用户未提交改动永不清理；告警先报数不自动删");
        return m;
    }

    private int countFiles(Path dir) {
        try (var st = Files.walk(dir)) {
            return (int) st.filter(Files::isRegularFile).count();
        } catch (Exception e) {
            log.debug("count files fail dir={} msg={}", dir, e.getMessage());
            return 0;
        }
    }

    /** 到期清单：只列自己产生的，不执行删除。 */
    public List<Map<String, Object>> expiredExports(Path exportsDir) {
        List<Map<String, Object>> out = new ArrayList<>();
        try (var st = Files.list(exportsDir)) {
            List<Path> files = st.filter(Files::isRegularFile)
                    .sorted((a, b) -> Long.compare(b.toFile().lastModified(), a.toFile().lastModified()))
                    .toList();
            long cutoff = System.currentTimeMillis() - props.getExportRetentionDays() * 86_400_000L;
            for (int i = 0; i < files.size(); i++) {
                Path f = files.get(i);
                boolean expired = i >= props.getExportRetentionCount() || f.toFile().lastModified() < cutoff;
                if (expired) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("path", f.toString());
                    m.put("bytes", Files.size(f));
                    m.put("basis", i >= props.getExportRetentionCount() ? "超出最近 N 个" : "超过保留天数");
                    out.add(m);
                }
            }
        } catch (Exception e) {
            log.debug("expired exports scan fail dir={} msg={}", exportsDir, e.getMessage());
            // 目录不存在视为无过期项
        }
        return out;
    }

    /** 会话轨迹保留：按工作区分组，30 天或最近 N 个，先到先清。只列出，不删。归档区不在扫描范围。 */
    public List<Map<String, Object>> expiredSessions(Path sessionsDir) {
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, List<Path>> byWorkspace = new LinkedHashMap<>();
        List<Path> roots = new ArrayList<>();
        roots.add(sessionsDir);
        Path pRoot = sessionsDir.resolve("p");
        try (var st = Files.list(pRoot)) {
            st.filter(Files::isDirectory).forEach(roots::add);
        } catch (Exception e) {
            log.debug("expired sessions project dir scan fail dir={} msg={}", pRoot, e.getMessage());
            // 无项目目录时只扫 legacy 顶层
        }
        for (Path root : roots) {
            try (var st = Files.list(root)) {
                st.filter(p -> p.toString().endsWith(".jsonl")).forEach(p -> {
                    byWorkspace.computeIfAbsent(workspaceOf(p), k -> new ArrayList<>()).add(p);
                });
            } catch (Exception e) {
                log.debug("expired sessions scan fail dir={} msg={}", root, e.getMessage());
                // 目录不存在跳过
            }
        }
        long cutoff = System.currentTimeMillis() - props.getSessionRetentionDays() * 86_400_000L;
        for (List<Path> group : byWorkspace.values()) {
            group.sort((a, b) -> Long.compare(b.toFile().lastModified(), a.toFile().lastModified()));
            for (int i = 0; i < group.size(); i++) {
                Path f = group.get(i);
                boolean overCount = i >= props.getSessionRetentionCount();
                if (!overCount && f.toFile().lastModified() >= cutoff) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("path", f.toString());
                try {
                    m.put("bytes", Files.size(f));
                } catch (Exception e) {
                    log.debug("session size read fail file={} msg={}", f, e.getMessage());
                    m.put("bytes", 0);
                }
                m.put("basis", overCount ? "超出每工作区最近 N 个" : "超过保留天数");
                out.add(m);
            }
        }
        return out;
    }

    private String workspaceOf(Path trajectory) {
        try (var lines = Files.lines(trajectory)) {
            return lines.limit(5)
                    .filter(l -> l.contains("\"session_start\""))
                    .map(l -> {
                        int i = l.indexOf("\"workspace\":\"");
                        if (i < 0) {
                            return "";
                        }
                        int from = i + "\"workspace\":\"".length();
                        int to = l.indexOf('"', from);
                        return to < 0 ? "" : l.substring(from, to);
                    })
                    .filter(s -> !s.isEmpty())
                    .findFirst().orElse("");
        } catch (Exception e) {
            log.debug("workspace of trajectory fail file={} msg={}", trajectory, e.getMessage());
            return "";
        }
    }

    /** 执行清理。只接受 expired* 列出的路径；memory / todos / 技能 / 命令不在其中。 */
    public Map<String, Object> clean(List<Map<String, Object>> items) {
        List<Map<String, Object>> deleted = new ArrayList<>();
        List<Map<String, Object>> failed = new ArrayList<>();
        long freed = 0;
        for (Map<String, Object> it : items) {
            Path p = Path.of(String.valueOf(it.get("path")));
            try {
                long bytes = Files.size(p);
                Files.delete(p);
                freed += bytes;
                deleted.add(Map.of("path", p.toString(), "bytes", bytes, "basis", it.get("basis")));
            } catch (Exception e) {
                log.debug("clean file fail path={} msg={}", p, e.getMessage());
                failed.add(Map.of("path", p.toString(), "error", String.valueOf(e.getMessage())));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", deleted);
        out.put("failed", failed);
        out.put("freed_bytes", freed);
        return out;
    }

    public enum TimeVerdict {OK, SOFT, HARD}

    public TimeVerdict checkActiveTime(AgentSession s) {
        long active = s.activeMillis();
        long hard = s.activeHardMs > 0 ? s.activeHardMs : props.getActiveHardMs();
        long soft = s.activeSoftMs > 0 ? s.activeSoftMs : props.getActiveSoftMs();
        if (hard > 0 && active >= hard) {
            return TimeVerdict.HARD;
        }
        if (soft > 0 && active >= soft) {
            return TimeVerdict.SOFT;
        }
        return TimeVerdict.OK;
    }

    public Map<String, Object> timeReport(AgentSession s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("active_ms", s.activeMillis());
        m.put("elapsed_ms", s.elapsedMillis());
        m.put("active_soft_ms", s.activeSoftMs > 0 ? s.activeSoftMs : props.getActiveSoftMs());
        m.put("active_hard_ms", s.activeHardMs > 0 ? s.activeHardMs : props.getActiveHardMs());
        m.put("basis", "活跃时长只计 RUNNING，排除审批等待与 IDLE");
        return m;
    }
}