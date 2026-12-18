package com.codeagent.skill;

import java.nio.file.Path;
import java.util.List;

/** 已加载技能元数据：名称、描述、允许工具、资源目录、作用域与正文。 */
public record SkillMeta(String name, String description, List<String> allowedTools, boolean providesTools,
                        Path dir, String scope, String body, List<String> resources) {

    public String l1() {
        return "- " + name + "：" + description;
    }
}
