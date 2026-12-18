package com.codeagent.agent;

/** 会话运行状态：空闲、执行中、等待审批、已中断或失败。 */
public enum SessionState {
    IDLE, RUNNING, AWAITING_APPROVAL, INTERRUPTED, FAILED
}
