package com.codeagent.agent;

import java.util.List;
import java.util.Locale;

/**
 * 本轮执行计划由模型在首轮用 TurnPlan 工具自述（goal / kind / evidence_plan / write_needed）。
 * 宿主只保留两类显式短命令的抢占（提交、汇报），其余语义判断不再用关键词表——
 * 关键词只能给一个标签，而「有没有/确认一下」这类问题需要的是可测命题与运行时证据。
 */
public final class TurnPlan {

    public enum Kind { LOCATE, QUESTION, VERIFY, ANALYZE, EDIT, COMMIT, REPORT, OTHER }

    public static final String KIND = "turn_plan_kind";
    public static final String GOAL = "turn_plan_goal";
    public static final String EVIDENCE = "turn_plan_evidence";
    public static final String WRITE_NEEDED = "turn_plan_write_needed";
    public static final String LATCH = "turn_latch";

    private TurnPlan() {
    }

    /** 只识别有外部副作用、必须由宿主抢先接管的短命令；其余返回 OTHER 交给模型自述。 */
    public static Kind latch(String text) {
        return switch (AgentLoop.classifyTurn(text)) {
            case "commit" -> Kind.COMMIT;
            case "report" -> Kind.REPORT;
            default -> Kind.OTHER;
        };
    }

    public static Kind parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Kind.OTHER;
        }
        try {
            return Kind.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return Kind.OTHER;
        }
    }

    /** 模型本轮是否已声明过计划。 */
    public static Kind declared(AgentSession s) {
        Object v = s.extra.get(KIND);
        return v == null ? null : parse(String.valueOf(v));
    }

    /** 当前生效计划：模型声明优先，其次宿主抢占，最后 OTHER。 */
    public static Kind current(AgentSession s) {
        Kind k = declared(s);
        return k != null ? k : parse(String.valueOf(s.extra.get(LATCH)));
    }

    public static void clear(AgentSession s) {
        s.extra.remove(KIND);
        s.extra.remove(GOAL);
        s.extra.remove(EVIDENCE);
        s.extra.remove(WRITE_NEEDED);
    }

    public static void declare(AgentSession s, Kind kind, String goal, List<String> evidence,
                               boolean writeNeeded) {
        s.extra.put(KIND, kind.name());
        if (goal != null && !goal.isBlank()) {
            s.extra.put(GOAL, goal.strip());
        }
        if (evidence != null && !evidence.isEmpty()) {
            s.extra.put(EVIDENCE, List.copyOf(evidence));
        }
        s.extra.put(WRITE_NEEDED, writeNeeded);
    }

    /**
     * 工具预算只约束机械收尾轮。定位/问答/行为验证不设次数上限——它们靠「无新证据」止损
     * （重复调用检测 + 连续无进展闸门），按次数硬摘会在探针没跑完时打断取证。
     */
    public static int budget(Kind kind) {
        return switch (kind) {
            case ANALYZE -> 40;
            case COMMIT -> 20;
            case REPORT -> 2;
            default -> -1;
        };
    }

    /** 汇报/分析轮只给只读工具。 */
    public static boolean reportOnly(Kind kind) {
        return kind == Kind.REPORT || kind == Kind.ANALYZE;
    }

    /** 预算耗尽时的收尾口径：非编辑轮用汇报式收敛。 */
    public static boolean closingAsReport(Kind kind) {
        return kind != Kind.EDIT && kind != Kind.COMMIT && kind != Kind.OTHER;
    }

    public static String label(Kind kind) {
        return switch (kind) {
            case REPORT -> "汇报";
            case COMMIT -> "提交/推送";
            case LOCATE -> "定位";
            case QUESTION -> "问答";
            case VERIFY -> "行为验证";
            case ANALYZE -> "分析/方案";
            case EDIT -> "编辑";
            case OTHER -> "本轮";
        };
    }
}
