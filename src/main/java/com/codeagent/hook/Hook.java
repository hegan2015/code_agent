package com.codeagent.hook;

import com.codeagent.agent.AgentSession;

import java.util.Map;
import java.util.Set;

/** 内部 Hook：Bean 注册即生效，不改主干。不得绕过 ToolExecutor 自行执行工具（§8.4）。 */
public interface Hook {

    Set<HookEvent> events();

    HookOutcome invoke(AgentSession session, HookEvent event, Map<String, Object> payload);

    default int order() {
        return 100;
    }

    /** 工具名匹配正则；null 表示匹配全部。 */
    default String matcher() {
        return null;
    }
}