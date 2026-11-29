package com.codeagent.permission;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.builtin.TaskStopTool;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PermissionChainTest {

    private final PermissionChain chain = new PermissionChain(new com.codeagent.team.TeamOwnership());
    private final TaskStopTool tool = new TaskStopTool();

    @Test
    void allowsStoppingTaskOwnedByCurrentSession() {
        AgentSession session = session();
        session.tasks.put("task_owned", new AgentSession.BackgroundTask());

        PermissionDecision decision = evaluate(session, "task_owned");

        assertThat(decision.verdict).isEqualTo(PermissionDecision.Verdict.ALLOW);
        assertThat(decision.layer).isEqualTo(50);
        assertThat(decision.reason).contains("会话自有后台任务");
    }

    @Test
    void asksForUnknownTask() {
        PermissionDecision decision = evaluate(session(), "task_unknown");

        assertThat(decision.verdict).isEqualTo(PermissionDecision.Verdict.ASK);
        assertThat(decision.layer).isEqualTo(50);
    }

    @Test
    void asksForTaskOwnedByAnotherSession() {
        AgentSession owner = session();
        owner.tasks.put("task_other", new AgentSession.BackgroundTask());

        PermissionDecision decision = evaluate(session(), "task_other");

        assertThat(decision.verdict).isEqualTo(PermissionDecision.Verdict.ASK);
    }

    @Test
    void explicitAskRuleStillWins() {
        AgentSession session = session();
        session.tasks.put("task_owned", new AgentSession.BackgroundTask());
        session.askRules.add("TaskStop");

        PermissionDecision decision = evaluate(session, "task_owned");

        assertThat(decision.verdict).isEqualTo(PermissionDecision.Verdict.ASK);
        assertThat(decision.layer).isEqualTo(30);
    }

    @Test
    void explicitDenyRuleStillWins() {
        AgentSession session = session();
        session.tasks.put("task_owned", new AgentSession.BackgroundTask());
        session.denyRules.add("TaskStop");

        PermissionDecision decision = evaluate(session, "task_owned");

        assertThat(decision.verdict).isEqualTo(PermissionDecision.Verdict.DENY);
        assertThat(decision.layer).isEqualTo(30);
    }

    @Test
    void readOnlyModeStillDeniesTaskStop() {
        AgentSession session = session();
        session.mode = PermissionMode.READ_ONLY;
        session.tasks.put("task_owned", new AgentSession.BackgroundTask());

        PermissionDecision decision = evaluate(session, "task_owned");

        assertThat(decision.verdict).isEqualTo(PermissionDecision.Verdict.DENY);
        assertThat(decision.layer).isEqualTo(10);
    }

    private AgentSession session() {
        return new AgentSession("session", Path.of(".").toAbsolutePath(), "test");
    }

    private PermissionDecision evaluate(AgentSession session, String taskId) {
        ToolContext ctx = new ToolContext(session, session.workspace, List.of());
        return chain.evaluate(tool, Map.of("task_id", taskId), ctx);
    }
}
