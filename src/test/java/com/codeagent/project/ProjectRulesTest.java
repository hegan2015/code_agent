package com.codeagent.project;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectRulesTest {

    @TempDir
    Path temp;

    @Test
    void injectsAgentsMdAndRuleDirectories() throws Exception {
        Files.writeString(temp.resolve("AGENTS.md"), "使用 4 空格缩进");
        Files.createDirectories(temp.resolve(".qoder/rules"));
        Files.writeString(temp.resolve(".qoder/rules/style.md"), "提交前必须运行测试");
        Files.createDirectories(temp.resolve(".codeagent/rules"));
        Files.writeString(temp.resolve(".codeagent/rules/local.md"), "本地约定：先只读探查");

        String text = ProjectRules.render(temp);

        assertTrue(text.contains("使用 4 空格缩进"));
        assertTrue(text.contains("提交前必须运行测试"));
        assertTrue(text.contains("本地约定：先只读探查"));
        assertTrue(text.contains("项目规则"));
    }

    @Test
    void emptyWorkspaceRendersNothing() throws Exception {
        assertFalse(ProjectRules.render(temp).contains("项目规则"));
    }

    @Test
    void cacheFollowsFileChanges() throws Exception {
        Path file = temp.resolve("AGENTS.md");
        Files.writeString(file, "规则 A");
        assertTrue(ProjectRules.render(temp).contains("规则 A"));
        Thread.sleep(5);
        Files.writeString(file, "规则 B 更长一些");
        assertTrue(ProjectRules.render(temp).contains("规则 B"));
    }
}
