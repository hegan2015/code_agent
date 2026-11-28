package com.codeagent.hook;

public record HookOutcome(boolean blocked, String reason, String source, String additionalContext) {

    public static HookOutcome pass() {
        return new HookOutcome(false, null, null, null);
    }

    public static HookOutcome block(String source, String reason) {
        return new HookOutcome(true, reason, source, null);
    }

    public static HookOutcome addContext(String source, String text) {
        return new HookOutcome(false, null, source, text);
    }
}