package com.codeagent.permission;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.builtin.BashTool;
import com.codeagent.tool.builtin.TaskStopTool;
import com.codeagent.tool.builtin.TaskUpdateTool;
import com.codeagent.tool.builtin.WriteFileTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PermissionChainTest {

    @TempDir
    Path temp;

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

    @Test
    void allowsTaskUpdateWithoutAskInAskMode() {
        AgentSession session = session();
        session.mode = PermissionMode.ASK;

        PermissionDecision decision = chain.evaluate(new TaskUpdateTool(),
                Map.of("operations", List.of(Map.of("op", "add", "content", "x"))), ctx(session));

        assertThat(decision.verdict).isEqualTo(PermissionDecision.Verdict.ALLOW);
        assertThat(decision.layer).isEqualTo(50);
        assertThat(decision.reason).contains("台账");
    }

    @Test
    void explicitAskRuleStillWinsForTaskUpdate() {
        AgentSession session = session();
        session.askRules.add("TaskUpdate");

        PermissionDecision decision = chain.evaluate(new TaskUpdateTool(),
                Map.of("operations", List.of(Map.of("op", "add", "content", "x"))), ctx(session));

        assertThat(decision.verdict).isEqualTo(PermissionDecision.Verdict.ASK);
        assertThat(decision.layer).isEqualTo(30);
    }

    @Test
    void readOnlyModeStillDeniesTaskUpdate() {
        AgentSession session = session();
        session.mode = PermissionMode.READ_ONLY;

        PermissionDecision decision = chain.evaluate(new TaskUpdateTool(),
                Map.of("operations", List.of(Map.of("op", "add", "content", "x"))), ctx(session));

        assertThat(decision.verdict).isEqualTo(PermissionDecision.Verdict.DENY);
        assertThat(decision.layer).isEqualTo(10);
    }

    @Test
    void sessionDirectoryAllowCoversOtherFilesInSameDirectory() {
        AgentSession session = session(temp);
        session.sessionDirAllows.put(temp.resolve("src").toString(), "WriteFile");

        PermissionDecision decision = evaluateWrite(session, "src/Other.java");

        assertThat(decision.verdict).isEqualTo(PermissionDecision.Verdict.ALLOW);
        assertThat(decision.reason).contains("allow");
    }

    @Test
    void sessionDirectoryAllowDoesNotCoverOutsideOrPrefixSibling() {
        AgentSession session = session(temp);
        session.sessionDirAllows.put(temp.resolve("src").toString(), "WriteFile");

        assertThat(evaluateWrite(session, "other/A.java").verdict).isEqualTo(PermissionDecision.Verdict.ASK);
        assertThat(evaluateWrite(session, "src2/A.java").verdict).isEqualTo(PermissionDecision.Verdict.ASK);
    }

    @Test
    void sessionDirectoryAllowCannotBypassAskRuleOrSensitivePath() {
        AgentSession session = session(temp);
        session.sessionDirAllows.put(temp.resolve("src").toString(), "WriteFile");
        session.askRules.add("WriteFile");

        assertThat(evaluateWrite(session, "src/A.java").verdict).isEqualTo(PermissionDecision.Verdict.ASK);

        session.askRules.clear();
        PermissionDecision sensitive = evaluateWrite(session, "src/.env");
        assertThat(sensitive.verdict).isEqualTo(PermissionDecision.Verdict.DENY);
        assertThat(sensitive.layer).isEqualTo(20);
    }

    @Test
    void sessionDirectoryAllowDoesNotCoverBashCwd() {
        AgentSession session = session(temp);
        session.sessionDirAllows.put(temp.resolve("src").toString(), "WriteFile");

        PermissionDecision decision = chain.evaluate(new BashTool(new AppProps()),
                Map.of("command", "echo hi", "cwd", "src"), ctx(session));

        assertThat(decision.verdict).isEqualTo(PermissionDecision.Verdict.ASK);
    }

    private AgentSession session() {
        return session(Path.of(".").toAbsolutePath());
    }

    private AgentSession session(Path workspace) {
        return new AgentSession("session", workspace, "test");
    }

    private ToolContext ctx(AgentSession session) {
        return new ToolContext(session, session.workspace, List.of());
    }

    private PermissionDecision evaluate(AgentSession session, String taskId) {
        return chain.evaluate(tool, Map.of("task_id", taskId), ctx(session));
    }

    private PermissionDecision evaluateWrite(AgentSession session, String path) {
        return chain.evaluate(new WriteFileTool(), Map.of("path", path, "content", "x"), ctx(session));
    }
}
