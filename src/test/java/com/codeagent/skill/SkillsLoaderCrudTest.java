package com.codeagent.skill;

import com.codeagent.config.AppProps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillsLoaderCrudTest {

    @TempDir
    Path temp;

    private SkillsLoader loader() {
        AppProps props = new AppProps();
        props.setHome(temp.resolve("home").toString());
        props.setWorkspace(temp.resolve("ws").toString());
        return new SkillsLoader(props);
    }

    @Test
    void saveListUpdateAndDeleteUserSkill() {
        SkillsLoader l = loader();
        SkillMeta created = l.saveUserSkill("demo-skill", "演示技能触发描述", "# 标题\n\n步骤一");
        assertEquals("demo-skill", created.name());
        assertEquals("user", created.scope());
        assertEquals("演示技能触发描述", created.description());
        assertTrue(created.body().contains("步骤一"));
        assertTrue(Files.exists(l.userDir().resolve("demo-skill").resolve("SKILL.md")));

        assertEquals("演示技能触发描述", l.scanUser().get("demo-skill").description());

        SkillMeta updated = l.saveUserSkill("demo-skill", "新描述", "新正文");
        assertEquals("新描述", updated.description());
        assertTrue(updated.body().contains("新正文"));
        assertEquals(1, l.scanUser().size());

        assertTrue(l.deleteUserSkill("demo-skill"));
        assertTrue(l.scanUser().isEmpty());
        assertFalse(l.deleteUserSkill("demo-skill"));
    }

    @Test
    void rejectsInvalidNamesAndEmptyFields() {
        SkillsLoader l = loader();
        assertThrows(IllegalArgumentException.class, () -> l.saveUserSkill("../evil", "d", "b"));
        assertThrows(IllegalArgumentException.class, () -> l.saveUserSkill("Bad Name", "d", "b"));
        assertThrows(IllegalArgumentException.class, () -> l.saveUserSkill("ok-name", " ", "b"));
        assertThrows(IllegalArgumentException.class, () -> l.saveUserSkill("ok-name", "d", "  "));
        assertThrows(IllegalArgumentException.class, () -> l.deleteUserSkill("../evil"));
        assertFalse(Files.exists(l.userDir().resolve("evil")));
    }

    @Test
    void deleteRefusesProjectScopeDirectoryOnlyUnderUserDir() throws Exception {
        SkillsLoader l = loader();
        Path projectSkill = temp.resolve("ws").resolve(".codeagent/skills/proj-skill");
        Files.createDirectories(projectSkill);
        Files.writeString(projectSkill.resolve("SKILL.md"), "---\nname: proj-skill\ndescription: x\n---\n\nbody\n");
        assertTrue(l.scanUser().isEmpty());
        assertFalse(l.deleteUserSkill("proj-skill"));
        assertTrue(Files.exists(projectSkill.resolve("SKILL.md")));
    }
}
