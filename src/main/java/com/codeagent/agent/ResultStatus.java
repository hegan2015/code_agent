package com.codeagent.agent;

/** 本轮成果性质。与子 Agent 摘要 status 是两套枚举，不得复用（详细设计 §2.8）。 */
public enum ResultStatus {
    success, partial, failed, interrupted, cancelled
}