package com.codeagent.permission;


import java.util.Locale;
/** 详细设计 §3.1。缺省 ASK，不是 AUTO。 */
public enum PermissionMode {
    READ_ONLY, PLAN, ASK, AUTO;

    public boolean writesAllowed() {
        return this == ASK || this == AUTO;
    }

    public static PermissionMode parse(String s) {
        if (s == null || s.isBlank()) {
            return ASK;
        }
        return PermissionMode.valueOf(s.trim().toUpperCase(Locale.ROOT));
    }

    public boolean isEscalationFrom(PermissionMode other) {
        return rank() > other.rank();
    }

    private int rank() {
        return switch (this) {
            case READ_ONLY, PLAN -> 0;
            case ASK -> 1;
            case AUTO -> 2;
        };
    }
}