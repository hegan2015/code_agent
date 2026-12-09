package com.codeagent.agent;

/** 一轮为何终结。详细设计 §2.8。 */
public enum StopReason {
    completed(ResultStatus.success),
    interrupted(ResultStatus.interrupted),
    cancelled(ResultStatus.cancelled),
    max_rounds(ResultStatus.partial),
    breaker(ResultStatus.failed),
    budget_exceeded(ResultStatus.failed),
    cost_exceeded(ResultStatus.partial),
    time_exceeded(ResultStatus.partial),
    error(ResultStatus.failed),
    team_terminated(ResultStatus.partial),
    /** 模型不再调工具，但台账仍有未完成项：不能算成功。 */
    unfinished(ResultStatus.partial),
    /** 无进展/前提缺失/批量放弃主线：停止施工，等待用户决定。 */
    blocked(ResultStatus.partial);

    private final ResultStatus status;

    StopReason(ResultStatus status) {
        this.status = status;
    }

    public ResultStatus status() {
        return status;
    }
}