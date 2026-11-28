package com.codeagent.llm;

import java.util.ArrayList;
import java.util.List;

public class ChatResponse {
    public String text = "";
    public String thinking = "";
    public List<ToolCall> toolCalls = new ArrayList<>();
    public Usage usage = new Usage();

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}