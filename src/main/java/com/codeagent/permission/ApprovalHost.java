package com.codeagent.permission;

import com.codeagent.agent.AgentSession;

import java.util.Map;

/** 内核唯一的审批出口。Headless 实现直接 deny（红线 3）。 */
public interface ApprovalHost {

    Outcome request(AgentSession session, String tool, Map<String, Object> args, String reason, String detail);

    /** decision 只有 allow/deny；by 标明裁决来源。by != user* 且 allow 是非法组合。 */
    record Outcome(String decision, String by, String scope, String reason) {

        public Outcome {
            if (!"allow".equals(decision) && !"deny".equals(decision)) {
                throw new IllegalArgumentException("审批终态只能是 allow/deny，收到 " + decision);
            }
            if ("allow".equals(decision) && by != null && !by.startsWith("user")) {
                throw new IllegalStateException("非法组合：无人批准却放行（by=" + by + "）");
            }
        }

        public boolean allowed() {
            return "allow".equals(decision);
        }
    }
}