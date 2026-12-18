package com.codeagent.tool;

import org.springframework.stereotype.Component;

import java.util.List;

/** 内置工具提供者：以最低优先级合并各内置 Tool 实现。 */
@Component
public class BuiltinToolProvider implements ToolProvider {

    private final List<Tool> builtins;

    public BuiltinToolProvider(List<Tool> builtins) {
        this.builtins = builtins;
    }

    @Override
    public List<Tool> tools(ToolContext ctx) {
        return builtins;
    }

    @Override
    public int order() {
        return 0;
    }
}
