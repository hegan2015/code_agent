package com.codeagent.agent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExperienceSedimentTest {

    @Test
    void recordsVerifiedCommandLesson() {
        ExperienceSediment.Lesson lesson = ExperienceSediment.extract(
                "/ws", "./mvnw -o -q test -Dtest=FooTest", List.of("src/Foo.java"),
                null, null, null, null, true);
        assertNotNull(lesson);
        assertTrue(lesson.title().startsWith("经验-验证通过-"));
        assertEquals("经验-验证通过-".length() + 8, lesson.title().length());
        assertTrue(lesson.body().contains("./mvnw -o -q test -Dtest=FooTest"));
        assertTrue(lesson.body().contains("src/Foo.java"));
        assertTrue(lesson.body().contains("/ws"));
    }

    @Test
    void verificationOnlyTurnStillRecordsWhenSuccessful() {
        ExperienceSediment.Lesson lesson = ExperienceSediment.extract(
                "/ws", "npm test", null, null, null, null, null, true);
        assertNotNull(lesson);
        assertTrue(lesson.body().contains("纯验证"));
    }

    @Test
    void recordsFailureLessonWithTriageSummaryAndHint() {
        ExperienceSediment.Lesson lesson = ExperienceSediment.extract(
                "/ws", null, List.of("src/Foo.java"),
                "./mvnw -o test", "compile", "cannot find symbol: Bar", "检查 Bar 的 import 与包路径",
                false);
        assertNotNull(lesson);
        assertTrue(lesson.title().startsWith("经验-验证失败-"));
        assertTrue(lesson.body().contains("./mvnw -o test"));
        assertTrue(lesson.body().contains("compile"));
        assertTrue(lesson.body().contains("cannot find symbol: Bar"));
        assertTrue(lesson.body().contains("检查 Bar 的 import 与包路径"));
        assertTrue(lesson.body().contains("src/Foo.java"));
    }

    @Test
    void skipsWhenNoUsableSignal() {
        ExperienceSediment.Lesson failed = ExperienceSediment.extract("/ws", "npm test", List.of("a.js"),
                "./mvnw test", "compile", "x", "y", false);
        assertNotNull(failed);
        assertTrue(failed.title().startsWith("经验-验证失败-"), "失败轮的失败归类优先于此前验证命令");
        assertNull(ExperienceSediment.extract("/ws", null, List.of("a.js"),
                null, null, null, null, false));
        assertNull(ExperienceSediment.extract("/ws", null, List.of("a.js"),
                "./mvnw test", "compile", "x", "y", true));
        ExperienceSediment.Lesson success = ExperienceSediment.extract("/ws", "npm test", List.of("a.js"),
                "./mvnw test", "compile", "x", "y", true);
        assertNotNull(success);
        assertTrue(success.title().startsWith("经验-验证通过-"));
    }

    @Test
    void longSummaryIsSanitizedAndTruncated() {
        String messy = "line1\n\nline2 " + "x".repeat(500);
        ExperienceSediment.Lesson lesson = ExperienceSediment.extract(
                "/ws", null, List.of(), "cmd", "test", messy, "hint\nmore", false);
        assertNotNull(lesson);
        assertTrue(lesson.body().contains("line1 line2"));
        assertTrue(lesson.body().contains("…"));
    }
}
