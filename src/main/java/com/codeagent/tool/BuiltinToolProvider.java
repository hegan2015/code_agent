package com.codeagent.tool;

import org.springframework.stereotype.Component;

import java.util.List;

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