package com.codeagent.hook;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.SettingsStore;
import com.codeagent.util.Json;
import java.util.LinkedHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Hook 总线。内部 Bean 与外部进程同总线、同顺序语义。
 * 超时视为通过（与审批超时转拒绝刻意相反，§8.3）。
 */
@Component
public class HookBus {

    private static final Logger log = LoggerFactory.getLogger(HookBus.class);

    private final List<Hook> internal;
    private final SettingsStore settings;

    public HookBus(List<Hook> internal, SettingsStore settings) {
        this.internal = internal;
        this.settings = settings;
    }

    public record Result(boolean blocked, String reason, String source, List<String> additionalContext,
                         List<String> warnings) {
    }

    public Result fire(HookEvent event, AgentSession session, Map<String, Object> payload) {
        List<String> ctx = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        String toolName = String.valueOf(payload.getOrDefault("tool_name", ""));

        List<Hook> beans = new ArrayList<>(internal);
        beans.sort(Comparator.comparingInt(Hook::order));
        for (Hook h : beans) {
            if (!h.events().contains(event) || !matches(h.matcher(), toolName)) {
                continue;
            }
            HookOutcome out;
            try {
                out = h.invoke(session, event, payload);
            } catch (RuntimeException e) {
                warnings.add("内部 Hook " + h.getClass().getSimpleName() + " 异常，按通过处理：" + e.getMessage());
                continue;
            }
            if (out == null) {
                continue;
            }
            if (out.blocked()) {
                return new Result(true, out.reason(), h.getClass().getSimpleName(), ctx, warnings);
            }
            if (out.additionalContext() != null) {
                ctx.add(out.additionalContext());
            }
        }

        for (Map<String, Object> rule : settings.hookRules(session.workspace, event.externalName())) {
            if (!"command".equals(String.valueOf(rule.getOrDefault("type", "command")))) {
                continue;
            }
            if (!matches(rule.get("matcher") instanceof String s ? s : null, toolName)) {
                continue;
            }
            String command = String.valueOf(rule.get("command"));
            long timeout = rule.get("timeout_ms") instanceof Number n ? n.longValue() : 60_000L;
            HookOutcome out = runProcess(command, timeout, event, session, payload, warnings);
            if (out.blocked()) {
                return new Result(true, out.reason(), command, ctx, warnings);
            }
            if (out.additionalContext() != null) {
                ctx.add(out.additionalContext());
            }
        }
        return new Result(false, null, null, ctx, warnings);
    }

    private boolean matches(String matcher, String toolName) {
        if (matcher == null || matcher.isBlank()) {
            return true;
        }
        try {
            return Pattern.compile(matcher).matcher(toolName).find();
        } catch (RuntimeException e) {
            log.debug("hook matcher compile fail matcher={} msg={}", matcher, e.getMessage());
            return false;
        }
    }

    private HookOutcome runProcess(String command, long timeoutMs, HookEvent event, AgentSession session,
                                   Map<String, Object> payload, List<String> warnings) {
        Process proc = null;
        try {
            Map<String, Object> stdin = new LinkedHashMap<>(payload);
            stdin.put("event", event.externalName());
            stdin.put("session_id", session.id);
            stdin.put("workspace", session.root().toString());
            ProcessBuilder pb = new ProcessBuilder("sh", "-c", expandHome(command));
            pb.directory(session.root().toFile());
            proc = pb.start();
            try (OutputStream os = proc.getOutputStream()) {
                os.write((Json.write(stdin) + "\n").getBytes(StandardCharsets.UTF_8));
            }
            boolean finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                proc.descendants().forEach(ProcessHandle::destroyForcibly);
                proc.destroyForcibly();
                warnings.add("Hook 超时按通过处理：" + command);
                return HookOutcome.pass();
            }
            String stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String stderr = new String(proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = proc.exitValue();
            String reason = null;
            String additional = null;
            try {
                Object parsed = stdout.isBlank() ? null : Json.read(stdout.trim());
                if (parsed instanceof Map<?, ?> m) {
                    if ("block".equals(m.get("decision"))) {
                        Object r = m.get("reason");
                        reason = r == null ? "Hook 阻断" : String.valueOf(r);
                    }
                    if (m.get("additionalContext") instanceof String s) {
                        additional = s;
                    }
                }
            } catch (RuntimeException e) {
                log.debug("hook output json parse fail command={} msg={}", command, e.getMessage());
                // 输出非法 JSON：忽略 stdout，按 exit code 判定
            }
            if (code == 2) {
                return HookOutcome.block(command, reason != null ? reason
                        : (stderr.isBlank() ? "Hook 退出码 2 阻断" : stderr.trim()));
            }
            if (code != 0) {
                warnings.add("Hook 退出码 " + code + "（仅告警不阻断）：" + command);
            }
            if (reason != null) {
                return HookOutcome.block(command, reason);
            }
            return additional != null ? HookOutcome.addContext(command, additional) : HookOutcome.pass();
        } catch (Exception e) {
            warnings.add("Hook 执行失败按通过处理：" + command + "，" + e.getMessage());
            if (proc != null) {
                proc.destroyForcibly();
            }
            return HookOutcome.pass();
        }
    }

    private String expandHome(String command) {
        return command.startsWith("~/") ? System.getProperty("user.home") + command.substring(1) : command;
    }

    /** 供 ContextManager 复用：压缩前的阻断判定。 */
    public boolean blockable(HookEvent event) {
        return event == HookEvent.PRE_TOOL_USE || event == HookEvent.USER_PROMPT_SUBMIT
                || event == HookEvent.PRE_COMPACT;
    }

    public Path settingsPath(AgentSession s) {
        return settings.projectSettings(s.workspace);
    }
}