package com.codeagent.memory;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 分层记忆（详细设计 §5）。用户级 + 项目级，项目级优先。
 * 注入的是索引与正文，陈旧内容必须标注而不是当作事实。
 */
@Component
public class MemoryService {

    private final AppProps props;

    public MemoryService(AppProps props) {
        this.props = props;
    }

    public Path userDir() {
        return Path.of(props.getHome(), "memory");
    }

    public Path projectDir(AgentSession s) {
        return s.workspace.resolve(".codeagent/memory");
    }

    /** 注入总量上限：总览 + 固定召回正文的硬保险。 */
    private static final int MAX_INJECTED_CHARS = 8_000;
    /** 每层索引注入上限。 */
    private static final int INDEX_CAP = 2_500;
    /** 固定召回（type=user 的偏好/规范）正文直注：这类记忆每轮都生效，不该等检索。 */
    private static final int FIXED_BODY_CAP = 800;
    private static final int FIXED_TOTAL_CAP = 2_000;

    /**
     * 两段式注入（Qoder memory 式）：每轮只注入索引总览 + 固定召回正文，
     * 其余条目正文由模型用 MemorySearch 按主题取——全量拼接既烧窗口又稀释注意力。
     */
    public String inject(AgentSession s) {
        StringBuilder sb = new StringBuilder();
        appendOverview(sb, "用户级", userDir());
        appendOverview(sb, "项目级", projectDir(s));
        if (sb.isEmpty()) {
            return "";
        }
        String body = sb.toString();
        if (body.length() > MAX_INJECTED_CHARS) {
            body = body.substring(0, MAX_INJECTED_CHARS) + "\n[总览已达上限，后续条目省略]\n";
        }
        return "[跨会话记忆·总览]\n" + body
                + "\n以上多为索引（标题+摘要）；需要正文用 MemorySearch（query=主题词）按需取，或 ReadFile 读原文件。\n"
                + "记忆是历史快照，可能已过期：据此行动前须核实现状；与当前观察冲突时以现状为准。\n";
    }

    private void appendOverview(StringBuilder sb, String label, Path dir) {
        Path index = dir.resolve("MEMORY.md");
        if (!Files.exists(index)) {
            return;
        }
        try {
            String text = readCached(index);
            sb.append("## ").append(label).append("（").append(dir).append("）\n");
            sb.append(text.length() > INDEX_CAP ? text.substring(0, INDEX_CAP) + "\n[索引已截断]" : text)
                    .append('\n');
            int fixedChars = 0;
            for (String link : linkedTopics(text)) {
                Path topic = dir.resolve(link);
                if (!Files.exists(topic) || fixedChars >= FIXED_TOTAL_CAP) {
                    continue;
                }
                String body = readCached(topic);
                if (!"user".equals(frontmatterType(body))) {
                    continue;
                }
                String clipped = body.length() > FIXED_BODY_CAP
                        ? body.substring(0, FIXED_BODY_CAP) + "\n[已截断]" : body;
                sb.append("### [固定召回] ").append(link).append('\n').append(clipped).append('\n');
                fixedChars += clipped.length();
            }
        } catch (Exception e) {
            sb.append("[记忆读取失败：").append(dir).append(" ").append(e.getMessage()).append("]\n");
        }
    }

    private static String frontmatterType(String body) {
        if (!body.startsWith("---")) {
            return "";
        }
        int end = body.indexOf("\n---", 3);
        if (end < 0) {
            return "";
        }
        for (String line : body.substring(0, end).split("\n")) {
            if (line.startsWith("type:")) {
                return line.substring(5).strip();
            }
        }
        return "";
    }

