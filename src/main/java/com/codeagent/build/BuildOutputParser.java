package com.codeagent.build;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把编译/测试工具的真实报错压成 {file,line,message} 列表，让模型不必通读原始输出。
 * 只做展示与指纹，不改变命令退出码；解析失败静默退化为空列表。
 */
public final class BuildOutputParser {

    public static final int MAX_DIAGNOSTICS = 20;

    public record Diagnostic(String file, int line, String severity, String message) {
    }

    private static final Pattern JAVAC = Pattern.compile(
            "^(?:\\[ERROR\\]\\s*)?([\\w./\\\\-]+\\.(?:java|kt|kts|scala|groovy)):"
                    + "(\\d+)(?::\\d+)?:\\s*(error|warning):\\s*(.+)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MAVEN = Pattern.compile(
            "^\\[ERROR\\]\\s+([\\w./\\\\-]+\\.\\w+):\\[(\\d+)(?:,\\d+)?\\]\\s+(.+)$");
    private static final Pattern TSC = Pattern.compile(
            "^([^()\\s:]+\\.(?:ts|tsx|js|jsx|mjs|cjs))\\((\\d+),(\\d+)\\):\\s*(error|warning)\\s+TS\\d+:\\s*(.+)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PYTEST = Pattern.compile(
            "^([\\w./\\\\-]+\\.py):(\\d+):\\s*(.+)$");
    private static final Pattern GO = Pattern.compile(
            "^([\\w./\\\\-]+\\.go):(\\d+)(?::\\d+)?:\\s*(.+)$");
    private static final Pattern GENERIC = Pattern.compile(
            "^([\\w./\\\\-]+\\.(?:js|jsx|ts|tsx|java|py|go|rs|rb|php|cs|c|cc|cpp|h|hpp|vue|svelte)):"
                    + "(\\d+)(?::\\d+)?:?\\s*(?:error:?\\s*)?(.+)$",
            Pattern.CASE_INSENSITIVE);

    private BuildOutputParser() {
    }

    public static List<Diagnostic> parse(String output) {
        List<Diagnostic> out = new ArrayList<>();
        if (output == null || output.isEmpty()) {
            return out;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : output.split("\n")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("--- ") || line.startsWith("exit_code=")
                    || line.startsWith("[诊断]")) {
                continue;
            }
            Diagnostic d = match(line);
            if (d == null) {
                continue;
            }
            String key = d.file() + "|" + normalize(d.message());
            if (seen.add(key)) {
                out.add(d);
                if (out.size() >= MAX_DIAGNOSTICS) {
                    break;
                }
            }
        }
        return out;
    }

    private static Diagnostic match(String line) {
        Matcher m = JAVAC.matcher(line);
        if (m.matches()) {
            return new Diagnostic(clean(m.group(1)), num(m.group(2)), sev(m.group(3)), trim(m.group(4)));
        }
        m = TSC.matcher(line);
        if (m.matches()) {
            return new Diagnostic(clean(m.group(1)), num(m.group(2)), sev(m.group(4)), trim(m.group(5)));
        }
        m = MAVEN.matcher(line);
        if (m.matches()) {
            return new Diagnostic(clean(m.group(1)), num(m.group(2)),
                    "error", trim(m.group(3)));
        }
        m = PYTEST.matcher(line);
        if (m.matches()) {
            return new Diagnostic(clean(m.group(1)), num(m.group(2)), "error", trim(m.group(3)));
        }
        m = GO.matcher(line);
        if (m.matches()) {
            return new Diagnostic(clean(m.group(1)), num(m.group(2)), "error", trim(m.group(3)));
        }
        m = GENERIC.matcher(line);
        if (m.matches()) {
            String msg = trim(m.group(3));
            String severity = msg.toLowerCase(Locale.ROOT).startsWith("warning") ? "warning" : "error";
            return new Diagnostic(clean(m.group(1)), num(m.group(2)), severity, msg);
        }
        return null;
    }

    /** Bash 顶部摘要；无诊断返回空串。 */
    public static String render(List<Diagnostic> diags) {
        if (diags == null || diags.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("[诊断] ").append(diags.size()).append(" 条");
        int shown = Math.min(diags.size(), 8);
        for (int i = 0; i < shown; i++) {
            Diagnostic d = diags.get(i);
            sb.append("\n- ").append(d.file()).append(':').append(d.line())
                    .append(" [").append(d.severity()).append("] ").append(clamp(d.message(), 160));
        }
        if (diags.size() > shown) {
            sb.append("\n- …余 ").append(diags.size() - shown).append(" 条见原始输出");
        }
        return sb.toString();
    }

    /**
     * 失败指纹：同一工具、同一文件、同一错误才算重复；消息内数字归一化，
     * 行号漂移不改变指纹（同一文件里同文案的错误视为同一问题）。
     */
    public static String signature(String tool, String output) {
        List<Diagnostic> diags = parse(output);
        String body;
        String where;
        if (!diags.isEmpty()) {
            Diagnostic d = diags.get(0);
            where = d.file();
            body = d.message();
        } else {
            where = "";
            body = firstMeaningfulLine(output);
        }
        if (body == null || body.isBlank()) {
            return null;
        }
        String norm = normalize(body);
        if (norm.isBlank()) {
            return null;
        }
        return tool + "|" + where + "|" + clamp(norm, 120);
    }

    /** 错误摘要给提示用：优先 file:line + 首条消息。 */
    public static String summary(String output) {
        List<Diagnostic> diags = parse(output);
        if (diags.isEmpty()) {
            String line = firstMeaningfulLine(output);
            return line == null ? "" : clamp(line, 160);
        }
        Diagnostic d = diags.get(0);
        return clamp(d.file() + ":" + d.line() + " " + d.message(), 160);
    }

    private static String firstMeaningfulLine(String output) {
        if (output == null) {
            return null;
        }
        for (String raw : output.split("\n")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("exit_code=") || line.startsWith("--- ")
                    || line.startsWith("[诊断]") || line.startsWith("- ")) {
                continue;
            }
            return line;
        }
        return null;
    }

    private static String clean(String file) {
        String f = file.replace('\\', '/');
        while (f.startsWith("./")) {
            f = f.substring(2);
        }
        return f;
    }

    private static String sev(String s) {
        return "warning".equalsIgnoreCase(s) ? "warning" : "error";
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String trim(String s) {
        String t = s == null ? "" : s.strip();
        return clamp(t, 300);
    }

    private static String normalize(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("\\d+", "#").replaceAll("\\s+", " ").strip();
    }

    private static String clamp(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
