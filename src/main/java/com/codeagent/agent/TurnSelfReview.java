package com.codeagent.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 收尾自审 critic pass：用确定性规则核对最终答复与真实改动/验证证据，不额外调用模型。 */
public final class TurnSelfReview {

    private static final Pattern VERIFY_CLAIM = Pattern.compile(
            "(?s).*(测试(全部)?通过|所有测试通过|验证通过|已通过(验证|测试)|测试.*通过|构建成功|BUILD SUCCESS).*");
    private static final Pattern CHANGE_CLAIM = Pattern.compile(
            "(?s).*(已修改|已改动|已更新|已新增|已添加|已删除|已创建|已修复|已实现).*");
    private static final Pattern FILE_PATH = Pattern.compile("[\\w./-]+\\.[A-Za-z0-9]{1,8}\\b");
    private static final int MAX_FINDINGS = 5;

    private TurnSelfReview() {
    }

    public record Finding(String code, String detail) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", code);
            m.put("detail", detail);
            return m;
        }
    }

    /** 最终答复是否是一整段缺乏结构的连续长文（无空行分点/小标题/列表，扫读困难）。 */
    public static boolean needsFormat(String finalText) {
        if (finalText == null) {
            return false;
        }
        String s = finalText.strip();
        if (s.length() < 260 || s.contains("```")) {
            return false;
        }
        List<String> lines = s.lines().filter(l -> !l.isBlank()).toList();
        if (lines.size() > 1) {
            return false;
        }
        for (String line : lines) {
            String t = line.strip();
            if (t.startsWith("- ") || t.startsWith("* ") || t.startsWith("> ")
                    || t.startsWith("#") || t.startsWith("|")
                    || t.matches("\\d+[.)]\\s+.*")) {
                return false;
            }
        }
        return true;
    }

    public static List<Finding> review(Path root, List<String> changedFiles, String finalText,
                                       boolean verificationSeen, boolean dirtySinceVerify) {
        if (finalText == null || finalText.isBlank()) {
            return List.of();
        }
        List<Finding> out = new ArrayList<>();
        boolean hasChanges = changedFiles != null && !changedFiles.isEmpty();
        if (hasChanges && dirtySinceVerify) {
            out.add(new Finding("unverified_change",
                    "本轮改动尚未取得验证证据（未看到测试/编译/验收通过），不能宣布完成"));
        }
        if (hasChanges && !verificationSeen && VERIFY_CLAIM.matcher(finalText).find()) {
            out.add(new Finding("unverified_claim",
                    "正文声称测试/验证通过，但本轮没有通过证据；请实际运行验证或如实标注「未验证」"));
        }
        if (CHANGE_CLAIM.matcher(finalText).find() && root != null) {
            Matcher m = FILE_PATH.matcher(finalText);
            Set<String> missing = new LinkedHashSet<>();
            while (m.find() && missing.size() < 3) {
                String p = m.group();
                String lower = p.toLowerCase(Locale.ROOT);
                if (p.startsWith("http") || p.startsWith("/") || p.contains("*") || p.contains("…")
                        || p.contains("...") || lower.endsWith(".example") || p.startsWith("file:")) {
                    continue;
                }
                Path resolved = root.resolve(p).normalize();
                if (!resolved.startsWith(root.normalize())) {
                    continue;
                }
                if (!Files.exists(resolved)) {
                    missing.add(p);
                }
            }
            for (String p : missing) {
                out.add(new Finding("missing_claimed_file",
                        "正文声称已改动/交付的文件不存在：" + p + "；请核实真实路径或改口为「未找到/未改动」"));
            }
        }
        return out.size() > MAX_FINDINGS ? List.copyOf(out.subList(0, MAX_FINDINGS)) : List.copyOf(out);
    }
}
