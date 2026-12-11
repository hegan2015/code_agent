package com.codeagent.llm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 会话消息。role: system | user | assistant | tool。images 为 dataURL 列表，仅 user 消息携带。 */
public class ChatMessage {
    public String role;
    public String content;
    public String toolUseId;
    public List<ToolCall> toolCalls = new ArrayList<>();
    public List<String> images = new ArrayList<>();

    public ChatMessage() {
    }

    public ChatMessage(String role, String content) {
        this.role = role;
        this.content = content;
    }

    public static ChatMessage system(String text) {
        return new ChatMessage("system", text);
    }

    public static ChatMessage user(String text) {
        return new ChatMessage("user", text);
    }

    public static ChatMessage user(String text, List<String> images) {
        ChatMessage m = new ChatMessage("user", text);
        if (images != null) {
            m.images.addAll(images);
        }
        return m;
    }

    public static ChatMessage assistant(String text) {
        return new ChatMessage("assistant", text);
    }

    public static ChatMessage tool(String toolUseId, String text) {
        ChatMessage m = new ChatMessage("tool", text);
        m.toolUseId = toolUseId;
        return m;
    }

    public boolean hasToolCalls() {
        return toolCalls != null && !toolCalls.isEmpty();
    }

    /** 全口径字符数：含 tool_calls 的 arguments 与图片 dataURL（红线 4）。 */
    public int chars() {
        int n = textChars();
        for (String img : images) {
            n += img == null ? 0 : img.length();
        }
        return n;
    }

    /** 文本口径字符数（不含图片 dataURL）：图片按模型视觉上限折算固定 token，不按 base64 长度。 */
    public int textChars() {
        int n = content == null ? 0 : content.length();
        if (toolCalls != null) {
            for (ToolCall tc : toolCalls) {
                n += tc.name.length() + String.valueOf(tc.arguments).length();
            }
        }
        return n;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        if (toolUseId != null) {
            m.put("tool_use_id", toolUseId);
        }
        if (hasToolCalls()) {
            List<Map<String, Object>> calls = new ArrayList<>();
            for (ToolCall tc : toolCalls) {
                calls.add(tc.toMap());
            }
            m.put("tool_calls", calls);
        }
        if (!images.isEmpty()) {
            m.put("images", new ArrayList<>(images));
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    public static ChatMessage fromMap(Map<String, Object> m) {
        ChatMessage msg = new ChatMessage((String) m.get("role"), (String) m.get("content"));
        msg.toolUseId = (String) m.get("tool_use_id");
        Object calls = m.get("tool_calls");
        if (calls instanceof List<?> list) {
            for (Object o : list) {
                msg.toolCalls.add(ToolCall.fromMap((Map<String, Object>) o));
            }
        }
        if (m.get("images") instanceof List<?> imgs) {
            for (Object o : imgs) {
                if (o instanceof String s) {
                    msg.images.add(s);
                }
            }
        }
        return msg;
    }
}