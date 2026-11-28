package com.codeagent.tool;

/** 工具回执。错误必须可行动、结果必须带证据（详细设计 §1.0）。 */
public class ToolResult {
    public boolean ok;
    public String text;
    public boolean truncated;

    public ToolResult(boolean ok, String text) {
        this.ok = ok;
        this.text = text;
    }

    public static ToolResult ok(String text) {
        return new ToolResult(true, text);
    }

    public static ToolResult fail(String text) {
        return new ToolResult(false, text);
    }

    public ToolResult truncated() {
        this.truncated = true;
        return this;
    }
}