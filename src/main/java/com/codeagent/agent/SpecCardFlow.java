package com.codeagent.agent;

import com.codeagent.llm.ChatMessage;
import com.codeagent.question.QuestionHost;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.builtin.TaskLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 规格确认卡流程：触发判定、问询、验收命令写台账与规格产物落盘。 */
final class SpecCardFlow {

    private static final Logger log = LoggerFactory.getLogger(SpecCardFlow.class);
    private static final Pattern ACCEPTANCE_CMD = Pattern.compile(
            "(?i)(?:\\bmvnw?\\b|\\bgradlew?\\b|\\bnpm\\b|\\bpnpm\\b|\\byarn\\b|\\bpytest\\b"
                    + "|\\bgo test\\b|\\bjavac\\b|\\bcurl\\b|\\bmake\\b)");
    private static final Pattern FILE_PATH = Pattern.compile(
            "[\\w./-]+\\.[A-Za-z0-9]{1,8}\\b");
    private static final Pattern BROAD_CHANGE = Pattern.compile(
            "所有|全部|统一|批量|全仓|整个项目|各处|各调用点");
    /** 用户明确只要分析/方案时的止损措辞：这类原话不弹规格确认卡。 */
    private static final Pattern ANALYSIS_SKIP = Pattern.compile(
            "(?s).*(先分析|只分析|先给方案|只给方案|出个方案|给个方案|不要动工|先不要|暂时不要"
                    + "|只讨论|别改|不要改|不改代码|先规划|先评估|评估一下|先调研|可行性).*");
    /** 规格卡只对含明确写动作的原话触发，避免「优化/调整」这类模糊措辞也弹卡。 */
    private static final Pattern WRITE_ACTION = Pattern.compile(
            "(?s).*(改|修复|实现|新增|添加|删除|移除|重构|重命名|迁移).*");

    private final ObjectProvider<QuestionHost> questionHost;
    private final SessionEventBus bus;

    SpecCardFlow(ObjectProvider<QuestionHost> questionHost, SessionEventBus bus) {
        this.questionHost = questionHost;
        this.bus = bus;
    }

    /** 保守触发：模型已自述编辑计划、原话含明确写动作、未给验收命令，且从原话能看出改动面 ≥3 文件。 */
    static boolean needsSpecConfirmation(String text, TurnPlan.Kind kind) {
        if (kind != TurnPlan.Kind.EDIT || text == null || text.isBlank()) {
            return false;
        }
        if (ANALYSIS_SKIP.matcher(text).find() || !WRITE_ACTION.matcher(text).find()) {
            return false;
        }
        if (ACCEPTANCE_CMD.matcher(text).find()) {
            return false;
        }
        Set<String> paths = new LinkedHashSet<>();
        Matcher m = FILE_PATH.matcher(text);
        while (m.find()) {
            String p = m.group();
            if (!p.startsWith("http")) {
                paths.add(p);
            }
        }
        if (paths.size() >= 3) {
            return true;
        }
        if (!BROAD_CHANGE.matcher(text).find()) {
            return false;
        }
        return paths.size() >= 2 || text.matches("(?s).*(调用点|所有引用|全仓|整个项目|各处).*");
    }

    /** 规格卡选项文字里提取验收命令（括号前部分）；识别不出可执行命令返回 null。 */
    static String extractVerifyCommand(String label) {
        if (label == null || label.isBlank()) {
            return null;
        }
        String cmd = label.split("[（(]", 2)[0].strip();
        return cmd.isEmpty() || !ACCEPTANCE_CMD.matcher(cmd).find() ? null : cmd;
    }

    /** 首轮编辑规格卡；返回非 null 表示本轮应中断（用户打断提问）。 */
    String maybeAskSpecCard(TurnState t, String userText, TurnPlan.Kind kind, AgentEventListener out) {
        AgentSession s = t.s;
        if (!needsSpecConfirmation(userText, kind)) {
            return null;
        }
        if (!s.mode.writesAllowed()) {
            return null;
        }
        if (s.extra.putIfAbsent("spec_card_asked", Boolean.TRUE) != null) {
            return null;
        }
        QuestionHost host = questionHost.getIfAvailable();
        if (host == null) {
            return null;
        }
        Map<String, Object> scope = specQuestion("这次改动预计涉及多个文件，执行范围按哪种？", "改动范围",
                List.of(new String[]{"最小必要改动", "只改必须改的文件，不顺手重构"},
                        new String[]{"覆盖所有调用点", "调用方与相关测试一起同步，改动面更大"},
                        new String[]{"先改一个文件给我看", "验证方向后再继续，返工风险最低"}));
        Map<String, Object> verify = specQuestion("完成后用哪条命令验收？", "验收方式",
                List.of(new String[]{"./mvnw test（全量测试）", "跑全量单测，最稳但慢"},
                        new String[]{"./mvnw -q compile（仅编译）", "只验证能编过，最快"},
                        new String[]{"先不验收，改完再说", "未验证的项不能标记完成，风险最高"}));
        long askStarted = System.currentTimeMillis();
        QuestionHost.Outcome o = host.ask(s, List.of(scope, verify));
        s.askWaitMs.addAndGet(System.currentTimeMillis() - askStarted);
        s.extra.merge("spec_cards_asked", 1,
                (a, b) -> ((Number) a).intValue() + ((Number) b).intValue());
        if ("interrupted".equals(o.status())) {
            return "interrupted";
        }
        if (!"answered".equals(o.status())) {
            log.info("spec card {} session={}", o.status(), s.id);
            return null;
        }
        String scopePick = pick(o.answers(), 0, "最小必要改动");
        String verifyPick = pick(o.answers(), 1, "未指定（完成后如实标注是否验证）");
        String verifyCmd = extractVerifyCommand(verifyPick);
        if (verifyCmd != null) {
            s.extra.put("default_acceptance", verifyCmd);
        }
        String seeded = verifyCmd == null ? "" : seedLedgerAcceptance(t, verifyCmd);
        s.history.add(ChatMessage.user("[规格确认] 用户已确认本轮编辑规格：\n- 范围：" + scopePick
                + "\n- 验收：" + verifyPick
                + (seeded.isBlank() ? "" : "\n- 宿主：" + seeded)
                + "\n按此执行；验收命令写进台账 acceptance，无法验证的要如实标注「未验证」。"));
        // 规格落盘成可审阅产物：确认卡不再只是对话里的一段文字
        String specFile = writeSpecArtifact(s, scopePick, verifyPick, verifyCmd, t.ledger());
        Map<String, Object> specPayload = new LinkedHashMap<>();
        specPayload.put("scope", scopePick);
        specPayload.put("verify", verifyPick);
        specPayload.put("round", 0);
        if (specFile != null) {
            specPayload.put("spec_file", specFile);
            s.extra.put("spec_file", specFile);
        }
        bus.emit(s.id, "spec_card", specPayload);
        return null;
    }

