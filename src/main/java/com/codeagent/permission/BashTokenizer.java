package com.codeagent.permission;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 受限 Bash 解析（详细设计 §3.4）。不做完整 bash 语法。
 * 底线：无法确定性解析 → 交上层 Ask，绝不放行。
 */
public final class BashTokenizer {

    private BashTokenizer() {
    }

    public record Parsed(List<String> commands, boolean unparseable, String unparseableReason,
                         boolean dangerous, String dangerousReason) {
    }

    private static final Pattern[] UNPARSEABLE = {
            Pattern.compile("\\$\\("), Pattern.compile("`"), Pattern.compile("\\$\\{"),
            Pattern.compile("(^|[;&|]\\s*)eval\\b"), Pattern.compile("(^|[;&|]\\s*)exec\\b"),
            Pattern.compile("(^|[;&|]\\s*)source\\b"), Pattern.compile("\\bbase64\\s+-d\\b"),
            Pattern.compile("sh\\s+-c\\s+['\"].*sh\\s+-c")
    };

    private static final String[] UNPARSEABLE_NAMES = {
            "命令替换 $()", "反引号命令替换", "变量展开 ${}", "eval", "exec", "source",
            "base64 -d 管道执行", "多层嵌套 sh -c"
    };

    private static final Pattern[] DANGEROUS = {
            Pattern.compile("\\brm\\s+(-[a-zA-Z]*\\s+)*-?[rf]{1,2}\\b"),
            Pattern.compile("\\bchmod\\s+777\\b"), Pattern.compile("\\bchown\\b"),
            Pattern.compile("\\bsudo\\b"), Pattern.compile("\\bdoas\\b"),
            Pattern.compile("(curl|wget)[^|]*\\|\\s*(sh|bash)\\b"),
            Pattern.compile("git\\s+push\\s+[^;|&]*--force"),
            Pattern.compile("git\\s+reset\\s+--hard"),
            Pattern.compile("git\\s+clean\\s+-[a-zA-Z]*f"),
            Pattern.compile(">\\s*/dev/sd"), Pattern.compile("\\bmkfs\\b"), Pattern.compile("\\bdd\\s+[^;|&]*of="),
            Pattern.compile("docker\\s+system\\s+prune"), Pattern.compile("kubectl\\s+delete")
    };

    private static final String[] DANGEROUS_NAMES = {
            "rm 递归/强制删除", "chmod 777", "chown", "sudo 提权", "doas 提权",
            "下载内容直接管道执行", "git push --force", "git reset --hard", "git clean -f",
            "写裸设备", "mkfs 格式化", "dd 写设备/文件", "docker system prune", "kubectl delete"
    };

    public static Parsed parse(String command) {
        if (command == null || command.isBlank()) {
            return new Parsed(List.of(), true, "空命令", false, null);
        }
        for (int i = 0; i < UNPARSEABLE.length; i++) {
            if (UNPARSEABLE[i].matcher(command).find()) {
                return new Parsed(List.of(), true, UNPARSEABLE_NAMES[i], false, null);
            }
        }
        if (unbalancedQuotes(command)) {
            return new Parsed(List.of(), true, "未配对引号", false, null);
        }
        for (int i = 0; i < DANGEROUS.length; i++) {
            if (DANGEROUS[i].matcher(command).find()) {
                return new Parsed(split(command), false, null, true, DANGEROUS_NAMES[i]);
            }
        }
        return new Parsed(split(command), false, null, false, null);
    }

    private static boolean unbalancedQuotes(String s) {
        boolean single = false;
        boolean dbl = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (i > 0 && s.charAt(i - 1) == '\\') {
                continue;
            }
            if (c == '\'' && !dbl) {
                single = !single;
            } else if (c == '"' && !single) {
                dbl = !dbl;
            }
        }
        return single || dbl;
    }

    /** 按 ; && || | 拆子命令，引号内不拆。 */
    public static List<String> split(String command) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean single = false;
        boolean dbl = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (c == '\'' && !dbl) {
                single = !single;
            }
            if (c == '"' && !single) {
                dbl = !dbl;
            }
            boolean sep = !single && !dbl && (c == ';' || c == '|' || c == '&');
            if (sep) {
                if (!cur.toString().isBlank()) {
                    out.add(cur.toString().trim());
                }
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.toString().isBlank()) {
            out.add(cur.toString().trim());
        }
        return out;
    }

    /** 剥离 env/赋值/timeout 等包装词，取真实命令名序列。 */
    public static String head(String subCommand) {
        List<String> tokens = tokenize(subCommand);
        int i = 0;
        while (i < tokens.size()) {
            String t = tokens.get(i);
            if (t.contains("=") && !t.startsWith("-") && t.indexOf('=') > 0) {
                i++;
                continue;
            }
            if (t.equals("env") || t.equals("time") || t.equals("nohup") || t.equals("command")) {
                i++;
                continue;
            }
            if (t.equals("timeout")) {
                i += 2;
                continue;
            }
            break;
        }
        if (i >= tokens.size()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(tokens.get(i));
        if (i + 1 < tokens.size() && !tokens.get(i + 1).startsWith("-")) {
            sb.append(' ').append(tokens.get(i + 1));
        }
        return sb.toString();
    }

    public static List<String> tokenize(String s) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("\"([^\"]*)\"|'([^']*)'|(\\S+)").matcher(s);
        while (m.find()) {
            String v = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
            out.add(v);
        }
        return out;
    }
}