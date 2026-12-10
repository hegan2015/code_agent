package com.codeagent.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class IntentClassifierTest {

    @Test
    void locateQuestionEditAndOther() {
        assertEquals(IntentClassifier.Intent.LOCATE, IntentClassifier.classify("模型路由在哪个文件里定义"));
        assertEquals(IntentClassifier.Intent.LOCATE, IntentClassifier.classify("谁调用 routeStrong"));
        assertEquals(IntentClassifier.Intent.EDIT, IntentClassifier.classify("修复 java-off-by-one 的边界"));
        assertEquals(IntentClassifier.Intent.EDIT, IntentClassifier.classify("给 Area 添加空值保护"));
        assertEquals(IntentClassifier.Intent.QUESTION, IntentClassifier.classify("为什么会话会阻塞"));
        assertEquals(IntentClassifier.Intent.QUESTION, IntentClassifier.classify("上下文压缩是怎么做的？"));
        assertEquals(IntentClassifier.Intent.OTHER, IntentClassifier.classify(""));
        assertEquals(IntentClassifier.Intent.OTHER, IntentClassifier.classify("继续"));
    }

    @Test
    void editWinsOverLocateWhenBothPresent() {
        assertEquals(IntentClassifier.Intent.EDIT, IntentClassifier.classify("定位到 decide 并修改降档逻辑"));
    }

    @Test
    void analysisTasksClassifyAsAnalyzeUnlessWriteVerb() {
        assertEquals(IntentClassifier.Intent.ANALYZE, IntentClassifier.classify("深度分析一下权限链为什么要频繁确认"));
        assertEquals(IntentClassifier.Intent.ANALYZE, IntentClassifier.classify("给我一份 LSP 接入方案和选型权衡"));
        assertEquals(IntentClassifier.Intent.ANALYZE, IntentClassifier.classify("评估缓存层替换的可行性和风险"));
        assertEquals(IntentClassifier.Intent.EDIT, IntentClassifier.classify("分析后把方案实现掉"));
        assertEquals(IntentClassifier.Intent.EDIT, IntentClassifier.classify("先出方案，然后修复这三个文件"));
    }

    @Test
    void attachmentsAndLongTextAreOther() {
        assertEquals(IntentClassifier.Intent.OTHER, IntentClassifier.classify("<attached_file path=\"/a\">"));
        assertEquals(IntentClassifier.Intent.OTHER, IntentClassifier.classify("x".repeat(201)));
    }
}
