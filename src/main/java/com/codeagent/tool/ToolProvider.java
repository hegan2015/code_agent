package com.codeagent.tool;

import java.util.List;

/** 工具供给方：内置、Skill 自带、MCP、SubAgent 都走这里，不改主干。 */
public interface ToolProvider {

    /** 该 provider 当前能提供的工具。会话级过滤由 ToolRegistry 负责。 */
    List<Tool> tools(ToolContext ctx);

    default int order() {
        return 100;
    }
}