    /** 把已确认的规格写成 .codeagent/specs/<session>-r<round>.md，作为可审阅、可回放的交付凭据。 */
    private static String writeSpecArtifact(AgentSession s, String scope, String verify, String command,
                                            TaskLedger.Ledger led) {
        try {
            Path dir = s.workspace.resolve(".codeagent").resolve("specs");
            Files.createDirectories(dir);
            Path file = dir.resolve(s.id + "-r" + s.rounds.get() + ".md");
            StringBuilder sb = new StringBuilder();
            sb.append("# 本轮编辑规格\n\n");
            sb.append("- 会话：").append(s.id).append('\n');
            sb.append("- 范围：").append(scope).append('\n');
            sb.append("- 验收：").append(verify).append('\n');
            if (command != null) {
                sb.append("- 验收命令：`").append(command).append("`\n");
            }
            sb.append("- 生成时间：").append(Instant.now()).append('\n');
            sb.append("\n## 台账\n\n");
            for (Map<String, Object> t : led.tasks()) {
                sb.append("- [").append(t.get("status")).append("] ")
                        .append(t.get("id")).append(' ').append(t.get("content"));
                String acceptance = String.valueOf(t.getOrDefault("acceptance", "")).trim();
                if (!acceptance.isBlank()) {
                    sb.append("（验收：").append(acceptance).append("）");
                }
                sb.append('\n');
            }
            Files.writeString(file, sb.toString());
            return file.toString();
        } catch (Exception e) {
            log.warn("spec artifact fail session={} msg={}", s.id, e.getMessage());
            return null;
        }
    }

    /** 验收契约闭环：规格卡确认的验收命令写进台账；台账为空时补一条占位任务，避免验收只停在口头。 */
    private String seedLedgerAcceptance(TurnState turn, String command) {
        AgentSession s = turn.s;
        try {
            TaskLedger.Ledger led = turn.ledger();
            boolean active = led.tasks().stream().anyMatch(t -> {
                String st = String.valueOf(t.get("status"));
                return !"dropped".equals(st) && !"completed".equals(st);
            });
            if (active) {
                return "";
            }
            ToolContext ctx = new ToolContext(s, s.workspace, s.additionalDirectories);
            Map<String, Object> op = new LinkedHashMap<>();
            op.put("op", "add");
            op.put("content", "完成本轮改动并按验收命令验证");
            op.put("acceptance", command);
            TaskLedger.apply(ctx, List.of(op));
            turn.syncLedger();
            return "已按确认的验收命令建立台账项（acceptance=" + command
                    + "），完成后须先用 VerifyItem 跑通才能标 completed。";
        } catch (Exception e) {
            log.warn("seed ledger acceptance fail session={} msg={}", s.id, e.getMessage());
            return "";
        }
    }

    static Map<String, Object> specQuestion(String question, String header, List<String[]> options) {
        List<Map<String, Object>> opts = new ArrayList<>();
        for (String[] o : options) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", o[0]);
            m.put("description", o[1]);
            opts.add(m);
        }
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("question", question);
        q.put("header", header);
        q.put("multi_select", false);
        q.put("options", opts);
        return q;
    }

    static String pick(List<Map<String, Object>> answers, int idx, String fallback) {
        if (answers == null || idx >= answers.size() || answers.get(idx) == null) {
            return fallback;
        }
        Map<String, Object> a = answers.get(idx);
        String other = a.get("other") instanceof String s && !s.isBlank() ? s.strip() : null;
        if (other != null) {
            return other;
        }
        if (a.get("selected") instanceof List<?> l && !l.isEmpty()) {
            return String.valueOf(l.get(0));
        }
        return fallback;
    }
}
