package com.codeagent.agent;

import com.codeagent.llm.ChatModel;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.llm.ModelRouter;
import com.codeagent.permission.PermissionMode;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * auto 路由的会话内决策：选模、压缩辅助模型、失败剔除。
 * 抽出来是为了让 AgentLoop 的轮次编排不必和成本/窗口排序细节缠在一起。
 */
final class ModelSelector {

    private final ModelCatalog models;
    private final ModelRouter router;

    ModelSelector(ModelCatalog models, ModelRouter router) {
        this.models = models;
        this.router = router;
    }

    /**
     * auto 路由：先用窗口/Key/单价过滤候选，再按成本排序（有实测样本用实测均次），
     * 规划/探索、只读定位、修复阶段走能力档强模型，干活走默认强模型，累计金额过降档线再降到窗口够用的最便宜。
     */
    String resolveModel(AgentSession s, AgentEventListener out, int occupancy) {
        if (!ModelCatalog.AUTO.equals(s.modelName)) {
            s.lastModelUsed = s.modelName;
            s.extra.remove("auto_reason");
            return s.modelName;
        }
        boolean thinking = thinkingPhase(s);
        boolean repair = verifyFailed(s);
        boolean readOnly = s.mode == PermissionMode.READ_ONLY;
        String intentName = String.valueOf(s.extra.getOrDefault("turn_intent", ""));
        /* 问答同样走能力档：便宜模型会把「有没有/为什么」读成定义检索并草率收口，
           省下的钱不足以抵消返工。只有纯汇报允许最便宜档。 */
        boolean locate = "LOCATE".equals(intentName) || "VERIFY".equals(intentName)
                || "QUESTION".equals(intentName);
        boolean light = "REPORT".equals(intentName);
        Set<String> excluded = excludedModels(s);
        /* 会话内模型稳定：本轮首次选定的模型在后续轮直接复用，不再按成本重排抖动；
           规划/修复属于质量关键阶段，允许跳过固定重新取能力档。 */
        String pinned = s.extra.get("turn_pinned_model") instanceof String p ? p : null;
        if (!thinking && !repair && pinned != null && !excluded.contains(pinned)
                && windowFits(pinned, occupancy)) {
            String pinReason = s.extra.get("turn_pin_reason") instanceof String r
                    ? r : "本轮固定模型（会话内稳定）";
            if (!pinned.equals(s.lastModelUsed)) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("from", s.lastModelUsed);
                ev.put("to", pinned);
                ev.put("reason", "本轮固定模型（会话内稳定）：" + pinReason);
                out.onEvent("model_switch", ev);
            }
            s.lastModelUsed = pinned;
            s.extra.put("auto_reason", pinReason + "（本轮已固定，不再重排）");
            return pinned;
        }
        ModelRouter.Decision d = thinking
                ? router.routeStrong(s, occupancy, excluded)
                : repair ? router.routeRepair(s, occupancy, excluded)
                : (readOnly || locate) ? router.routeReadOnly(s, occupancy, excluded)
                : light ? router.routeLight(s, occupancy, excluded)
                : router.route(s, occupancy, excluded);
        if (!thinking && !repair && d.model() != null) {
            s.extra.put("turn_pinned_model", d.model());
            s.extra.put("turn_pin_reason", d.reason());
        }
        s.extra.put("auto_occupancy", occupancy);
        String name = d.model() == null ? models.strongDefault() : d.model();
        s.extra.put("auto_reason", d.reason());
        s.extra.put("auto_fallbacks", d.fallbacks());
        if (!name.equals(s.lastModelUsed)) {
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("from", s.lastModelUsed);
            ev.put("to", name);
            ev.put("reason", d.reason());
            out.onEvent("model_switch", ev);
        }
        s.lastModelUsed = name;
        return name;
    }

    /** 压缩/摘要是纯文本活，不必占用强模型额度；候选取不到时用主模型。 */
    ChatModel compactionModel(AgentSession s, ChatModel main, int occupancy) {
        if (!ModelCatalog.AUTO.equals(s.modelName)) {
            return main;
        }
        try {
            return models.get(router.auxModel(s, occupancy, s.lastModelUsed, excludedModels(s)));
        } catch (RuntimeException e) {
            return main;
        }
    }

    /** 本轮内把失败模型剔出候选，下一轮自然换到剩下的候选；无候选时回退强模型。 */
    @SuppressWarnings("unchecked")
    void excludeModel(AgentSession s, AgentEventListener out, String failed, String why) {
        Set<String> excluded = (Set<String>) s.extra.computeIfAbsent("auto_excluded",
                k -> ConcurrentHashMap.newKeySet());
        if (!excluded.add(failed)) {
            return;
        }
        int occupancy = s.extra.get("auto_occupancy") instanceof Number n ? n.intValue() : 0;
        List<String> remaining = router.candidates(s, occupancy, excluded).stream()
                .map(ModelRouter.Candidate::name).toList();
        ModelRouter.Decision next = thinkingPhase(s)
                ? router.routeStrong(s, occupancy, excluded)
                : verifyFailed(s) ? router.routeRepair(s, occupancy, excluded)
                : s.mode == PermissionMode.READ_ONLY
                ? router.routeReadOnly(s, occupancy, excluded)
                : router.route(s, occupancy, excluded);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("failed", failed);
        ev.put("reason", why);
        ev.put("remaining", remaining);
        ev.put("next", next.model() == null ? models.strongDefault() : next.model());
        ev.put("note", next.model() == null ? "无可用候选，回退默认强模型" : next.reason());
        out.onEvent("model_switch", ev);
    }

    /** 规划/探索是决定后续全部动作质量的环节：能力优先，不按成本选模型。 */
    private static boolean thinkingPhase(AgentSession s) {
        return s.mode == PermissionMode.PLAN
                || "explore".equals(s.subagentType) || "plan".equals(s.subagentType);
    }

    /** 本轮验证未通过 → 修复阶段固定用能力档模型，避免在降档后反复修坏。 */
    private static boolean verifyFailed(AgentSession s) {
        return Boolean.TRUE.equals(s.extra.get("verify_failed_turn"));
    }

    /** 固定模型复用前的窗口校验：占用上涨后仍放得下才算可复用。 */
    private boolean windowFits(String name, int occupancy) {
        try {
            int window = models.get(name).contextWindow();
            return window <= 0 || occupancy * 1.2d <= window;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static Set<String> excludedModels(AgentSession s) {
        Object o = s.extra.get("auto_excluded");
        return o instanceof Set<?> set ? new LinkedHashSet<>((Set<String>) set)
                : new LinkedHashSet<>();
    }
}
