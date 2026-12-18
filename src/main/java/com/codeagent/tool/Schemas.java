package com.codeagent.tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 工具 JSON Schema 构建辅助：统一 name/description/parameters 结构。 */
public final class Schemas {

    private Schemas() {
    }

    public static Map<String, Object> spec(String name, String description, Map<String, Object> properties,
                                           List<String> required) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", properties);
        params.put("required", required);
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("name", name);
        s.put("description", description);
        s.put("parameters", params);
        return s;
    }

    public static Map<String, Object> prop(String type, String description) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("description", description);
        return m;
    }

    public static Map<String, Object> props(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }
}
