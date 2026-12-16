package com.codeagent.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** 失败回滚建议：只给出可执行命令/检查点提示，不自动执行破坏性回退。 */
public final class RollbackAdvisor {

    private static final int MAX_FILES = 20;

    private RollbackAdvisor() {
    }

    public record Suggestion(String summary, List<String> commands, List<String> files,
                             Integer checkpointRound, String note) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("summary", summary);
            m.put("commands", commands);
            m.put("files", files);
            if (checkpointRound != null) {
                m.put("checkpoint_round", checkpointRound);
            }
            m.put("note", note);
            return m;
        }
    }

    public static Suggestion suggest(Path root, String sessionId, List<String> changedFiles,
                                     Integer checkpointRound, boolean gitRepo) {
        List<String> files = normalize(changedFiles);
        boolean git = gitRepo || hasGit(root);
        List<String> commands = gitRestoreCommands(files, git);
        String summary;
        if (!files.isEmpty() && !commands.isEmpty()) {
            summary = "如需撤销本轮改动，可执行 `" + commands.get(0) + "` 恢复已跟踪文件；"
                    + "本轮新建的未跟踪文件请确认后手动删除或先从备份恢复。";
        } else if (checkpointRound != null) {
            summary = "如需撤销本轮改动，可在会话第 " + checkpointRound
                    + " 轮检查点回退（恢复该轮及之后的写前快照）。";
        } else if (!files.isEmpty()) {
            summary = "未发现可用 git 仓库或写前检查点，请按改动文件清单手动恢复："
                    + String.join("、", files);
        } else {
            summary = "本轮没有记录到文件改动，无需回滚文件。";
        }
        String note = "回滚建议仅作提示，不会自动执行；执行前先核对 diff 与未提交改动，避免覆盖用户自己的修改。";
        return new Suggestion(summary, commands, files, checkpointRound, note);
    }

    public static List<String> gitRestoreCommands(List<String> files, boolean gitRepo) {
        if (!gitRepo || files == null || files.isEmpty()) {
            return List.of();
        }
        List<String> norm = normalize(files);
        if (norm.isEmpty()) {
            return List.of();
        }
        List<String> quoted = new ArrayList<>();
        for (String f : norm) {
            quoted.add(shellQuote(f));
        }
        return List.of("git checkout -- " + String.join(" ", quoted));
    }

    static String shellQuote(String s) {
        if (s == null) {
            return "''";
        }
        if (s.matches("[A-Za-z0-9_./@:+-]+")) {
            return s;
        }
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }

    private static List<String> normalize(List<String> files) {
        if (files == null) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String f : files) {
            if (f == null) {
                continue;
            }
            String rel = f.strip().replace('\\', '/');
            while (rel.startsWith("./")) {
                rel = rel.substring(2);
            }
            if (rel.isEmpty() || rel.startsWith("/") || rel.contains("..")) {
                continue;
            }
            out.add(rel);
            if (out.size() >= MAX_FILES) {
                break;
            }
        }
        return List.copyOf(out);
    }

    private static boolean hasGit(Path root) {
        if (root == null) {
            return false;
        }
        Path cur = root.toAbsolutePath().normalize();
        for (int depth = 0; cur != null && depth < 4; depth++) {
            if (Files.exists(cur.resolve(".git"))) {
                return true;
            }
            cur = cur.getParent();
        }
        return false;
    }
}
