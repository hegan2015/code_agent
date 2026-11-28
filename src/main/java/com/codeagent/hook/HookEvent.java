package com.codeagent.hook;

/** 详细设计 §8.1。命名与架构 §4.4 的 PascalCase 一一对应。 */
public enum HookEvent {
    SESSION_START("SessionStart"),
    USER_PROMPT_SUBMIT("UserPromptSubmit"),
    PRE_TOOL_USE("PreToolUse"),
    POST_TOOL_USE("PostToolUse"),
    PRE_COMPACT("PreCompact"),
    STOP("Stop"),
    SUBAGENT_STOP("SubagentStop"),
    PERMISSION_REQUEST("PermissionRequest");

    private final String externalName;

    HookEvent(String externalName) {
        this.externalName = externalName;
    }

    public String externalName() {
        return externalName;
    }

    public static HookEvent of(String name) {
        for (HookEvent e : values()) {
            if (e.externalName.equalsIgnoreCase(name) || e.name().equalsIgnoreCase(name)) {
                return e;
            }
        }
        throw new IllegalArgumentException("未知 Hook 事件：" + name);
    }
}