package com.codeagent.tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 工具回执。错误必须可行动、结果必须带证据（详细设计 §1.0）。 */
public class ToolResult {
    public static final int MAX_CHANGE_CHARS = 1_000_000;

    public boolean ok;
    public String text;
    public boolean truncated;
    public Map<String, Object> change;
    /** 多文件工具（如 RenameSymbol）的逐文件改动清单；单个 change 字段仍保留首个文件。 */
    public List<Map<String, Object>> changes;
    public List<Map<String, Object>> images;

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

    public ToolResult change(String path, String kind, String before, String after) {
        return change(path, kind, before, after,
                before != null && before.length() > MAX_CHANGE_CHARS,
                after != null && after.length() > MAX_CHANGE_CHARS);
    }

    public ToolResult change(String path, String kind, String before, String after,
                             boolean beforeTruncated, boolean afterTruncated) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("path", path);
        c.put("kind", kind);
        c.put("before", before != null && before.length() <= MAX_CHANGE_CHARS ? before : null);
        c.put("after", after != null && after.length() <= MAX_CHANGE_CHARS ? after : null);
        c.put("before_truncated", beforeTruncated);
        c.put("after_truncated", afterTruncated);
        this.change = c;
        return this;
    }

    /** 多文件改动的轻量登记（只记路径与类型，不带全文，避免大 payload）。 */
    public ToolResult touch(String path, String kind) {
        if (changes == null) {
            changes = new ArrayList<>();
        }
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("path", path);
        c.put("kind", kind);
        changes.add(c);
        return this;
    }

    /** 图片产物（截图等）：url 由宿主受控端点提供，界面按 url 渲染。 */
    public ToolResult image(String name, String url, String alt) {
        if (this.images == null) {
            this.images = new ArrayList<>();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("url", url);
        m.put("alt", alt == null ? name : alt);
        this.images.add(m);
        return this;
    }
}