package com.codeagent.context;

/** 全口径预算（红线 4）。只算消息历史是口径错误。 */
public record BudgetBreakdown(int system, int tools, int skills, int memory, int messages,
                              int total, int window, double ratio, String basis) {

    public double percent() {
        return ratio * 100;
    }
}