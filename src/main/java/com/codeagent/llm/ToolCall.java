package com.codeagent.llm;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/** 模型发出的工具调用：调用 ID、工具名与参数，并负责 Map 互转。 */
public class ToolCall {
    public String id;
    public String name;
    public Map<String, Object> arguments = new LinkedHashMap<>();

    public ToolCall() {
    }

    public ToolCall(String id, String name, Map<String, Object> arguments) {
        this.id = id;
        this.name = name;
        this.arguments = arguments == null ? new LinkedHashMap<>() : arguments;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("arguments", arguments);
        return m;
    }

    @SuppressWarnings("unchecked")
    public static ToolCall fromMap(Map<String, Object> m) {
        return new ToolCall((String) m.get("id"), (String) m.get("name"),
                (Map<String, Object>) m.get("arguments"));
    }

    /** 重复调用检测与审批签名用的稳定指纹。 */
    public String signature() {
        return name + "(" + new TreeMap<>(arguments) + ")";
    }
}
