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

    /** 注入总量上限：分层各自有单文件上限，但索引里链接很多条目时会叠加失控。 */
    private static final int MAX_INJECTED_CHARS = 8_000;

    public String inject(AgentSession s) {
        StringBuilder sb = new StringBuilder();
        appendLayer(sb, "用户级", userDir());
        appendLayer(sb, "项目级", projectDir(s));
        if (sb.isEmpty()) {
            return "";
        }
        String body = sb.toString();
        if (body.length() > MAX_INJECTED_CHARS) {
            body = body.substring(0, MAX_INJECTED_CHARS)
                    + "\n[记忆注入已达上限 " + MAX_INJECTED_CHARS + " 字符，后续条目省略：需要时用 ReadFile 读原文件]\n";
        }
        return "[跨会话记忆]\n" + body
                + "记忆是历史快照，可能已过期：据此行动前须核实现状；与当前观察冲突时以现状为准。\n";
    }

    private void appendLayer(StringBuilder sb, String label, Path dir) {
        Path index = dir.resolve("MEMORY.md");
        if (!Files.exists(index)) {
            return;
        }
        try {
            String text = readCached(index);
            sb.append("## ").append(label).append("（").append(dir).append("）\n");
            sb.append(text.length() > 4000 ? text.substring(0, 4000) + "\n[索引已截断]" : text).append('\n');
            for (String link : linkedTopics(text)) {
                Path topic = dir.resolve(link);
                if (Files.exists(topic)) {
                    String body = readCached(topic);
                    sb.append("### ").append(link).append('\n')
                            .append(body.length() > 3000 ? body.substring(0, 3000) + "\n[已截断]" : body)
                            .append('\n');
                }
            }
        } catch (Exception e) {
            sb.append("[记忆读取失败：").append(dir).append(" ").append(e.getMessage()).append("]\n");
        }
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

    /** 写入记忆：只追加条目文件 + 索引行，不覆盖既有内容。 */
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
}