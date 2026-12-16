package com.codeagent.context;

import com.codeagent.agent.AgentSession;
import com.codeagent.llm.ChatModel;
import com.codeagent.llm.ChatResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * 摘要模型调用：按候选优先级依次回退，调用前不持有任何会话历史锁。
 * 失败不抛异常，由调用方降级为只做分级淘汰。
 */
final class SummaryInvoker {

    private static final Logger log = LoggerFactory.getLogger(SummaryInvoker.class);

    static final String SUMMARY_PROMPT = """
            你是编码会话压缩器。把下面的会话历史压缩成一段摘要，必须保留：
            1. 任务需求与硬约束（含用户明确的验收标准）
            2. 已读/已改文件的完整相对路径清单，以及每个文件改了什么
            3. 已做的技术决策及理由（尤其是被否决的方案）
            4. 用户明确的否决意见与纠正
            5. 未完成待办与下一步
            6. 已验证的结论（测试是否通过、命令实际输出）
            7. 输入末尾列出的用户硬约束、未完成任务台账（逐项保留 id/标题/状态/验收口径）与证据锚点（file:line #hash）必须原样保留，不得省略或改写
            丢弃：工具原始输出、过程性试错、已被覆盖的中间版本、寒暄。
            不要臆造未出现的信息。直接输出摘要正文。""";

    static final String MERGE_INSTRUCTION =
            "这是上一轮摘要，请与新淘汰内容合并为一份更新摘要，保留旧摘要中仍有效的决策/路径/待办，不得逐次丢失";

    record Outcome(String summary, ChatModel model, ChatResponse response, Exception error) {
        boolean succeeded() {
            return model != null && summary != null;
        }
    }

    Outcome invoke(AgentSession s, List<ChatModel> candidates, String prompt, String render, int outTokens) {
        ChatModel used = null;
        ChatResponse resp = null;
        Exception lastErr = null;
        for (ChatModel cand : candidates) {
            try {
                resp = cand.complete(prompt, render, outTokens);
                if (resp != null && resp.text != null) {
                    used = cand;
                    break;
                }
            } catch (Exception e) {
                lastErr = e;
                log.warn("compact summary fail session={} model={} msg={}", s.id, cand.name(), e.getMessage());
            }
        }
        if (used == null) {
            return new Outcome(null, null, null, lastErr);
        }
        return new Outcome(resp.text, used, resp, null);
    }
}