    /** 按主题检索记忆正文：两层目录全扫，标题命中加权，返回相关度最高的前 max 条全文。 */
    public String search(AgentSession s, String query, int max) {
        java.util.Set<String> tokens = new java.util.LinkedHashSet<>();
        for (String t : query.toLowerCase(java.util.Locale.ROOT).split("[^\\p{L}\\p{N}_]+")) {
            if (t.length() >= 2) {
                tokens.add(t);
            }
        }
        if (tokens.isEmpty()) {
            return "[MemorySearch] query 太短，给不出主题词。";
        }
        record Scored(String scope, Path file, String title, String body, int hits) {
        }
        List<Scored> scored = new ArrayList<>();
        for (Path dir : List.of(userDir(), projectDir(s))) {
            String scope = dir.equals(userDir()) ? "user" : "project";
            try (var st = Files.list(dir)) {
                for (Path p : st.filter(x -> x.toString().endsWith(".md")
                        && !x.getFileName().toString().equals("MEMORY.md")).toList()) {
                    String body = readCached(p);
                    String name = p.getFileName().toString();
                    int hits = 0;
                    for (String t : tokens) {
                        if (name.toLowerCase(java.util.Locale.ROOT).contains(t)) {
                            hits += 2;
                        }
                        if (body.toLowerCase(java.util.Locale.ROOT).contains(t)) {
                            hits++;
                        }
                    }
                    if (hits > 0) {
                        scored.add(new Scored(scope, p, name, body, hits));
                    }
                }
            } catch (Exception ignored) {
                // 目录不存在视为该层无记忆
            }
        }
        if (scored.isEmpty()) {
            return "[MemorySearch] 无命中 query=" + query + "。可换主题词，或 ReadFile 直接读记忆目录。";
        }
        scored.sort((a, b) -> Integer.compare(b.hits(), a.hits()));
        StringBuilder sb = new StringBuilder("[MemorySearch] query=").append(query)
                .append(" 命中 ").append(scored.size()).append(" 条，显示前 ")
                .append(Math.min(max, scored.size())).append(" 条（历史快照，用前核实现状）\n");
        for (int i = 0; i < Math.min(max, scored.size()); i++) {
            Scored e = scored.get(i);
            String body = e.body().length() > 2000 ? e.body().substring(0, 2000) + "\n[已截断]" : e.body();
            sb.append("\n## [").append(e.scope()).append("] ").append(e.title()).append('\n')
                    .append(body).append('\n');
        }
        return sb.toString();
    }

    private record CachedText(long mtime, long size, String text) {
    }

    /** 记忆文件按 mtime+size 缓存：系统提示每轮/每 5s 快照都会读这些文件。 */
    private static final Map<String, CachedText> TEXT_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    private static String readCached(Path p) throws java.io.IOException {
        long mtime = Files.getLastModifiedTime(p).toMillis();
        long size = Files.size(p);
        String key = p.toAbsolutePath().normalize().toString();
        CachedText c = TEXT_CACHE.get(key);
        if (c != null && c.mtime() == mtime && c.size() == size) {
            return c.text();
        }
        String text = Files.readString(p);
        TEXT_CACHE.put(key, new CachedText(mtime, size, text));
        return text;
    }

