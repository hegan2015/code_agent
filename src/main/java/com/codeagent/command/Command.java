package com.codeagent.command;

import com.codeagent.agent.AgentSession;

import java.util.List;
import java.util.Map;

/**
 * 命令契约（详细设计 §7.3）。控制类由宿主执行、不进循环、不耗 token；
 * 提示类只展开为用户文本。自定义 .md 一律是提示类。
 */
public record Command(String name, String description, String argumentHint, Kind kind, String body,
                      List<String> allowedTools, String source, boolean allowedWhileRunning,
                      boolean needsConfirm, Handler handler) {

    public enum Kind {CONTROL, PROMPT}

    public interface Handler {
        Result handle(AgentSession session, String args, boolean confirmed);
    }

    public record Result(boolean ok, String text, Map<String, Object> data) {

        public static Result ok(String text, Map<String, Object> data) {
            return new Result(true, text, data);
        }

        public static Result fail(String text) {
            return new Result(false, text, Map.of());
        }

        public static Result needConfirm(String text) {
            return new Result(false, text, Map.of("needs_confirm", true));
        }
    }

    public static Command control(String name, String description, String hint, boolean whileRunning,
                                  boolean needsConfirm, Handler handler) {
        return new Command(name, description, hint, Kind.CONTROL, null, List.of(), "builtin",
                whileRunning, needsConfirm, handler);
    }

    public static Command prompt(String name, String description, String hint, String body,
                                 List<String> allowedTools, String source) {
        return new Command(name, description, hint, Kind.PROMPT, body, allowedTools, source, true, false, null);
    }

    public String catalogLine() {
        return "/" + name + (argumentHint == null || argumentHint.isBlank() ? "" : " " + argumentHint)
                + " — " + description + "（" + (kind == Kind.CONTROL ? "控制类" : "提示类") + "，" + source + "）";
    }
}