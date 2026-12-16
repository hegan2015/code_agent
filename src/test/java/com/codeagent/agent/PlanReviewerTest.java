package com.codeagent.agent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlanReviewerTest {

    private static Map<String, Object> task(String id, String content, String status,
                                            String acceptance, String description) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("content", content);
        m.put("status", status);
        m.put("acceptance", acceptance);
        m.put("description", description);
        return m;
    }

    @Test
    void flagsMissingAcceptanceAndDescriptionAndVagueAcceptance() {
        List<Map<String, Object>> tasks = List.of(
                task("t1", "修复登录接口的鉴权问题", "pending", "", "改 Auth.java"),
                task("t2", "补充登录单元测试", "in_progress", "检查是否正常", "改 LoginTest.java"));
        List<String> issues = PlanReviewer.review(tasks, null);
        assertTrue(issues.stream().anyMatch(i -> i.contains("缺少 acceptance")), issues.toString());
        assertTrue(issues.stream().anyMatch(i -> i.contains("过于空泛")), issues.toString());
    }

    @Test
    void duplicateAndShortAndRiskRules() {
        List<Map<String, Object>> tasks = new ArrayList<>();
        tasks.add(task("t1", "删除旧配置并迁移到新目录", "pending", "./mvnw -q test", "改 Config.java"));
        tasks.add(task("t2", "删除旧配置并迁移到新目录", "pending", "./mvnw -q test", "改 Config.java"));
        tasks.add(task("t3", "短", "pending", "./mvnw -q test", "改 A.java"));
        tasks.add(task("t4", "drop 已放弃的任务", "dropped", "", ""));
        List<String> issues = PlanReviewer.review(tasks, "计划：直接 rm -rf 旧目录后重建");
        assertTrue(issues.stream().anyMatch(i -> i.contains("重复任务")), issues.toString());
        assertTrue(issues.stream().anyMatch(i -> i.contains("描述过短")), issues.toString());
        assertTrue(issues.stream().anyMatch(i -> i.contains("未写回滚方式")), issues.toString());
        assertTrue(issues.stream().anyMatch(i -> i.contains("计划包含高风险步骤")), issues.toString());
        assertTrue(issues.size() <= 5, "问题数量要截断");
    }

    @Test
    void rollbackMentionAndCleanPlanPass() {
        List<Map<String, Object>> tasks = List.of(
                task("t1", "删除旧配置并迁移到新目录", "pending", "./mvnw -q test",
                        "改 Config.java；回滚方式：git checkout -- Config.java"),
                task("t2", "补充配置加载单元测试", "pending", "./mvnw -q test -Dtest=ConfigTest", "改 ConfigTest.java"));
        List<String> issues = PlanReviewer.review(tasks, "风险：迁移可回滚，失败用 git restore 恢复");
        assertFalse(issues.stream().anyMatch(i -> i.contains("回滚")), issues.toString());
        assertFalse(issues.stream().anyMatch(i -> i.contains("空话")), issues.toString());
    }
}
