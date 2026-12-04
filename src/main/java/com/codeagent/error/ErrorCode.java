package com.codeagent.error;

/** 封闭枚举，见 docs/详细设计.md §2.6。新增错误先进文档再进此表。 */
public enum ErrorCode {
    E_MODEL_TIMEOUT(true),
    E_MODEL_RATE_LIMIT(true),
    E_MODEL_AUTH(false),
    E_MODEL_REJECTED(false),
    E_MODEL_CONTEXT_OVERFLOW(true),
    E_TOOL_UNKNOWN(true),
    E_TOOL_ARGS(true),
    E_TOOL_EXEC(true),
    E_TOOL_TIMEOUT(true),
    E_PERM_DENIED(true),
    E_PERM_ASK_TIMEOUT(true),
    E_PERM_NO_HOST(true),
    E_CTX_BUDGET_EXCEEDED(false),
    E_COST_BUDGET_EXCEEDED(false),
    E_TIME_BUDGET_EXCEEDED(false),
    E_DISK_QUOTA_EXCEEDED(true),
    E_DISK_FULL(true),
    E_PRICING_MISSING(true),
    E_PRICING_STALE(true),
    E_LOOP_BREAKER(false),
    E_LOOP_WARN(true),
    E_LOOP_MAX_ROUNDS(true),
    E_SESSION_NOT_FOUND(false),
    E_SESSION_CORRUPT(false),
    E_WORKSPACE_MISSING(false),
    E_STORE_WRITE(true),
    E_MCP_UNAVAILABLE(true),
    E_SKILL_INVALID(true),
    E_HOOK_BLOCKED(true),
    E_SUBAGENT_QUOTA(true),
    E_WORKTREE_CONFLICT(true),
    E_TEAM_OWNERSHIP(true);

    private final boolean recoverable;

    ErrorCode(boolean recoverable) {
        this.recoverable = recoverable;
    }

    public boolean recoverable() {
        return recoverable;
    }
}