package com.codeagent.distill;

import com.codeagent.agent.AgentSession;
import com.codeagent.util.Json;
import java.nio.file.StandardCopyOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 会话蒸馏：把「工具报错 → 随后同目标重试成功」沉淀成工作区级修复经验，
 * 下个回合按用户文本相关度注入不超过 3 条。只做确定性归纳，不调模型。
 * 存储：&lt;工作区&gt;/.codeagent/distilled/&lt;workspaceHash&gt;.jsonl
 */
@Component
public class DistillStore {

    private static final Logger log = LoggerFactory.getLogger(DistillStore.class);
    private static final int MAX_ENTRIES = 200;
    private static final int MAX_HINTS = 3;

    /** 单次工具调用观察样本；由 AgentLoop 在回合内收集后整体交给我们。 */
    public record Observed(String tool, Map<String, Object> args, boolean ok, String text) {
    }

    private static final Set<String> STOPWORDS = Set.of(
            "the", "and", "for", "with", "this", "that", "from", "into", "not", "are", "was",
            "的", "了", "把", "在", "和", "与", "或", "是", "有", "个", "这", "那", "就", "也", "都",
            "请", "帮我", "一下", "文件", "代码", "问题", "错误", "失败", "修改", "改成", "实现");

    /** 回合结束后调用：从本轮工具序列中提取 失败→同目标成功 的修复对，返回新增/更新条数。 */
    public int observe(AgentSession s, List<Observed> log) {
        if (s == null || log == null || log.isEmpty()) {
            return 0;
        }
        Map<String, Map<String, Object>> entries = load(s.workspace);
        if (entries == null) {
            return 0;
        }
        Map<String, Observed> lastFailure = new LinkedHashMap<>();
        int touched = 0;
        boolean changed = false;
        for (Observed o : log) {
            String key = o.tool() + "::" + target(o);
            if (!o.ok()) {
                if (o.text() != null && !o.text().isBlank()) {
                    lastFailure.put(key, o);
                }
                continue;
            }
            Observed fail = lastFailure.remove(key);
            if (fail == null) {
                continue;
            }
            String error = clip(oneLine(fail.text()), 220);
            String fix = clip(fixOf(o), 220);
            if (error.isBlank() || fix.isBlank()) {
                continue;
            }
            String dedupe = o.tool() + "|" + clip(signature(error), 160);
            String pairSig = clip(signature(error), 160) + ">" + clip(signature(fix), 160);
            Map<String, Object> e = entries.get(dedupe);
            List<String> seen = seenPairs(e);
            if (e != null && seen.contains(pairSig)) {
                // 同一修复对已沉淀：重复观察（压缩前/轮末各一次）不再计数
                continue;
            }
            changed = true;
            if (e == null) {
                e = new LinkedHashMap<>();
                e.put("tool", o.tool());
                e.put("count", 0);
                entries.put(dedupe, e);
                touched++;
                seen = seenPairs(e);
            }
            seen.add(pairSig);
            if (seen.size() > 50) {
                seen = new ArrayList<>(seen.subList(seen.size() - 50, seen.size()));
            }
            e.put("seen", seen);
            e.put("count", num(e.get("count")) + 1);
            e.put("last_seen", System.currentTimeMillis());
            e.put("error", error);
            e.put("fix", fix);
        }
        if (changed) {
            save(s.workspace, entries);
        }
        return touched;
    }

    /** 按用户文本挑最多 3 条相关经验；无足够相关度返回空串（宁缺毋滥）。 */
    @SuppressWarnings("unchecked")
    public String hints(Path workspace, String userText) {
        if (userText == null || userText.isBlank()) {
            return "";
        }
        Set<String> tokens = tokens(userText);
        if (tokens.isEmpty()) {
            return "";
        }
        Map<String, Map<String, Object>> entries = load(workspace);
        if (entries == null || entries.isEmpty()) {
            return "";
        }
        List<Map<String, Object>> scored = new ArrayList<>();
        for (Map<String, Object> e : entries.values()) {
            String hay = (e.get("tool") + " " + e.get("error") + " " + e.get("fix")).toLowerCase(Locale.ROOT);
            int hits = 0;
            for (String t : tokens) {
                if (hay.contains(t)) {
                    hits++;
                }
            }
            if (hits >= 2) {
                Map<String, Object> copy = new LinkedHashMap<>(e);
                copy.put("_hits", hits);
                scored.add(copy);
            }
        }
        if (scored.isEmpty()) {
            return "";
        }
        scored.sort(Comparator
                .comparingInt((Map<String, Object> e) -> (int) e.get("_hits")).reversed()
                .thenComparing(Comparator.comparingLong(
                        (Map<String, Object> e) -> num(e.get("last_seen"))).reversed()));
        StringBuilder sb = new StringBuilder(
                "[蒸馏经验（本工作区以前的修复模式，相关度前 " + Math.min(MAX_HINTS, scored.size())
                        + " 条；仅供参考，先核实现状再用）]\n");
        for (int i = 0; i < Math.min(MAX_HINTS, scored.size()); i++) {
            Map<String, Object> e = scored.get(i);
            sb.append("- ").append(e.get("tool")).append("：错误「").append(clip(String.valueOf(e.get("error")), 120))
                    .append("」→ 修复「").append(clip(String.valueOf(e.get("fix")), 120)).append("」")
                    .append("（历史命中 ").append(num(e.get("count"))).append(" 次）\n");
        }
        return sb.toString();
    }

