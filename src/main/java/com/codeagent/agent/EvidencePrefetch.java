package com.codeagent.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 预取增强：多查询构造、结果去重、焦点文件片段兜底。 */
public final class EvidencePrefetch {

    private static final int MAX_QUERY_CHARS = 240;
    private static final int MAX_MERGED_CHARS = 4_000;
    private static final int MAX_SNIPPET_CHARS = 1_200;

    private EvidencePrefetch() {
    }

    /** 主查询=用户原话；有会话焦点文件时追加第二条带文件名/路径的查询（覆盖「它/这个文件」式追问）。 */
    public static List<String> queries(AgentSession s, String userText) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        String primary = clip((userText == null ? "" : userText).strip(), MAX_QUERY_CHARS);
        if (!primary.isEmpty()) {
            out.add(primary);
        }
        List<String> focus = focusSnapshot(s);
        if (!focus.isEmpty()) {
            StringBuilder extra = new StringBuilder(primary);
            Set<String> names = new LinkedHashSet<>();
            for (String f : focus) {
                String normalized = f.replace('\\', '/');
                names.add(normalized);
                int slash = normalized.lastIndexOf('/');
                if (slash >= 0 && slash + 1 < normalized.length()) {
                    names.add(normalized.substring(slash + 1));
                }
            }
            String joined = String.join(" ", names);
            if (!primary.contains(joined.split(" ")[0])) {
                extra.append(extra.isEmpty() ? "" : " ").append(joined);
            } else if (extra.isEmpty()) {
                extra.append(joined);
            }
            String q = clip(extra.toString().strip(), MAX_QUERY_CHARS);
            if (!q.isEmpty() && !q.equals(primary)) {
                out.add(q);
            }
        }
        List<String> list = new ArrayList<>(out);
        return list.size() > 2 ? List.copyOf(list.subList(0, 2)) : List.copyOf(list);
    }

    /** 合并多次检索输出：按行去重（忽略首尾空白），限制总长度。 */
    public static String mergeSearchBodies(List<String> bodies) {
        if (bodies == null || bodies.isEmpty()) {
            return "";
        }
        LinkedHashSet<String> lines = new LinkedHashSet<>();
        StringBuilder sb = new StringBuilder();
        for (String body : bodies) {
            if (body == null || body.isBlank()) {
                continue;
            }
            for (String line : body.split("\\R")) {
                String l = line.stripTrailing();
                if (l.isBlank() || !lines.add(l.strip())) {
                    continue;
                }
                int need = l.length() + 1;
                if (sb.length() + need > MAX_MERGED_CHARS) {
                    sb.append("…（预取结果已按预算截断）");
                    return sb.toString();
                }
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(l);
            }
        }
        return sb.toString();
    }

    /** 语义检索无命中时，从会话焦点文件摘取首段作为轻量证据，避免指代追问完全无上下文。 */
    public static String focusSnippets(Path root, List<String> focusFiles) {
        if (root == null || focusFiles == null || focusFiles.isEmpty()) {
            return "";
        }
        Path base = root.toAbsolutePath().normalize();
        StringBuilder sb = new StringBuilder();
        int files = 0;
        for (int i = focusFiles.size() - 1; i >= 0 && files < 2; i--) {
            String raw = focusFiles.get(i);
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String rel = raw.replace('\\', '/');
            if (rel.startsWith("/") || rel.contains("..")) {
                continue;
            }
            Path p = base.resolve(rel).normalize();
            if (!p.startsWith(base) || !Files.isRegularFile(p)) {
                continue;
            }
            try {
                StringBuilder snippet = new StringBuilder();
                int lines = 0;
                for (String line : Files.readAllLines(p)) {
                    if (lines >= 12 || snippet.length() >= 700) {
                        break;
                    }
                    snippet.append(line).append('\n');
                    lines++;
                }
                if (snippet.length() == 0) {
                    continue;
                }
                String body = snippet.toString().stripTrailing();
                if (body.length() > 700) {
                    body = body.substring(0, 700) + "\n…（已截断）";
                }
                sb.append("[焦点文件 ").append(rel).append("]\n").append(body).append('\n');
                files++;
            } catch (IOException ignored) {
                // 单个焦点文件不可读不影响其余证据
            }
            if (sb.length() > MAX_SNIPPET_CHARS) {
                break;
            }
        }
        String out = sb.toString().stripTrailing();
        return out.length() > MAX_SNIPPET_CHARS ? out.substring(0, MAX_SNIPPET_CHARS) + "\n…（已截断）" : out;
    }

    private static List<String> focusSnapshot(AgentSession s) {
        if (s == null || s.focusFiles == null) {
            return List.of();
        }
        synchronized (s.focusFiles) {
            return List.copyOf(s.focusFiles);
        }
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String oneLine = s.replaceAll("\\s+", " ").strip();
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max);
    }
}
