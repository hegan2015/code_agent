package com.codeagent.tool.builtin;

import com.codeagent.question.QuestionHost;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 结构化提问卡：方向性取舍让用户点选，而不是在正文里列 A/B 文字。
 * 读工具属性（不触发权限询问），但独占执行（不能与并行只读工具同时跑）。
 */
@Component
public class AskUserQuestionTool implements Tool {

    public static final int MAX_QUESTIONS = 4;
    public static final int MAX_OPTIONS = 4;
    public static final int MIN_OPTIONS = 2;

    private final QuestionHost host;

    public AskUserQuestionTool(QuestionHost host) {
        this.host = host;
    }

    @Override
    public String name() {
        return "AskUserQuestion";
    }

    @Override
    public Map<String, Object> spec() {
        Map<String, Object> option = Schemas.props(
                "label", Schemas.prop("string", "选项名，简短可点选（不超过 40 字）"),
                "description", Schemas.prop("string", "一句话说明该选项的代价/结果，帮助用户决策"));
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("type", "array");
        options.put("description", "2-4 个互斥选项");
        options.put("items", option);
        Map<String, Object> question = Schemas.props(
                "question", Schemas.prop("string", "要用户拍板的问题，一句话说清"),
                "header", Schemas.prop("string", "卡片短标题（不超过 12 字）"),
                "multi_select", Schemas.prop("boolean", "是否允许多选，缺省 false"),
                "options", options);
        Map<String, Object> questions = new LinkedHashMap<>();
        questions.put("type", "array");
        questions.put("description", "1-4 个问题，一次问完");
        questions.put("items", question);
        return Schemas.spec(name(),
                "向用户展示可点选的选择卡并等待作答。仅用于你无法自行决定的方向性取舍："
                        + "不同做法返工成本高、涉及用户偏好/对外行为/不可逆取舍。"
                        + "禁止用它做流程确认（「要我继续吗」「可以开始吗」），也禁止问代码/配置里能查到的事实。"
                        + "每个选项必须给出 label 与 description，首选项即推荐项；问题一次问完（1-4 个）。"
                        + "限流：每轮最多 1 张、每会话最多 2 张，超限会直接返回「按默认方案继续」。"
                        + "用户作答后你会收到逐题结果；超时（默认 90 秒）按各题首选项继续并在正文说明。",
                Schemas.props("questions", questions), List.of("questions"));
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public boolean exclusive() {
        return true;
    }

    /** 等待作答远长于普通工具；宿主自身按 CA_QUESTION_TIMEOUT_MS 收口，这里只防线程泄漏。 */
    @Override
    public long timeoutMs() {
        return 6 * 60 * 60 * 1000L;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object raw = args.get("questions");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return ToolResult.fail("缺少参数 questions（至少 1 个问题）。");
        }
        if (list.size() > MAX_QUESTIONS) {
            return ToolResult.fail("问题最多 " + MAX_QUESTIONS + " 个，收到 " + list.size() + " 个。请合并后再问一次。");
        }
        List<Map<String, Object>> questions = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (!(item instanceof Map<?, ?> m)) {
                return ToolResult.fail("questions[" + i + "] 必须是对象，含 question 与 options。");
            }
            String error = normalizeQuestion(i, m, questions);
            if (error != null) {
                return ToolResult.fail(error);
            }
        }
        if (ctx.session != null) {
            int perTurn = envInt("CA_ASK_CARDS_PER_TURN", 1);
            int perSession = envInt("CA_ASK_CARDS_PER_SESSION", 2);
            if (perTurn > 0 && ctx.session.turnAskCards.get() >= perTurn) {
                return ToolResult.ok("[提问卡限流] 本轮已用过提问卡，不再打扰用户。"
                        + "直接按默认方案继续，用 RecordAssumption 记录你采用的假设并在正文一句话说明。");
            }
            if (perSession > 0 && ctx.session.sessionAskCards.get() >= perSession) {
                return ToolResult.ok("[提问卡限流] 本会话提问卡已用完（" + perSession + " 张），不再打扰用户。"
                        + "直接按默认方案继续，用 RecordAssumption 记录你采用的假设并在正文一句话说明。");
            }
            ctx.session.turnAskCards.incrementAndGet();
            ctx.session.sessionAskCards.incrementAndGet();
        }
        long t0 = System.currentTimeMillis();
        QuestionHost.Outcome outcome;
        try {
            outcome = host.ask(ctx.session, questions);
        } finally {
            if (ctx.session != null) {
                ctx.session.askWaitMs.addAndGet(System.currentTimeMillis() - t0);
            }
        }
        return switch (outcome.status()) {
            case "answered" -> ToolResult.ok(renderAnswers(questions, outcome.answers()));
            case "timeout" -> ToolResult.ok(renderAnswers(questions, outcome.answers())
                    + "\n[提问超时] " + (outcome.note() == null ? "用户未在时限内作答" : outcome.note())
                    + "。不要再提问：按首选项推进，并在正文用一句话说明这是超时默认。");
            case "interrupted" -> ToolResult.fail("用户中断了本轮，提问未作答。不要继续施工，等待新的用户输入。");
            case "headless" -> ToolResult.fail("当前无交互宿主（Headless），无法向用户提问。"
                    + "请用 RecordAssumption 记录你的默认假设并继续；确实无法继续时输出阻塞卡。");
            default -> ToolResult.fail("提问通道失败：" + (outcome.note() == null ? "未知原因" : outcome.note())
                    + "。信息足够就按默认方案继续，不要原地重试。");
        };
    }

    private static int envInt(String key, int fallback) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private String normalizeQuestion(int index, Map<?, ?> m, List<Map<String, Object>> out) {
        String prefix = "questions[" + index + "]";
        Object q = m.get("question");
        if (!(q instanceof String question) || question.isBlank()) {
            return prefix + " 缺少非空 question。";
        }
        question = clamp(question.trim(), 300);
        String header = m.get("header") instanceof String h && !h.isBlank() ? clamp(h.trim(), 24) : "";
        boolean multi = Boolean.TRUE.equals(m.get("multi_select"))
                || "true".equalsIgnoreCase(String.valueOf(m.get("multi_select")));
        Object op = m.get("options");
        if (!(op instanceof List<?> options) || options.size() < MIN_OPTIONS) {
            return prefix + " 至少需要 " + MIN_OPTIONS + " 个 options。";
        }
        if (options.size() > MAX_OPTIONS) {
            return prefix + " 最多 " + MAX_OPTIONS + " 个 options，收到 " + options.size() + " 个。";
        }
        List<Map<String, Object>> normalized = new ArrayList<>();
        Set<String> labels = new LinkedHashSet<>();
        for (Object o : options) {
            if (!(o instanceof Map<?, ?> om)) {
                return prefix + " 的 options 每项必须是对象，含 label。";
            }
            Object l = om.get("label");
            if (!(l instanceof String label) || label.isBlank()) {
                return prefix + " 的选项缺少非空 label。";
            }
            label = clamp(label.trim(), 80);
            if (!labels.add(label)) {
                return prefix + " 的选项 label 重复：" + label + "。每个选项必须可区分。";
            }
            String description = om.get("description") instanceof String d ? clamp(d.trim(), 240) : "";
            Map<String, Object> opt = new LinkedHashMap<>();
            opt.put("label", label);
            opt.put("description", description);
            normalized.add(opt);
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("question", question);
        item.put("header", header);
        item.put("multi_select", multi);
        item.put("options", normalized);
        out.add(item);
        return null;
    }

    private static String renderAnswers(List<Map<String, Object>> questions, List<Map<String, Object>> answers) {
        Map<Integer, Map<String, Object>> byIndex = new LinkedHashMap<>();
        if (answers != null) {
            for (int i = 0; i < answers.size(); i++) {
                byIndex.put(i, answers.get(i));
            }
        }
        StringBuilder sb = new StringBuilder("[用户已作答]\n");
        for (int i = 0; i < questions.size(); i++) {
            Map<String, Object> q = questions.get(i);
            Map<String, Object> a = byIndex.get(i);
            List<String> selected = a == null || !(a.get("selected") instanceof List<?> l)
                    ? List.of() : l.stream().map(String::valueOf).toList();
            String other = a == null || !(a.get("other") instanceof String s) || s.isBlank() ? null : s;
            List<String> parts = new ArrayList<>(selected);
            if (other != null) {
                parts.add("其他：" + other);
            }
            sb.append(i + 1).append(". ").append(q.get("question"))
                    .append(" → ").append(parts.isEmpty() ? "（未选择）" : String.join("、", parts)).append('\n');
        }
        return sb.toString().stripTrailing();
    }

    private static String clamp(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }
}
