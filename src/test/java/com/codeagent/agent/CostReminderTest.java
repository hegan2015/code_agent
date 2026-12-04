package com.codeagent.agent;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CostReminderTest {

    @Test
    void belowOneYuanDoesNotRemind() {
        assertThat(AgentLoop.remindYuan(0.0, 0)).isEqualTo(-1);
        assertThat(AgentLoop.remindYuan(0.99, 0)).isEqualTo(-1);
    }

    @Test
    void crossingWholeYuanRemindsOnce() {
        assertThat(AgentLoop.remindYuan(1.0, 0)).isEqualTo(1);
        assertThat(AgentLoop.remindYuan(2.4, 1)).isEqualTo(2);
        assertThat(AgentLoop.remindYuan(2.4, 2)).isEqualTo(-1);
    }

    @Test
    void jumpOverSeveralYuanRemindsLatestOnly() {
        assertThat(AgentLoop.remindYuan(3.2, 1)).isEqualTo(3);
        assertThat(AgentLoop.remindYuan(3.2, 3)).isEqualTo(-1);
    }

    @Test
    void negativeOrZeroSpentIsSilent() {
        assertThat(AgentLoop.remindYuan(-1.0, 0)).isEqualTo(-1);
    }
}
