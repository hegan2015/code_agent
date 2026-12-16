package com.codeagent.agent;

import com.codeagent.llm.ChatModel;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.llm.ModelRouter;
import com.codeagent.permission.PermissionMode;
import com.codeagent.tool.builtin.Requirements;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * auto 路由的会话内决策：选模、压缩辅助模型候选、失败剔除。
 * 抽出来是为了让 AgentLoop 的轮次编排不必和成本/窗口排序细节缠在一起。
 */
final class ModelSelector {

    private static final Logger log = LoggerFactory.getLogger(ModelSelector.class);

    /** 宽泛改动措辞：与 AgentLoop 的 BROAD_CHANGE 同口径，但独立自带一份，避免反向依赖编排层。 */
    private static final Pattern BROAD_CHANGE = Pattern.compile(
            "所有|全部|统一|批量|全仓|整个项目|各处|各调用点");
    private static final Pattern FILE_PATH = Pattern.compile(
            "[\\w./-]+\\.[A-Za-z0-9]{1,8}\\b");

    private final ModelCatalog models;
    private final ModelRouter router;

    ModelSelector(ModelCatalog models, ModelRouter router) {
        this.models = models;
        this.router = router;
    }

    /**
     * auto 路由：先用窗口/Key/单价过滤候选，再按成本排序（有实测样本用实测均次）。
     * 规划/探索、只读定位、修复与宽泛编辑走能力档（不参与金额降档）；问答/汇报与
     * 单文件干活轮便宜档起步，调用失败换下一候选，验收失败下一轮走修复档升级。
     */
    String resolveModel(AgentSession s, AgentEventListener out, int occupancy) {
        if (!ModelCatalog.AUTO.equals(s.modelName)) {
            s.lastModelUsed = s.modelName;
            s.extra.remove("auto_reason");
            return s.modelName;
        }
        /* 第二意见：验证连续失败/回答含糊时用能力档重新评估，覆盖本轮固定模型，只消费一次。 */
        Object pendingOpinion = s.extra.remove("second_opinion_pending");
        if (pendingOpinion instanceof String opinionReason && !opinionReason.isBlank()) {
            String picked = secondOpinion(s, out, occupancy, opinionReason);
            if (picked != null) {
                return picked;
            }
        }
        boolean thinking = thinkingPhase(s);
        boolean repair = verifyFailed(s);
        Set<String> excluded = excludedModels(s);
        /* 会话内模型稳定：本轮首次选定的模型在后续轮直接复用，不再按成本重排抖动；
           规划/修复/证据不足升级属于质量关键阶段，允许跳过固定重新取能力档。 */
        String pinned = s.extra.get("turn_pinned_model") instanceof String p ? p : null;
        if (!thinking && !repair && !escalated(s) && pinned != null && !excluded.contains(pinned)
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
        ModelRouter.Decision d = decide(s, occupancy, excluded);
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

    /** 第二意见选模：走能力档并固定住，事件里标明触发原因与是否实际换模。 */
    private String secondOpinion(AgentSession s, AgentEventListener out, int occupancy, String trigger) {
        try {
            ModelRouter.Decision d = router.routeStrong(s, occupancy, excludedModels(s));
            String name = d.model() == null ? models.strongDefault() : d.model();
            if (name == null || name.isBlank()) {
                return null;
            }
            String from = s.lastModelUsed;
            String why = "第二意见（" + trigger + "）→ " + d.reason();
            s.extra.put("auto_reason", why);
            s.extra.put("auto_fallbacks", d.fallbacks());
            s.extra.put("turn_pinned_model", name);
            s.extra.put("turn_pin_reason", why);
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("from", from);
            ev.put("to", name);
            ev.put("reason", why);
            ev.put("trigger", trigger);
            ev.put("changed", from != null && !from.equals(name));
            if (out != null) {
                out.onEvent("second_opinion", ev);
            }
            s.lastModelUsed = name;
            return name;
        } catch (RuntimeException e) {
            log.debug("model route fail session={} msg={}", s.id, e.getMessage());
            return null;
        }
    }

    /**
     * 本轮选模的单一决策点。问答默认成本优先（便宜模型 + 宿主证据包足以作答），
     * 只有宿主判定证据不足（escalate_turn）才升到能力档；定位/验证/规划仍能力优先。
     * 多文件/宽泛编辑也走能力优先：便宜模型在大范围改动里漏改、改坏调用点的返工成本高于差价；
     * 单文件小改仍成本优先。
     */
    private ModelRouter.Decision decide(AgentSession s, int occupancy, Set<String> excluded) {
        String intentName = String.valueOf(s.extra.getOrDefault("turn_intent", ""));
        boolean question = "QUESTION".equals(intentName);
        boolean locate = "LOCATE".equals(intentName) || "VERIFY".equals(intentName);
        boolean light = "REPORT".equals(intentName);
        return thinkingPhase(s)
                ? router.routeStrong(s, occupancy, excluded)
                : verifyFailed(s) ? router.routeRepair(s, occupancy, excluded)
                : (locate || (question && escalated(s)))
                ? router.routeReadOnly(s, occupancy, excluded)
                : (question || light) ? router.routeLight(s, occupancy, excluded)
                : broadEdit(s) ? router.routeEdit(s, occupancy, excluded)
                : router.route(s, occupancy, excluded);
    }

    /**
     * 多文件/宽泛改动判定：只用会话内拿得到的信号——改动文件快照、需求原文档案
     * （压缩删历史后仍在）与模型自述目标。措辞命中或多个文件路径即视为宽泛改动。
     */
    private static boolean broadEdit(AgentSession s) {
        if (s.turnFiles != null && s.turnFiles.size() >= 2) {
            return true;
        }
        String text = Requirements.since(s.workspace, s.id, s.turnStartRound)
                + "\n" + s.extra.getOrDefault(TurnPlan.GOAL, "");
        if (BROAD_CHANGE.matcher(text).find()) {
            return true;
        }
        Matcher m = FILE_PATH.matcher(text);
        Set<String> paths = new HashSet<>();
        while (m.find()) {
            paths.add(m.group());
        }
        return paths.size() >= 2;
    }

    /** 宿主在本轮内判定证据不足/回答含糊时的升级标记：只影响本轮剩余选模。 */
    private static boolean escalated(AgentSession s) {
        return Boolean.TRUE.equals(s.extra.get("escalate_turn"));
    }

    /**
     * 压缩/摘要的候选模型列表（按成本升序，健康度与窗口过滤由 router 负责）：
     * 与摘要生成共用同一口径，不再各自读 cheapModel；主模型放在最后兜底，
     * 调用方按顺序逐个尝试，失败换下一个。非 AUTO 或路由不可用时只返回主模型。
     */
    List<ChatModel> compactionCandidates(AgentSession s, ChatModel main, int occupancy) {
        List<ChatModel> out = new ArrayList<>();
        if (!ModelCatalog.AUTO.equals(s.modelName)) {
            if (main != null) {
                out.add(main);
            }
            return out;
        }
        try {
            Set<String> excluded = excludedModels(s);
            for (ModelRouter.Candidate c : router.candidates(s, occupancy, excluded)) {
                addCandidate(out, main, c.name());
            }
        } catch (RuntimeException e) {
            log.debug("model candidates route fail session={} msg={}", s.id, e.getMessage());
            // 路由异常时退回主模型
        }
        if (main != null && out.stream().noneMatch(m -> m.name().equals(main.name()))) {
            out.add(main);
        }
        return out;
    }

    private void addCandidate(List<ChatModel> out, ChatModel main, String name) {
        if (name == null || name.isBlank() || "local-stub".equals(name)) {
            return;
        }
        if (main != null && main.name().equals(name)) {
            return;
        }
        if (out.stream().anyMatch(m -> m.name().equals(name))) {
            return;
        }
        try {
            ChatModel m = models.get(name);
            if (m != null && !"local-stub".equals(m.name())) {
                out.add(m);
            }
        } catch (RuntimeException e) {
            log.debug("model candidate skip name={} msg={}", name, e.getMessage());
            // 单个候选不可用时跳过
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
        ModelRouter.Decision next = decide(s, occupancy, excluded);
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
            log.debug("model window check fail model={} msg={}", name, e.getMessage());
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
