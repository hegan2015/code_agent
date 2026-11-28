package com.codeagent.skill;

import java.nio.file.Path;
import java.util.List;

public record SkillMeta(String name, String description, List<String> allowedTools, boolean providesTools,
                        Path dir, String scope, String body, List<String> resources) {

    public String l1() {
        return "- " + name + "：" + description;
    }
}