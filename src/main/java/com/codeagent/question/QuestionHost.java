package com.codeagent.question;

import com.codeagent.agent.AgentSession;

import java.util.List;
import java.util.Map;

/** 结构化提问宿主：把方向性取舍做成卡片让用户选，而不是在正文里列选项。 */
public interface QuestionHost {

    /**
     * 阻塞等待用户作答。questions 已由工具侧校验为规范结构：
     * [{question, header, multi_select, options:[{label, description}]}]。
     */
    Outcome ask(AgentSession session, List<Map<String, Object>> questions);

    /** status: answered | timeout | interrupted | headless | error。 */
    record Outcome(String status, String by, List<Map<String, Object>> answers, String note) {

        public boolean answered() {
            return "answered".equals(status);
        }
    }
}
