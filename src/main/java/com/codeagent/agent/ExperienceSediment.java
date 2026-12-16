package com.codeagent.agent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 长期经验沉淀：把本轮可复用的验证命令/失败归类压成短项目记忆，跨会话通过记忆索引继承。 */
public final class ExperienceSediment {

    private static final int MAX_FILES = 10;
    private static final int SUMMARY_CHARS = 200;
    private static final int HINT_CHARS = 300;

    private ExperienceSediment() {
    }

    public record Lesson(String title, String body) {
    }

    public static Lesson extract(String workspace, String verifiedCommand, List<String> changedFiles,
                                 String failCommand, String failKind, String failSummary, String failHint,
                                 boolean turnSuccess) {
        String ws = workspace == null ? "" : workspace.strip();
        List<String> files = normalizeFiles(changedFiles);
        String vc = clean(verifiedCommand, 240);
        if (!turnSuccess) {
            String fc = clean(failCommand, 240);
            String fk = clean(failKind, 40);
            if (!fc.isEmpty() && !fk.isEmpty()) {
                String summary = clean(failSummary, SUMMARY_CHARS);
                String hint = clean(failHint, HINT_CHARS);
                String key = fc + "|" + fk + "|" + summary;
                String title = "经验-验证失败-" + shortHash(key);
                StringBuilder body = new StringBuilder();
                body.append("- 失败命令：`").append(fc).append("`\n");
                body.append("- 根因归类：").append(fk).append('\n');
                if (!summary.isEmpty()) {
                    body.append("- 输出摘要：").append(summary).append('\n');
                }
                if (!hint.isEmpty()) {
                    body.append("- 排查提示：").append(hint).append('\n');
                }
                if (!ws.isEmpty()) {
                    body.append("- 工作区：").append(ws).append('\n');
                }
                if (!files.isEmpty()) {
                    body.append("- 本轮改动文件：").append(String.join("、", files)).append('\n');
                }
                body.append("- 结论：后续会话遇到同类失败先对照根因归类与提示，避免重复无效修法。\n");
                return new Lesson(title, body.toString());
            }
        }
        if (!vc.isEmpty() && (!files.isEmpty() || turnSuccess)) {
            String key = vc + "|" + String.join(",", files);
            String title = "经验-验证通过-" + shortHash(key);
            StringBuilder body = new StringBuilder();
            body.append("- 验证命令：`").append(vc).append("`\n");
            if (!ws.isEmpty()) {
                body.append("- 工作区：").append(ws).append('\n');
            }
            body.append("- 改动文件：").append(files.isEmpty() ? "（无，纯验证）" : String.join("、", files)).append('\n');
            body.append("- 结论：该命令在本项目本轮改动上已实际通过，同类改动可优先复跑，避免换命令反复试探。\n");
            return new Lesson(title, body.toString());
        }
        return null;
    }

    public static String shortHash(String key) {
        String safe = key == null ? "" : key;
        return String.format("%08x", safe.toLowerCase(Locale.ROOT).hashCode());
    }

    private static List<String> normalizeFiles(List<String> files) {
        if (files == null) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String f : files) {
            if (f == null || f.isBlank()) {
                continue;
            }
            out.add(f.strip());
            if (out.size() >= MAX_FILES) {
                break;
            }
        }
        return new ArrayList<>(out);
    }

    private static String clean(String s, int max) {
        if (s == null) {
            return "";
        }
        String one = s.replaceAll("\\s+", " ").strip();
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }
}
