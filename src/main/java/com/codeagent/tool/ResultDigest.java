package com.codeagent.tool;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 超大工具输出的即时摘要：保留首尾与关键错误行，避免原样输出在进入历史前就挤占上下文。
 * 只在执行侧做无损可重取的裁剪——完整输出可通过重跑命令并重定向到文件后分段读取。
 * Bash 文本先做噪声清洗：剥离 ANSI 转义、丢弃进度条/回车覆盖残留行、折叠连续重复行。
 */
public final class ResultDigest {

    /** 超过该字符数的成功 Bash 输出才摘要；小输出原样保留，避免丢细节。 */
    static final int BASH_THRESHOLD = 6000;
    static final int HEAD_LINES = 30;
    static final int TAIL_LINES = 15;
    static final int KEY_LINE_CAP = 20;

    /** 工具输出压缩阈值与首尾行数：VerifyItem/TaskUpdate 长文本保留首尾与关键行，避免整段挤占上下文。 */
    static final int TOOL_OUTPUT_THRESHOLD = 2000;
    static final int TOOL_HEAD_LINES = 20;
    static final int TOOL_TAIL_LINES = 10;
    static final int TOOL_HEAD_CHARS = 1000;
    static final int TOOL_TAIL_CHARS = 500;

    /** ANSI CSI 转义序列（颜色、光标控制等）：如 ESC[31m、ESC[0;1m、ESC[?25l。 */
    private static final Pattern ANSI_ESCAPE = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]");
    /** 典型进度百分比行，如 "42%"、"100% done"。 */
    private static final Pattern PROGRESS_PERCENT = Pattern.compile("^\\s*\\d+%");

    private static final Pattern KEY_LINE = Pattern.compile(
            "(?i)(error|exception|failed|failure|denied|refused|traceback|cannot|not found"
                    + "|fatal|segmentation|panic|exit_code=[1-9])");
    /** 工具输出关键行：在错误关键字基础上补充台账语义（未完成/未通过/失败/阻塞/blocked）。 */
    private static final Pattern TOOL_KEY_LINE = Pattern.compile(
            "(?i)(error|exception|failed|failure|denied|refused|traceback|cannot|not found"
                    + "|fatal|segmentation|panic|exit_code=[1-9]|未完成|未通过|失败|阻塞|blocked)");

    private ResultDigest() {
    }

    /**
     * Bash 输出摘要；未超阈值只做噪声清洗后原样返回，避免丢细节。
     * 失败输出仍按关键错误行集合保留（KEY_LINE 命中行最多 20 条），不丢根因。
     */
    public static String bash(String text) {
        if (text == null) {
            return null;
        }
        if (text.contains("[输出摘要：")) {
            return text;
        }
        String cleaned = cleanBash(text);
        if (cleaned.length() <= BASH_THRESHOLD) {
            return cleaned;
        }
        String[] raw = cleaned.split("\n", -1);
        int lineCount = raw.length;
        if (lineCount > 0 && raw[lineCount - 1].isEmpty()) {
            lineCount--;
        }
        if (lineCount <= HEAD_LINES + TAIL_LINES) {
            return cleaned;
        }
        int headEnd = Math.min(HEAD_LINES, lineCount);
        int tailStart = Math.max(headEnd, lineCount - TAIL_LINES);
        Set<Integer> kept = new LinkedHashSet<>();
        for (int i = 0; i < headEnd; i++) {
            kept.add(i);
        }
        List<Integer> keys = new ArrayList<>();
        for (int i = headEnd; i < tailStart && keys.size() < KEY_LINE_CAP; i++) {
            if (KEY_LINE.matcher(raw[i]).find()) {
                keys.add(i);
            }
        }
        for (int i = tailStart; i < lineCount; i++) {
            kept.add(i);
        }
        StringBuilder sb = new StringBuilder(cleaned.length() / 2);
        int omitted = 0;
        for (int i = 0; i < lineCount; i++) {
            boolean keep = kept.contains(i) || keys.contains(i);
            if (keep) {
                if (omitted > 0) {
                    sb.append("[… 省略 ").append(omitted).append(" 行 …]\n");
                    omitted = 0;
                }
                sb.append(raw[i]).append('\n');
            } else {
                omitted++;
            }
        }
        if (omitted > 0) {
            sb.append("[… 省略 ").append(omitted).append(" 行 …]\n");
        }
        sb.append("[输出摘要：原 ").append(originalLineCount(text)).append(" 行 / ").append(text.length())
                .append(" 字符，保留首 ").append(headEnd).append(" 行、尾 ").append(TAIL_LINES)
                .append(" 行与关键错误行；完整输出请重跑并重定向到文件后分段读取"
                        + "（可复现命令：重跑原命令 2>&1 | tee /tmp/out.log 后分段读取）]");
        return sb.toString();
    }

    /**
     * 失败输出专用清洗：只剥离噪声（ANSI/进度条/回车覆盖残留/连续重复行折叠），绝不截断，
     * 保留完整错误集合语义；需要摘要时由调用方明确选择 bash 或自行裁剪。
     */
    public static String bashFailure(String text) {
        return text == null ? null : cleanBash(text);
    }

    /** Bash 噪声清洗：剥 ANSI → 取 \r 后段 → 丢弃进度行/空覆盖残留 → 折叠连续重复非空行（空行不折）。 */
    private static String cleanBash(String text) {
        String plain = ANSI_ESCAPE.matcher(text).replaceAll("");
        String[] raw = plain.split("\n", -1);
        List<String> out = new ArrayList<>(raw.length);
        int i = 0;
        while (i < raw.length) {
            String currentRaw = raw[i];
            String line = lastCarriageSegment(currentRaw);
            boolean crBlank = currentRaw.indexOf('\r') >= 0 && line.isBlank();
            i++;
            if (crBlank || isProgressLine(line)) {
                continue;
            }
            if (line.isBlank()) {
                // 空行原样保留，不做重复折叠，避免把正常排版误折叠成「重复 N 次」
                out.add(line);
                continue;
            }
            int repeat = 1;
            while (i < raw.length) {
                String nextRaw = raw[i];
                String next = lastCarriageSegment(nextRaw);
                boolean nextCrBlank = nextRaw.indexOf('\r') >= 0 && next.isBlank();
                if (nextCrBlank || isProgressLine(next)) {
                    i++;
                    continue;
                }
                if (!next.equals(line)) {
                    break;
                }
                repeat++;
                i++;
            }
            out.add(repeat > 1 ? line + "（重复 " + repeat + " 次）" : line);
        }
        return String.join("\n", out);
    }

    /** 回车覆盖只保留最后一个 \r 之后的内容（进度刷新在同一行反复覆盖）。 */
    private static String lastCarriageSegment(String raw) {
        int cr = raw.lastIndexOf('\r');
        return cr >= 0 ? raw.substring(cr + 1) : raw;
    }

    /** 纯进度行判定：`^\\s*\\d+%` 开头，或仅由 `[=#>-]{10,}` 进度条（可带括号/空白）组成的行。 */
    private static boolean isProgressLine(String line) {
        if (PROGRESS_PERCENT.matcher(line).find()) {
            return true;
        }
        String s = line.strip();
        if (s.length() < 10) {
            return false;
        }
        if ((s.startsWith("[") && s.endsWith("]")) || (s.startsWith("(") && s.endsWith(")"))) {
            s = s.substring(1, s.length() - 1).strip();
        }
        int bars = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=' || c == '#' || c == '>' || c == '-') {
                bars++;
            } else if (!Character.isWhitespace(c)) {
                return false;
            }
        }
        return bars >= 10;
    }

    private static int originalLineCount(String text) {
        String[] raw = text.split("\n", -1);
        int n = raw.length;
        if (n > 0 && raw[n - 1].isEmpty()) {
            n--;
        }
        return n;
    }

    /**
     * 通用工具长输出摘要（VerifyItem/TaskUpdate 等）：超过阈值时保留首尾行与关键行（error/failed/未完成等），
     * 中段只报省略计数，并在摘要中标注原长度与可重取方式；未超阈值原样返回。
     */
    public static String digestToolOutput(String toolName, String text) {
        if (text == null || text.length() <= TOOL_OUTPUT_THRESHOLD) {
            return text;
        }
        String cleaned = ANSI_ESCAPE.matcher(text).replaceAll("");
        if (cleaned.length() <= TOOL_OUTPUT_THRESHOLD) {
            return cleaned;
        }
        String name = toolName == null || toolName.isBlank() ? "工具" : toolName;
        String refetch = switch (name) {
            case "TaskUpdate" -> "完整台账可重新调用 TaskUpdate 查询或直接读取台账文件";
            case "VerifyItem" -> "完整验收输出可按 command 重跑 VerifyItem 或读取已记录验收证据";
            default -> "完整输出可重跑该工具并收窄参数获取";
        };
        String[] raw = cleaned.split("\n", -1);
        int n = raw.length;
        if (n > 0 && raw[n - 1].isEmpty()) {
            n--;
        }
        if (n <= TOOL_HEAD_LINES + TOOL_TAIL_LINES) {
            // 行数很少但单行极长（如压缩 JSON）：退化为字符级首尾保留
            return charDigest(cleaned, name, text.length(), refetch);
        }
        int headEnd = TOOL_HEAD_LINES;
        int tailStart = Math.max(headEnd, n - TOOL_TAIL_LINES);
        Set<Integer> kept = new LinkedHashSet<>();
        for (int i = 0; i < headEnd; i++) {
            kept.add(i);
        }
        List<Integer> keys = new ArrayList<>();
        for (int i = headEnd; i < tailStart && keys.size() < KEY_LINE_CAP; i++) {
            if (TOOL_KEY_LINE.matcher(raw[i]).find()) {
                keys.add(i);
            }
        }
        for (int i = tailStart; i < n; i++) {
            kept.add(i);
        }
        StringBuilder sb = new StringBuilder(cleaned.length() / 2);
        int omitted = 0;
        for (int i = 0; i < n; i++) {
            boolean keep = kept.contains(i) || keys.contains(i);
            if (keep) {
                if (omitted > 0) {
                    sb.append("[… 省略 ").append(omitted).append(" 行 …]\n");
                    omitted = 0;
                }
                sb.append(raw[i]).append('\n');
            } else {
                omitted++;
            }
        }
        if (omitted > 0) {
            sb.append("[… 省略 ").append(omitted).append(" 行 …]\n");
        }
        sb.append("[输出摘要（").append(name).append("）：原 ").append(n).append(" 行 / ").append(text.length())
                .append(" 字符，保留首 ").append(headEnd).append(" 行、尾 ").append(TOOL_TAIL_LINES)
                .append(" 行与关键行；").append(refetch).append(']');
        String built = sb.toString();
        return built.length() >= cleaned.length() ? charDigest(cleaned, name, text.length(), refetch) : built;
    }

    /** 字符级首尾压缩兜底：适用于行数很少但单行很长的工具输出。 */
    private static String charDigest(String cleaned, String name, int originalChars, String refetch) {
        int head = Math.min(TOOL_HEAD_CHARS, cleaned.length());
        if (head > 0 && Character.isHighSurrogate(cleaned.charAt(head - 1))) {
            head--;
        }
        int tail = Math.min(TOOL_TAIL_CHARS, cleaned.length() - head);
        int tailStart = cleaned.length() - tail;
        if (tailStart < cleaned.length() && Character.isLowSurrogate(cleaned.charAt(tailStart))) {
            tail--;
            tailStart++;
        }
        int omitted = cleaned.length() - head - tail;
        if (omitted <= 0) {
            return cleaned;
        }
        return cleaned.substring(0, head)
                + "\n[… 省略 " + omitted + " 字符 …]\n"
                + cleaned.substring(tailStart)
                + "\n[输出摘要（" + name + "）：原 " + originalLineCount(cleaned) + " 行 / " + originalChars
                + " 字符，保留首尾字符；" + refetch + "]";
    }

    /** 检索类输出摘要阈值：命中行自带 file:line，留首尾即可继续定位。 */
    static final int SEARCH_THRESHOLD = 8000;
    static final int SEARCH_HEAD_LINES = 60;
    static final int SEARCH_TAIL_LINES = 20;

    /**
     * 检索输出摘要：保留首尾命中行（每行自带 file:line，摘要后仍可直接引用），
     * 中段只报省略数量。相比执行侧的字符级截断，尾部命中与收窄提示不会被切掉。
     */
    public static String search(String text) {
        if (text == null || text.length() <= SEARCH_THRESHOLD) {
            return text;
        }
        String[] raw = text.split("\n", -1);
        int n = raw.length;
        if (n > 0 && raw[n - 1].isEmpty()) {
            n--;
        }
        if (n <= SEARCH_HEAD_LINES + SEARCH_TAIL_LINES) {
            return text;
        }
        StringBuilder sb = new StringBuilder(text.length() / 2);
        for (int i = 0; i < SEARCH_HEAD_LINES; i++) {
            sb.append(raw[i]).append('\n');
        }
        sb.append("[… 省略 ").append(n - SEARCH_HEAD_LINES - SEARCH_TAIL_LINES).append(" 行命中 …]\n");
        for (int i = n - SEARCH_TAIL_LINES; i < n; i++) {
            sb.append(raw[i]).append('\n');
        }
        sb.append("[检索摘要：原 ").append(n).append(" 行 / ").append(text.length())
                .append(" 字符，保留首 ").append(SEARCH_HEAD_LINES).append(" 行与尾 ").append(SEARCH_TAIL_LINES)
                .append(" 行；命中过多请收窄 pattern/glob 或调低 head_limit]");
        return sb.toString();
    }
}
