package com.codeagent.team;

import com.codeagent.agent.AgentSession;
import com.codeagent.hook.Hook;
import com.codeagent.hook.HookEvent;
import com.codeagent.hook.HookOutcome;
import java.util.Map;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * 团队构建锁（详细设计 §12.5）。同工作区并发构建会撞 target/ 与产物，
 * 因此 PRE_TOOL_USE 抢锁、POST_TOOL_USE 释放；非团队会话不受影响。
 */
@Component
public class BuildLockHook implements Hook {

    private static final Pattern BUILD = Pattern.compile(
            "(^|[;&|]\\s*|\\s)(\\./mvnw|mvn|gradle|\\./gradlew|npm\\s+(run\\s+)?build|make)(\\s|$)");

    private final TeamOwnership ownership;

    public BuildLockHook(TeamOwnership ownership) {
        this.ownership = ownership;
    }

    @Override
    public int order() {
        return 10;
    }

    @Override
    public Set<HookEvent> events() {
        return Set.of(HookEvent.PRE_TOOL_USE, HookEvent.POST_TOOL_USE);
    }

    @Override
    public String matcher() {
        return "^Bash$";
    }

    @Override
    public HookOutcome invoke(AgentSession session, HookEvent event, Map<String, Object> payload) {
        if (session.teamId == null) {
            return HookOutcome.pass();
        }
        String command = payload.get("args") instanceof Map<?, ?> m
                ? String.valueOf(m.get("command")) : "";
        if (!BUILD.matcher(command).find()) {
            return HookOutcome.pass();
        }
        String member = session.memberName == null ? "unknown" : session.memberName;
        if (event == HookEvent.PRE_TOOL_USE) {
            String holder = ownership.tryBuild(session.teamId, member);
            if (holder != null) {
                return HookOutcome.block("BuildLockHook", "构建锁被 " + holder + " 持有，请等其构建结束或用 TeamMessage 协调后再试");
            }
            return HookOutcome.addContext("BuildLockHook", "已获得团队构建锁，构建结束后会自动释放");
        }
        ownership.releaseBuild(session.teamId, member);
        return HookOutcome.pass();
    }
}