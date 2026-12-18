package com.codeagent.checkpoint;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.tool.ToolContext;
import com.codeagent.util.Json;
import java.nio.file.LinkOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * 写前快照：每次文件写入前把原内容存到 <home>/checkpoints/<session>/r<全局轮>/。
 * 回退 = 从目标轮起按逆序恢复，重复执行幂等（快照不删）。
 */
@Component
public class CheckpointService {

    private static final Logger log = LoggerFactory.getLogger(CheckpointService.class);

    private static final long MAX_SNAPSHOT_BYTES = 2_000_000L;
    private static final List<String> PATH_KEYS = List.of("path", "file_path", "notebook_path");
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-]{1,80}");

    private final Path root;
    private final AtomicLong seq = new AtomicLong();

    public CheckpointService(AppProps props) {
        this.root = Path.of(props.getHome(), "checkpoints").toAbsolutePath().normalize();
    }

    /** 返回快照所属的全局轮次；无需或无法快照时返回 null。 */
    public Integer capture(ToolContext ctx, Map<String, Object> args, int round) {
        return capturePath(ctx, firstPath(args), round);
    }

    /** 多文件工具（如 RenameSymbol）逐文件快照用。 */
    public Integer capturePath(ToolContext ctx, String raw, int round) {
        if (raw == null || ctx == null) {
            return null;
        }
        Path target = ctx.resolve(raw).toAbsolutePath().normalize();
        if (!ctx.insideWorkspace(target)) {
            return null;
        }
        String rel = ctx.workspaceRoot.toAbsolutePath().normalize().relativize(target).toString();
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("path", rel.replace('\\', '/'));
        snap.put("round", round);
        snap.put("created_at", System.currentTimeMillis());
        try {
            if (Files.isRegularFile(target)) {
                long size = Files.size(target);
                if (size > MAX_SNAPSHOT_BYTES) {
                    snap.put("existed", true);
                    snap.put("skipped", "文件超过 2MB，未快照");
                    snap.put("bytes", size);
                } else {
                    byte[] bytes = Files.readAllBytes(target);
                    snap.put("existed", true);
                    snap.put("bytes", bytes.length);
                    snap.put("content_b64", Base64.getEncoder().encodeToString(bytes));
                }
            } else {
                snap.put("existed", false);
            }
            Path dir = sessionDir(ctx.sessionId()).resolve("r" + round);
            Files.createDirectories(dir);
            String name = String.format("%019d-%06d.json", System.nanoTime(), seq.incrementAndGet());
            Files.writeString(dir.resolve(name), Json.write(snap), StandardCharsets.UTF_8);
            log.debug("checkpoint capture session={} round={} path={} existed={} skipped={}",
                    ctx.sessionId(), round, snap.get("path"), snap.get("existed"), snap.get("skipped") != null);
            return round;
        } catch (Exception e) {
            log.warn("checkpoint capture fail session={} round={} path={} msg={}",
                    ctx.sessionId(), round, rel, e.getMessage());
            return null;
        }
    }

    public List<Map<String, Object>> list(String sessionId) {
        Path base = sessionDir(sessionId);
        List<Map<String, Object>> out = new ArrayList<>();
        if (!Files.isDirectory(base)) {
            return out;
        }
        try (var rounds = Files.list(base)) {
            rounds.filter(Files::isDirectory).sorted().forEach(dir -> {
                int round = roundOf(dir.getFileName().toString());
                if (round < 0) {
                    return;
                }
                List<Map<String, Object>> files = new ArrayList<>();
                long createdAt = 0;
                try (var st = Files.list(dir)) {
                    for (Path f : st.filter(p -> p.toString().endsWith(".json")).sorted().toList()) {
                        Map<String, Object> rec = Json.readMap(Files.readString(f));
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("path", rec.get("path"));
                        row.put("existed", rec.get("existed"));
                        row.put("skipped", rec.get("skipped"));
                        files.add(row);
                        createdAt = Math.max(createdAt, rec.get("created_at") instanceof Number n ? n.longValue() : 0);
                    }
                } catch (Exception e) {
                    log.warn("checkpoint list dir fail session={} round={} msg={}", sessionId, round, e.getMessage());
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("round", round);
                m.put("created_at", createdAt);
                m.put("files", files);
                out.add(m);
            });
        } catch (Exception e) {
            log.warn("checkpoint list fail session={} msg={}", sessionId, e.getMessage());
        }
        out.sort(Comparator.comparingInt(m -> (int) m.get("round")));
        return out;
    }

    /** 读某一轮某个文件的写前快照内容，供客户端「回退前先看差异」。 */
    public Map<String, Object> content(String sessionId, int round, String relPath) {
        if (round < 1) {
            throw new IllegalArgumentException("轮次必须大于 0");
        }
        String want = relPath == null ? "" : relPath.trim().replace('\\', '/');
        if (want.isEmpty()) {
            throw new IllegalArgumentException("缺少 path 参数");
        }
        Path dir = sessionDir(sessionId).resolve("r" + round);
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("没有第 " + round + " 轮的快照");
        }
        try (var st = Files.list(dir)) {
            for (Path f : st.filter(p -> p.toString().endsWith(".json")).sorted().toList()) {
                Map<String, Object> rec = Json.readMap(Files.readString(f));
                if (!want.equals(String.valueOf(rec.get("path")))) {
                    continue;
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("path", rec.get("path"));
                out.put("round", round);
                out.put("existed", rec.get("existed"));
                out.put("bytes", rec.get("bytes"));
                out.put("skipped", rec.get("skipped"));
                Object b64 = rec.get("content_b64");
                out.put("content", b64 instanceof String str
                        ? new String(Base64.getDecoder().decode(str), StandardCharsets.UTF_8) : null);
                return out;
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("读取快照失败：" + e.getMessage());
        }
        throw new IllegalArgumentException("第 " + round + " 轮没有该文件的快照：" + want);
    }

    /** 回退到 fromRound 之前的文件状态：恢复所有 >= fromRound 的快照（轮次与文件均逆序）。 */
    public Map<String, Object> revert(AgentSession s, int fromRound) {
        Path base = sessionDir(s.id);
        Path workspace = s.root().toAbsolutePath().normalize();
        List<Map<String, Object>> restored = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        List<Integer> rounds = new ArrayList<>();
        if (Files.isDirectory(base)) {
            TreeMap<Integer, Path> matched = new TreeMap<>(Comparator.reverseOrder());
            try (var dirs = Files.list(base)) {
                dirs.filter(Files::isDirectory).forEach(d -> {
                    int r = roundOf(d.getFileName().toString());
                    if (r >= fromRound) {
                        matched.put(r, d);
                    }
                });
            } catch (Exception e) {
                errors.add("读取快照目录失败：" + e.getMessage());
            }
            for (Map.Entry<Integer, Path> e : matched.entrySet()) {
                rounds.add(e.getKey());
                List<Path> files;
                try (var st = Files.list(e.getValue())) {
                    files = st.filter(p -> p.toString().endsWith(".json"))
                            .sorted(Comparator.reverseOrder()).toList();
                } catch (Exception ex) {
                    errors.add("读取轮次 r" + e.getKey() + " 失败：" + ex.getMessage());
                    continue;
                }
                for (Path f : files) {
                    try {
                        Map<String, Object> rec = Json.readMap(Files.readString(f));
                        String rel = String.valueOf(rec.get("path"));
                        Path target = workspace.resolve(rel).normalize();
                        if (!target.startsWith(workspace) || target.equals(workspace)) {
                            errors.add("快照路径越界已跳过：" + rel);
                            continue;
                        }
                        if (!insideRealWorkspace(workspace, target)) {
                            errors.add("快照路径经符号链接越界已跳过：" + rel);
                            continue;
                        }
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("path", rel);
                        row.put("round", e.getKey());
                        if (rec.get("skipped") != null) {
                            row.put("action", "skipped");
                            row.put("reason", rec.get("skipped"));
                            skipped.add(row);
                            continue;
                        }
                        if (Boolean.TRUE.equals(rec.get("existed"))) {
                            byte[] bytes = Base64.getDecoder().decode(String.valueOf(rec.get("content_b64")));
                            if (target.getParent() != null) {
                                Files.createDirectories(target.getParent());
                            }
                            Files.write(target, bytes);
                            row.put("action", "restored");
                        } else {
                            boolean deleted = Files.deleteIfExists(target);
                            row.put("action", deleted ? "removed" : "unchanged");
                        }
                        restored.add(row);
                    } catch (Exception ex) {
                        errors.add("恢复失败 " + f.getFileName() + "：" + ex.getMessage());
                    }
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("session_id", s.id);
        out.put("from_round", fromRound);
        out.put("rounds", rounds);
        out.put("restored", restored);
        out.put("skipped", skipped);
        out.put("errors", errors);
        if (errors.isEmpty()) {
            log.info("checkpoint revert session={} from_round={} rounds={} restored={} skipped={}",
                    s.id, fromRound, rounds, restored.size(), skipped.size());
        } else {
            log.warn("checkpoint revert partial session={} from_round={} rounds={} restored={} skipped={} "
                    + "errors={} first={}",
                    s.id, fromRound, rounds, restored.size(), skipped.size(), errors.size(), errors.get(0));
        }
        return out;
    }

    Path sessionDir(String sessionId) {
        String id = sessionId == null ? "" : sessionId;
        if (!SAFE_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("非法会话 id：" + sessionId);
        }
        return root.resolve(id);
    }

    /** 词法越界之外再按真实路径校验：最近已存在祖先（含目标本身）解析符号链接后必须仍在工作区内。 */
    private boolean insideRealWorkspace(Path workspace, Path target) {
        try {
            Path probe = target;
            while (probe != null && !Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
                probe = probe.getParent();
            }
            if (probe == null || !Files.exists(probe)) {
                return false;
            }
            return probe.toRealPath().startsWith(workspace.toRealPath());
        } catch (Exception e) {
            return false;
        }
    }

    private int roundOf(String name) {
        if (name == null || !name.startsWith("r")) {
            return -1;
        }
        try {
            return Integer.parseInt(name.substring(1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private String firstPath(Map<String, Object> args) {
        for (String key : PATH_KEYS) {
            Object v = args.get(key);
            if (v instanceof String s && !s.isBlank()) {
                return s;
            }
        }
        return null;
    }
}
