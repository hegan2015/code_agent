package com.codeagent.agent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 计划质量评审：在计划/台账刚建立时做确定性检查，缺验收、缺影响面、高风险缺回滚时给一次定向修正提示。 */
public final class PlanReviewer {

    private static final Pattern RISK = Pattern.compile(
            "(?is).*(删除|删掉|清空|迁移|重置|强推|force[- ]?push|rm\\s+-rf|drop\\s+table|覆盖生产).*");
    private static final Pattern ROLLBACK = Pattern.compile(
            "(?is).*(回滚|rollback|revert|备份|backup|checkpoint|快照|git checkout|git restore).*");
    private static final Pattern EMPTY_ACCEPTANCE = Pattern.compile(
            "(?s).*(检查是否正常|确保无误|确认没问题|看看效果).*");
    private static final int MAX_ISSUES = 5;

    private PlanReviewer() {
    }

    public static List<String> review(List<Map<String, Object>> tasks, String planText) {
        List<String> issues = new ArrayList<>();
        if (tasks != null) {
            Set<String> seen = new LinkedHashSet<>();
            for (Map<String, Object> task : tasks) {
                if (task == null) {
                    continue;
                }
                String status = String.valueOf(task.getOrDefault("status", ""));
                if ("dropped".equals(status)) {
                    continue;
                }
                String id = String.valueOf(task.getOrDefault("id", "?"));
                String content = String.valueOf(task.getOrDefault("content", "")).trim();
                String acceptance = String.valueOf(task.getOrDefault("acceptance", "")).trim();
                String description = String.valueOf(task.getOrDefault("description", "")).trim();
                String label = content.isBlank() ? id : id + "「" + clip(content, 30) + "」";
                if (content.length() < 4) {
                    issues.add("台账项 " + label + " 描述过短，无法判定完成标准");
                }
                String norm = content.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
                if (!norm.isEmpty() && !seen.add(norm)) {
                    issues.add("台账存在重复任务：" + label);
                }
                if (("pending".equals(status) || "in_progress".equals(status)) && acceptance.isBlank()) {
                    issues.add("台账项 " + label + " 缺少 acceptance（可复现验收命令/判据）");
                }
                if (("pending".equals(status) || "in_progress".equals(status))
                        && !acceptance.isBlank() && EMPTY_ACCEPTANCE.matcher(acceptance).find()) {
                    issues.add("台账项 " + label + " 的 acceptance 过于空泛：" + clip(acceptance, 40));
                }
                if (tasks.size() >= 2 && status.equals("pending") && description.isBlank()) {
                    issues.add("多步计划的台账项 " + label + " 缺少 description（影响文件与改动点）");
                }
                if (RISK.matcher(content).find() && !ROLLBACK.matcher(content + "\n" + description).find()) {
                    issues.add("高风险任务 " + label + " 未写回滚方式（回滚步骤/备份/快照）");
                }
            }
        }
        if (planText != null && !planText.isBlank()) {
            if (RISK.matcher(planText).find() && !ROLLBACK.matcher(planText).find()) {
                issues.add("计划包含高风险步骤，但未写风险与回滚方式");
            }
            if (EMPTY_ACCEPTANCE.matcher(planText).find()) {
                issues.add("计划验收标准出现空话（如「检查是否正常/确保无误」），请改成可复现判据");
            }
        }
        List<String> distinct = new ArrayList<>(new LinkedHashSet<>(issues));
        return distinct.size() > MAX_ISSUES ? List.copyOf(distinct.subList(0, MAX_ISSUES)) : List.copyOf(distinct);
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