    private List<String> linkedTopics(String index) {
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\]\\(([^)]+\\.md)\\)").matcher(index);
        while (m.find()) {
            String link = m.group(1);
            if (!link.contains("..") && !link.startsWith("/")) {
                out.add(link);
            }
        }
        return out;
    }

    /** 写入记忆：条目文件按标题 slug 幂等覆盖（同标题重复写入不新增条目），索引行按 slug 去重追加。 */
    public String remember(AgentSession s, String scope, String type, String title, String body) throws Exception {
        if (Boolean.TRUE.equals(s.extra.get("readonly_memory"))) {
            throw new IllegalStateException("子会话/团队成员记忆只读：请把结论写进回执，由主会话决定是否落记忆");
        }
        Path dir = "user".equals(scope) ? userDir() : projectDir(s);
        Files.createDirectories(dir);
        String slug = title.replaceAll("[^\\w\\u4e00-\\u9fa5-]+", "-").toLowerCase(java.util.Locale.ROOT);
        if (slug.isBlank()) {
            slug = "entry-" + System.currentTimeMillis();
        }
        Path file = dir.resolve(slug + ".md");
        String content = "---\nname: " + slug + "\ntype: " + type + "\nwritten_at: "
                + java.time.LocalDate.now() + "\n---\n\n" + body + "\n";
        Files.writeString(file, content);
        TEXT_CACHE.remove(file.toAbsolutePath().normalize().toString());
        Path index = dir.resolve("MEMORY.md");
        String line = "- [" + title + "](" + slug + ".md) — " + firstLine(body) + "\n";
        if (!Files.exists(index)) {
            Files.writeString(index, "# Memory Index\n\n" + line);
        } else {
            String existing = Files.readString(index);
            if (!existing.contains("(" + slug + ".md)")) {
                Files.writeString(index, existing + (existing.endsWith("\n") ? "" : "\n") + line);
            }
        }
        TEXT_CACHE.remove(index.toAbsolutePath().normalize().toString());
        return file.toString();
    }

    private String firstLine(String s) {
        int i = s.indexOf('\n');
        String line = i < 0 ? s : s.substring(0, i);
        return line.length() > 100 ? line.substring(0, 100) + "…" : line;
    }

    public List<Map<String, Object>> list(AgentSession s) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Path dir : List.of(userDir(), projectDir(s))) {
            try (var st = Files.list(dir)) {
                st.filter(p -> p.toString().endsWith(".md")).forEach(p -> out.add(Map.of(
                        "scope", dir.equals(userDir()) ? "user" : "project",
                        "file", p.toString())));
            } catch (Exception ignored) {
                // 目录不存在视为该层无记忆
            }
        }
        return out;
    }

    // ===== 治理面（Web / 诊断面板）：列出、读取、编辑、新建、删除 =====

    public Path projectDir(Path workspace) {
        return workspace.toAbsolutePath().normalize().resolve(".codeagent/memory");
    }

    /** 记忆条目：body 为去掉 frontmatter 的正文，便于编辑后原样写回。 */
    public record Entry(String scope, String name, String title, String type, String writtenAt,
                        long size, long mtime, String body) {
        public Map<String, Object> toMap(boolean withBody) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("scope", scope);
            m.put("name", name);
            m.put("title", title);
            m.put("type", type);
            m.put("written_at", writtenAt);
            m.put("size", size);
            m.put("mtime", mtime);
            if (withBody) {
                m.put("body", body);
            }
            return m;
        }
    }

    /** 文件名（不含 .md）校验：禁止路径穿越与索引文件本身。 */
    public static String normalizeName(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("记忆名不能为空");
        }
        String n = raw.strip();
        if (n.endsWith(".md")) {
            n = n.substring(0, n.length() - 3);
        }
        if (n.isBlank() || n.length() > 80 || n.equals("MEMORY") || n.equalsIgnoreCase("memory")
                || n.contains("/") || n.contains("\\") || n.contains("..")
                || !n.matches("[\\w\\u4e00-\\u9fa5.-]+")) {
            throw new IllegalArgumentException("非法记忆文件名：" + raw);
        }
        return n;
    }

    private Path dirOf(Path workspace, String scope) {
        if ("user".equals(scope)) {
            return userDir();
        }
        if ("project".equals(scope)) {
            return projectDir(workspace);
        }
        throw new IllegalArgumentException("scope 仅支持 user / project");
    }

    public List<Entry> entries(Path workspace, String scopeFilter) {
        List<Entry> out = new ArrayList<>();
        if (scopeFilter == null || scopeFilter.isBlank() || "user".equals(scopeFilter)) {
            out.addAll(entriesIn("user", userDir()));
        }
        if (scopeFilter == null || scopeFilter.isBlank() || "project".equals(scopeFilter)) {
            out.addAll(entriesIn("project", projectDir(workspace)));
        }
        out.sort((a, b) -> Long.compare(b.mtime(), a.mtime()));
        return out;
    }

    private List<Entry> entriesIn(String scope, Path dir) {
        List<Entry> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        Map<String, String> titles = indexTitles(dir);
        try (var st = Files.list(dir)) {
            for (Path p : st.filter(x -> x.toString().endsWith(".md")
                    && !x.getFileName().toString().equals("MEMORY.md")).toList()) {
                try {
                    String name = p.getFileName().toString();
                    String slug = name.substring(0, name.length() - 3);
                    String raw = readCached(p);
                    String body = stripFrontmatter(raw);
                    String title = titles.get(name);
                    if (title == null || title.isBlank()) {
                        title = firstLine(body);
                    }
                    out.add(new Entry(scope, slug, title, frontmatterField(raw, "type"),
                            frontmatterField(raw, "written_at"), Files.size(p),
                            Files.getLastModifiedTime(p).toMillis(), body));
                } catch (Exception ignored) {
                    // 单个文件读失败不影响其它条目
                }
            }
        } catch (Exception ignored) {
            // 目录不存在视为该层无记忆
        }
        return out;
    }

    public Entry read(Path workspace, String scope, String name) {
        String slug = normalizeName(name);
        Path file = dirOf(workspace, scope).resolve(slug + ".md");
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("记忆不存在：" + scope + "/" + slug);
        }
        try {
            String raw = readCached(file);
            String title = indexTitles(file.getParent()).get(slug + ".md");
            String body = stripFrontmatter(raw);
            if (title == null || title.isBlank()) {
                title = firstLine(body);
            }
            return new Entry(scope, slug, title, frontmatterField(raw, "type"),
                    frontmatterField(raw, "written_at"), Files.size(file),
                    Files.getLastModifiedTime(file).toMillis(), body);
        } catch (Exception e) {
            throw new IllegalArgumentException("读取记忆失败：" + e.getMessage());
        }
    }

    /** 新建（name 为空时按标题生成且自动去重）或更新记忆，并同步 MEMORY.md 索引。 */
    public Entry write(Path workspace, String scope, String name, String title, String type, String body)
            throws Exception {
        Path dir = dirOf(workspace, scope);
        Files.createDirectories(dir);
        String slug;
        boolean creating = name == null || name.isBlank();
        if (creating) {
            String base = slugify(title == null ? "" : title);
            if (base.isBlank()) {
                base = "entry-" + System.currentTimeMillis();
            }
            slug = base;
            for (int i = 2; Files.exists(dir.resolve(slug + ".md")); i++) {
                slug = base + "-" + i;
            }
        } else {
            slug = normalizeName(name);
        }
        Path file = dir.resolve(slug + ".md");
        boolean exists = Files.exists(file);
        String oldRaw = exists ? Files.readString(file) : "";
        String writtenAt = frontmatterField(oldRaw, "written_at");
        if (writtenAt.isBlank()) {
            writtenAt = java.time.LocalDate.now().toString();
        }
        String finalType = type == null || type.isBlank() ? frontmatterField(oldRaw, "type") : type.strip();
        if (finalType.isBlank()) {
            finalType = "note";
        }
        String content = "---\nname: " + slug + "\ntype: " + finalType + "\nwritten_at: " + writtenAt
                + (exists ? "\nupdated_at: " + java.time.LocalDate.now() : "")
                + "\n---\n\n" + (body == null ? "" : body.strip()) + "\n";
        Files.writeString(file, content);
        TEXT_CACHE.remove(file.toAbsolutePath().normalize().toString());
        String finalTitle;
        if (title == null || title.isBlank()) {
            String existingTitle = indexTitles(dir).get(slug + ".md");
            finalTitle = existingTitle != null && !existingTitle.isBlank()
                    ? existingTitle : firstLine(body == null ? "" : body);
        } else {
            finalTitle = title.strip();
        }
        upsertIndex(dir, slug, finalTitle, firstLine(body == null ? "" : body));
        return read(workspace, scope, slug);
    }

    /** 删除记忆文件并移除索引行；文件不存在返回 false。 */
    public boolean delete(Path workspace, String scope, String name) throws Exception {
        Path dir = dirOf(workspace, scope);
        String slug = normalizeName(name);
        Path file = dir.resolve(slug + ".md");
        if (!Files.exists(file)) {
            return false;
        }
        Files.delete(file);
        TEXT_CACHE.remove(file.toAbsolutePath().normalize().toString());
        removeIndexLine(dir, slug);
        return true;
    }

    private static String slugify(String title) {
        return title.strip().replaceAll("[^\\w\\u4e00-\\u9fa5-]+", "-")
                .toLowerCase(java.util.Locale.ROOT).replaceAll("-+", "-")
                .replaceAll("^-|-$", "");
    }

    private static String stripFrontmatter(String raw) {
        if (raw == null) {
            return "";
        }
        if (!raw.startsWith("---")) {
            return raw.strip();
        }
        int end = raw.indexOf("\n---", 3);
        if (end < 0) {
            return raw.strip();
        }
        int bodyStart = raw.indexOf('\n', end + 1);
        return (bodyStart < 0 ? "" : raw.substring(bodyStart + 1)).strip();
    }

    private static String frontmatterField(String raw, String key) {
        if (raw == null || !raw.startsWith("---")) {
            return "";
        }
        int end = raw.indexOf("\n---", 3);
        if (end < 0) {
            return "";
        }
        for (String line : raw.substring(0, end).split("\n")) {
            if (line.startsWith(key + ":")) {
                return line.substring(key.length() + 1).strip();
            }
        }
        return "";
    }

    private Map<String, String> indexTitles(Path dir) {
        Map<String, String> out = new java.util.HashMap<>();
        Path index = dir.resolve("MEMORY.md");
        if (!Files.isRegularFile(index)) {
            return out;
        }
        try {
            var m = java.util.regex.Pattern.compile("(?m)^- \\[(.*?)]\\(([^)]+\\.md)\\)").matcher(readCached(index));
            while (m.find()) {
                out.put(m.group(2), m.group(1));
            }
        } catch (Exception ignored) {
            // 索引读失败时用正文首行兜底
        }
        return out;
    }

    private void upsertIndex(Path dir, String slug, String title, String summary) throws Exception {
        Path index = dir.resolve("MEMORY.md");
        String line = "- [" + title + "](" + slug + ".md) — " + summary + "\n";
        String existing = Files.isRegularFile(index) ? Files.readString(index)
                : "# Memory Index\n\n";
        java.util.regex.Pattern same = java.util.regex.Pattern.compile(
                "(?m)^- \\[.*?]\\((?:" + java.util.regex.Pattern.quote(slug) + "\\.md)\\).*(?:\\R|$)");
        if (same.matcher(existing).find()) {
            existing = same.matcher(existing).replaceFirst(java.util.regex.Matcher.quoteReplacement(line));
        } else {
            existing = existing + (existing.endsWith("\n") ? "" : "\n") + line;
        }
        Files.writeString(index, existing);
        TEXT_CACHE.remove(index.toAbsolutePath().normalize().toString());
    }

    private void removeIndexLine(Path dir, String slug) throws Exception {
        Path index = dir.resolve("MEMORY.md");
        if (!Files.isRegularFile(index)) {
            return;
        }
        String existing = Files.readString(index);
        java.util.regex.Pattern same = java.util.regex.Pattern.compile(
                "(?m)^- \\[.*?]\\((?:" + java.util.regex.Pattern.quote(slug) + "\\.md)\\).*(?:\\R|$)");
        String updated = same.matcher(existing).replaceAll("");
        if (!updated.equals(existing)) {
            Files.writeString(index, updated);
            TEXT_CACHE.remove(index.toAbsolutePath().normalize().toString());
        }
    }
}