    Path file(Path workspace) {
        String hash = workspaceHash(workspace);
        return workspace.toAbsolutePath().normalize().resolve(".codeagent/distilled/" + hash + ".jsonl");
    }

    static String workspaceHash(Path workspace) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(workspace.toAbsolutePath().normalize().toString().getBytes());
            return HexFormat.of().formatHex(d).substring(0, 12);
        } catch (Exception e) {
            return "unknown";
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> load(Path workspace) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        Path f = file(workspace);
        if (!Files.isRegularFile(f)) {
            return out;
        }
        try {
            for (String line : Files.readAllLines(f)) {
                if (line.isBlank()) {
                    continue;
                }
                Map<String, Object> e = Json.readMap(line);
                Object tool = e.get("tool");
                Object error = e.get("error");
                if (tool == null || error == null) {
                    continue;
                }
                out.put(tool + "|" + clip(signature(String.valueOf(error)), 160), e);
            }
        } catch (Exception e) {
            log.warn("distill load fail workspace={} msg={}", workspace, e.getMessage());
            return null;
        }
        return out;
    }

    private void save(Path workspace, Map<String, Map<String, Object>> entries) {
        try {
            List<Map<String, Object>> all = new ArrayList<>(entries.values());
            if (all.size() > MAX_ENTRIES) {
                all.sort(Comparator.comparingLong(e -> num(e.get("last_seen"))));
                all = new ArrayList<>(all.subList(all.size() - MAX_ENTRIES, all.size()));
            }
            Path f = file(workspace);
            Files.createDirectories(f.getParent());
            StringBuilder sb = new StringBuilder();
            for (Map<String, Object> e : all) {
                Map<String, Object> clean = new LinkedHashMap<>(e);
                clean.remove("_hits");
                sb.append(Json.write(clean)).append('\n');
            }
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.writeString(tmp, sb.toString());
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            log.warn("distill save fail workspace={} msg={}", workspace, e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> seenPairs(Map<String, Object> e) {
        if (e != null && e.get("seen") instanceof List<?> l) {
            return new ArrayList<>((List<String>) l);
        }
        return new ArrayList<>();
    }

    private static String target(Observed o) {
        Map<String, Object> args = o.args() == null ? Map.of() : o.args();
        for (String k : List.of("path", "file_path", "notebook_path")) {
            Object v = args.get(k);
            if (v instanceof String str && !str.isBlank()) {
                return str;
            }
        }
        Object cmd = args.get("command");
        if (cmd instanceof String str && !str.isBlank()) {
            int sp = str.trim().indexOf(' ');
            return sp < 0 ? str.trim() : str.trim().substring(0, sp);
        }
        Object q = args.get("query");
        return q == null ? "" : String.valueOf(q);
    }

    private static String fixOf(Observed o) {
        String first = oneLine(o.text());
        Map<String, Object> args = o.args() == null ? Map.of() : o.args();
        if ("Bash".equals(o.tool()) && args.get("command") instanceof String cmd) {
            return "改用 `" + clip(cmd.strip(), 100) + "` 成功：" + clip(first, 100);
        }
        Object path = args.get("path");
        if (path instanceof String p) {
            return "对 " + p + " 调整后成功：" + clip(first, 120);
        }
        return o.tool() + " 调整参数后成功：" + clip(first, 140);
    }

    private static Set<String> tokens(String text) {
        Set<String> out = new LinkedHashSet<>();
        for (String t : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}_]+")) {
            if (t.length() >= 2 && !STOPWORDS.contains(t)) {
                out.add(t);
            }
        }
        return out;
    }

    private static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    private static String signature(String error) {
        return oneLine(error).replaceAll("[0-9]+", "N");
    }

    private static String clip(String s, int max) {
        assert s != null;
        String t = s.strip();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    private static int num(Object o) {
        return o instanceof Number n ? n.intValue()
                : parseIntOrDefault(o);
    }

    private static int parseIntOrDefault(Object o) {
        try {
            return o == null ? 0 : Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
