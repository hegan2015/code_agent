package com.codeagent.agent;

import com.codeagent.index.TestMap;
import com.codeagent.llm.ChatMessage;
import com.codeagent.llm.ToolCall;
import com.codeagent.permission.PermissionMode;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolExecutor;
import com.codeagent.tool.ToolResult;
import com.codeagent.tool.builtin.Evidence;
import com.codeagent.tool.builtin.TaskLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AUTO 模式下宿主代跑验证与写前基线。
 * 两条链路共用 {@link #runAutoBash}：验证与基线走的是唯一执行入口，
 * 因此同样受权限/Hook/超时约束，而不是宿主另开一条旁路。
 */
final class AutoVerifier {

    private static final Logger log = LoggerFactory.getLogger(AutoVerifier.class);

    private final ToolExecutor executor;
    private final WorkspaceWriteGate writeGate;
    private final SessionEventBus bus;

    AutoVerifier(ToolExecutor executor, WorkspaceWriteGate writeGate, SessionEventBus bus) {
        this.executor = executor;
        this.writeGate = writeGate;
        this.bus = bus;
    }

    /**
     * 写前基线：AUTO 轮首次修改某文件前，先跑一次映射到该文件的回归测试，记录改动前的通过状态。
     * 后续 autoVerify 失败时用于区分「本次改坏」与「本来就坏」；CA_BASELINE_TESTS=0 可关闭。
     */
    void baselineIfNeeded(AgentSession s, ToolContext ctx, AgentEventListener out, int round,
                          List<ToolCall> calls) {
        if (!autoVerifyEnabled() || s.mode != PermissionMode.AUTO || s.toolsWithdrawn) {
            return;
        }
        String flag = System.getenv("CA_BASELINE_TESTS");
        if (flag != null && isOff(flag)) {
            return;
        }
        Map<String, Object> done = baselineDone(s);
        Set<String> commands = new HashSet<>();
        for (ToolCall c : calls) {
            if (!"WriteFile".equals(c.name) && !"EditFile".equals(c.name)) {
                continue;
            }
            if (!(c.arguments.get("path") instanceof String p) || p.isBlank() || done.putIfAbsent(p, Boolean.TRUE) != null) {
                continue;
            }
            if (TestMap.testsFor(s.workspace, p).isEmpty()) {
                continue;
            }
            String command = TestMap.verifyCommand(s.workspace, List.of(p));
            if (command == null || command.isBlank() || !commands.add(command)) {
                continue;
            }
            ToolResult r = runAutoBash(s, ctx, out, round, "baseline_", command);
            if (r == null) {
                return;
            }
            baselines(s).put(command, r.ok);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("round", round);
            payload.put("command", command);
            payload.put("ok", r.ok);
            bus.emit(s.id, "baseline_verify", payload);
        }
    }

    /**
     * AUTO 模式宿主代跑推荐验证命令（走唯一执行入口，因此同样受权限/Hook/超时约束）。
     * 返回是否通过；null 表示拿不到写锁未能运行，调用方退回文字提示。
     */
    Boolean autoVerify(AgentSession s, ToolContext ctx, AgentEventListener out, int round, String command) {
        long start = System.currentTimeMillis();
        ToolResult r = runAutoBash(s, ctx, out, round, "verify_", command);
        if (r == null) {
            return null;
        }
        long ms = System.currentTimeMillis() - start;
        log.info("auto verify session={} round={} ok={} duration_ms={} command={}",
                s.id, round, r.ok, ms, command);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("round", round);
        payload.put("command", command);
        payload.put("ok", r.ok);
        payload.put("duration_ms", ms);
        bus.emit(s.id, "verify_run", payload);
        if (r.ok) {
            s.extra.remove("verify_failed_turn");
        } else {
            s.extra.put("verify_failed_turn", Boolean.TRUE);
        }
        recordAutoEvidence(s, command, r.ok, r.text);
        Boolean baseline = baselines(s).get(command);
        s.history.add(ChatMessage.user(SystemPrompts.autoVerifyRan(command, r.ok, r.text, baseline)));
        return r.ok;
    }

    /** 宿主自动验证结果直接记为台账证据：模型之后标 completed 时 requireEvidence 能通过，不必重复跑命令。 */
    private void recordAutoEvidence(AgentSession s, String command, boolean ok, String output) {
        try {
            ToolContext ctx = new ToolContext(s, s.workspace, s.additionalDirectories);
            for (Map<String, Object> t : TaskLedger.load(s.workspace, s.id).tasks()) {
                if ("dropped".equals(String.valueOf(t.get("status")))) {
                    continue;
                }
                if (!command.strip().equals(String.valueOf(t.get("acceptance")).strip())) {
                    continue;
                }
                Evidence.record(ctx, String.valueOf(t.get("id")), command, ok, output);
            }
        } catch (Exception e) {
            log.warn("auto evidence record fail session={} msg={}", s.id, e.getMessage());
        }
    }

    /** 宿主代跑 Bash（验证/基线共用）：处理写锁、事件与 permission 链；拿不到写锁返回 null。 */
    private ToolResult runAutoBash(AgentSession s, ToolContext ctx, AgentEventListener out, int round,
                                   String prefix, String command) {
        ToolCall call = new ToolCall(prefix + shortId(), "Bash", new LinkedHashMap<>(
                Map.of("command", command, "timeout_ms", 180_000)));
        Map<String, Object> tc = new LinkedHashMap<>();
        tc.put("round", round);
        tc.put("tool_use_id", call.id);
        tc.put("name", call.name);
        tc.put("args", call.arguments);
        tc.put("auto", true);
        bus.emit(s.id, "tool_call", tc);
        boolean gateHeld = false;
        if (WorkspaceWriteGate.needsGate(s)) {
            if (!writeGate.acquire(s, bus)) {
                return null;
            }
            gateHeld = true;
        }
        try {
            return executor.execute(s, ctx, call, round, out);
        } finally {
            if (gateHeld) {
                writeGate.release(s);
            }
        }
    }

    /** CA_AUTO_VERIFY=0/false/off 可关闭 AUTO 模式下的自动验收，退回文字提示。 */
    static boolean autoVerifyEnabled() {
        String v = System.getenv("CA_AUTO_VERIFY");
        return v == null || !isOff(v);
    }

    private static boolean isOff(String flag) {
        return "0".equals(flag) || "false".equalsIgnoreCase(flag) || "off".equalsIgnoreCase(flag);
    }

    /** 本轮改动文件集合的指纹：路径 + mtime，用于判断「上次验证失败后是否又改过」。 */
    static String verifySignature(Path ws, List<Map<String, Object>> files) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> f : files) {
            String p = String.valueOf(f.get("path"));
            long t = 0;
            try {
                t = Files.getLastModifiedTime(ws.resolve(p)).toMillis();
            } catch (Exception ignored) {
                // 文件被删除等情况按 0 处理
            }
            sb.append(p).append('@').append(t).append(';');
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> baselineDone(AgentSession s) {
        return (Map<String, Object>) s.extra.computeIfAbsent("baseline_done",
                k -> new ConcurrentHashMap<String, Object>());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Boolean> baselines(AgentSession s) {
        return (Map<String, Boolean>) s.extra.computeIfAbsent("baseline_verify",
                k -> new ConcurrentHashMap<String, Boolean>());
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
