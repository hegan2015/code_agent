package com.codeagent.tool;

import java.util.Map;

/**
 * 工具契约。新增工具只实现本接口 + 注册为 Bean，AgentLoop 零改动（架构红线 1 / §11）。
 */
public interface Tool {

    String name();

    /** JSON Schema，形如 {name, description, parameters}。 */
    Map<String, Object> spec();

    boolean readOnly();

    /** 结果字符上限，超限须显式告知总量与获取余量方法。 */
    default int resultLimit() {
        return 30_000;
    }

    /** 长耗时工具的独立超时；0 表示用宿主默认。 */
    default long timeoutMs() {
        return 0;
    }

    ToolResult execute(ToolContext ctx, Map<String, Object> args);
}