package com.codeagent.llm;

import java.util.ArrayList;
import java.util.List;

/** 模型单次响应：正文、思维链、工具调用与 token 用量。 */
public class ChatResponse {
    public String text = "";
    public String thinking = "";
    public List<ToolCall> toolCalls = new ArrayList<>();
    public Usage usage = new Usage();

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}
