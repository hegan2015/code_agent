package com.codeagent.permission;

/** 权限判定。ask 是判定结果，不是终态决策（详细设计 §2.8）。 */
public class PermissionDecision {

    public enum Verdict {ALLOW, DENY, ASK}

    public final Verdict verdict;
    public final int layer;
    public final String reason;
    /** 非 null 时覆盖默认的 E_PERM_DENIED，让专用错误码（如团队越界）能如实上报。 */
    public com.codeagent.error.ErrorCode code;

    public PermissionDecision(Verdict verdict, int layer, String reason) {
        this.verdict = verdict;
        this.layer = layer;
        this.reason = reason;
    }

    public static PermissionDecision allow(int layer, String reason) {
        return new PermissionDecision(Verdict.ALLOW, layer, reason);
    }

    public static PermissionDecision deny(int layer, String reason) {
        return new PermissionDecision(Verdict.DENY, layer, reason);
    }

    public static PermissionDecision ask(int layer, String reason) {
        return new PermissionDecision(Verdict.ASK, layer, reason);
    }

    public PermissionDecision withCode(com.codeagent.error.ErrorCode code) {
        this.code = code;
        return this;
    }
}