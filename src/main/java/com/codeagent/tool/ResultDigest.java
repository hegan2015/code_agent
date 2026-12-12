package com.codeagent.tool;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 超大工具输出的即时摘要：保留首尾与关键错误行，避免原样输出在进入历史前就挤占上下文。
 * 只在执行侧做无损可重取的裁剪——完整输出可通过重跑命令并重定向到文件后分段读取。
 */
public final class ResultDigest {

    /** 超过该字符数的成功 Bash 输出才摘要；小输出原样保留，避免丢细节。 */
    static final int BASH_THRESHOLD = 6000;
    static final int HEAD_LINES = 30;
    static final int TAIL_LINES = 15;
    static final int KEY_LINE_CAP = 20;

    private static final Pattern KEY_LINE = Pattern.compile(
            "(?i)(error|exception|failed|failure|denied|refused|traceback|cannot|not found"
                    + "|fatal|segmentation|panic|exit_code=[1-9])");

    private ResultDigest() {
    }

    /** Bash 成功输出摘要；非 String 或未超阈值原样返回。失败输出不摘要（错误行必须完整保留）。 */
    public static String bash(String text) {
        if (text == null || text.length() <= BASH_THRESHOLD) {
            return text;
        }
        String[] raw = text.split("\n", -1);
        int lineCount = raw.length;
        if (lineCount > 0 && raw[lineCount - 1].isEmpty()) {
            lineCount--;
        }
        if (lineCount <= HEAD_LINES + TAIL_LINES) {
            return text;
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
        StringBuilder sb = new StringBuilder(text.length() / 2);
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
        sb.append("[输出摘要：原 ").append(lineCount).append(" 行 / ").append(text.length())
                .append(" 字符，保留首 ").append(headEnd).append(" 行、尾 ").append(TAIL_LINES)
                .append(" 行与关键错误行；完整输出请重跑并重定向到文件后分段读取]");
        return sb.toString();
    }
}
