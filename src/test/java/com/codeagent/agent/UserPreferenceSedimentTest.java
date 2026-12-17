package com.codeagent.agent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UserPreferenceSedimentTest {

    @Test
    void extractsCommunicationAndExplicitRememberPreferences() {
        String text = """
                以后都用中文回复，别啰嗦
                这个接口必须返回统一 JSON 格式
                记住：提交前先跑测试
                """;
        UserPreferenceSediment.Result r = UserPreferenceSediment.extract(text, List.of());
        assertEquals(2, r.preferences().size(), r.preferences().toString());
        assertTrue(r.preferences().stream().anyMatch(p -> p.line().contains("中文回复")));
        assertTrue(r.preferences().stream().anyMatch(p -> p.line().contains("提交前先跑测试")));
        assertTrue(r.projectConstraints().isEmpty(), "非硬约束且非偏好的任务句不应落记忆");
    }

    @Test
    void splitsFreshHardConstraintsBetweenUserAndProject() {
        List<String> fresh = List.of(
                "以后回复必须简洁，不要长篇大论",
                "接口必须返回统一 JSON 格式",
                "我喜欢回答用中文");
        UserPreferenceSediment.Result r = UserPreferenceSediment.extract("", fresh);
        assertEquals(2, r.preferences().size(), r.preferences().toString());
        assertTrue(r.preferences().stream().anyMatch(p -> p.line().contains("回复必须简洁")));
        assertTrue(r.preferences().stream().anyMatch(p -> p.line().contains("喜欢回答用中文")));
        assertEquals(List.of("接口必须返回统一 JSON 格式"), r.projectConstraints());
    }

    @Test
    void keepsProjectBoundConstraintsAtProjectScope() {
        assertFalse(UserPreferenceSediment.isPreference("以后不要修改数据库迁移脚本"));
        assertFalse(UserPreferenceSediment.isPreference("一律不要修改数据库迁移脚本"));
        assertFalse(UserPreferenceSediment.isPreference("这个项目以后都先跑测试"));
        assertFalse(UserPreferenceSediment.isPreference("以后把代码都放到 src 目录"));
        assertFalse(UserPreferenceSediment.isPreference("以后每个接口都加注释"));
        assertFalse(UserPreferenceSediment.isPreference("我喜欢这个设计"));
        assertFalse(UserPreferenceSediment.isPreference("我要修复这个 bug"));
        assertFalse(UserPreferenceSediment.isPreference("请把接口返回改成分页"));
    }

    @Test
    void recognizesStandingPersonalAndWorkflowPreferences() {
        assertTrue(UserPreferenceSediment.isPreference("以后都用中文回复"));
        assertTrue(UserPreferenceSediment.isPreference("以后用中文回复"));
        assertTrue(UserPreferenceSediment.isPreference("以后统一用 pnpm"));
        assertTrue(UserPreferenceSediment.isPreference("默认用中文回复"));
        assertTrue(UserPreferenceSediment.isPreference("每次提交前先跑测试"));
        assertTrue(UserPreferenceSediment.isPreference("每次改完代码都要跑测试"));
        assertTrue(UserPreferenceSediment.isPreference("以后每次提交前都必须跑测试"));
        assertTrue(UserPreferenceSediment.isPreference("我喜欢简单一点的风格"));
        assertTrue(UserPreferenceSediment.isPreference("我习惯把缩进改成两个空格"));
        assertTrue(UserPreferenceSediment.isPreference("我习惯用 pnpm"));
        assertTrue(UserPreferenceSediment.isPreference("不要问，直接改"));
        assertTrue(UserPreferenceSediment.isPreference("我希望回复简洁一点"));
    }

    @Test
    void skipsQuestionsSecretsAndCodeFences() {
        assertFalse(UserPreferenceSediment.isPreference("以后都用中文回复吗？"));
        assertFalse(UserPreferenceSediment.isPreference("是不是以后都用中文回复?"));
        assertFalse(UserPreferenceSediment.isPreference("记住 api_key: sk-abcdefghijklmnop"));
        assertFalse(UserPreferenceSediment.isPreference("token=abcdefghijklmnop"));
        String text = """
                ```text
                以后都用中文回复
                ```
                以后都用英文回复
                """;
        UserPreferenceSediment.Result r = UserPreferenceSediment.extract(text, List.of());
        assertEquals(1, r.preferences().size(), r.preferences().toString());
        assertTrue(r.preferences().get(0).line().contains("英文回复"));
    }

    @Test
    void deterministicTitleBodyAndDedupe() {
        UserPreferenceSediment.Result r = UserPreferenceSediment.extract(
                "以后都用中文回复   别啰嗦\n以后都用中文回复 别啰嗦", List.of());
        assertEquals(1, r.preferences().size());
        UserPreferenceSediment.Preference p = r.preferences().get(0);
        assertTrue(p.title().startsWith("偏好-"));
        assertEquals("偏好-".length() + 8, p.title().length());
        assertTrue(p.body().contains("- 以后都用中文回复 别啰嗦"));
        assertTrue(p.body().contains("固定召回"));
        assertEquals(p.title(), UserPreferenceSediment.extract("以后都用中文回复 别啰嗦", List.of())
                .preferences().get(0).title(), "同一偏好重复出现时标题应稳定，便于幂等覆盖");
    }

    @Test
    void truncatesOverlongLine() {
        String longLine = "以后都用中文回复 " + "x".repeat(300);
        UserPreferenceSediment.Result r = UserPreferenceSediment.extract(longLine, List.of());
        assertEquals(1, r.preferences().size());
        String line = r.preferences().get(0).line();
        assertEquals(201, line.length());
        assertTrue(line.endsWith("…"));
    }

    @Test
    void capsPreferencesPerTurn() {
        String text = """
                以后都用中文回复
                以后都用英文写注释
                每次提交前先跑测试
                我喜欢回答先给结论
                不要问，直接改
                以后都先看日志
                """;
        UserPreferenceSediment.Result r = UserPreferenceSediment.extract(text, List.of());
        assertEquals(5, r.preferences().size());
    }
}
