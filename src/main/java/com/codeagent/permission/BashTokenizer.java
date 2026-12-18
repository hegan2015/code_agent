package com.codeagent.permission;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
            Pattern.compile("\\bchmod\\s+777\\b"), Pattern.compile("\\bchown\\b"),
            Pattern.compile("\\bsudo\\b"), Pattern.compile("\\bdoas\\b"),
            Pattern.compile("(curl|wget)[^|]*\\|\\s*(sh|bash)\\b"),
            Pattern.compile("git\\s+push\\s+[^;|&]*--force"),
            Pattern.compile("git\\s+reset\\s+--hard"),
            Pattern.compile("git\\s+clean\\s+-[a-zA-Z]*f"),
            Pattern.compile(">\\s*/dev/sd"), Pattern.compile("\\bmkfs\\b"), Pattern.compile("\\bdd\\s+[^;|&]*of="),
            Pattern.compile("docker\\s+system\\s+prune"), Pattern.compile("kubectl\\s+delete")
    };

    /** 非递归强制删除（rm -f）：目标全部落在工作区内且非敏感时才可免问，越界照旧询问。 */
    private static final Pattern FORCE_DELETE =
            Pattern.compile("\\brm\\b[^;|&]*(-[a-zA-Z]*f[a-zA-Z]*|--force)\\b");

    /** 递归删除：是否放行交给上层按目标路径判定（AUTO 范围仅限工作区内生成目录）。 */
    private static final Pattern RECURSIVE_DELETE =
            Pattern.compile("\\brm\\b[^;|&]*(-[a-zA-Z]*[rR][a-zA-Z]*|--recursive)\\b");

    private static final String[] DANGEROUS_NAMES = {
            "chmod 777", "chown", "sudo 提权", "doas 提权",
            "下载内容直接管道执行", "git push --force", "git reset --hard", "git clean -f",
            "写裸设备", "mkfs 格式化", "dd 写设备/文件", "docker system prune", "kubectl delete"
    };

    public static Parsed parse(String command) {
        if (command == null || command.isBlank()) {
            return new Parsed(List.of(), true, "空命令", false, null);
        }
        String literal = maskEscapedDynamic(maskQuotedHeredocBodies(command));
        for (int i = 0; i < UNPARSEABLE.length; i++) {
            if (UNPARSEABLE[i].matcher(literal).find()) {
                return new Parsed(List.of(), true, UNPARSEABLE_NAMES[i], false, null);
            }
        }
        if (unbalancedQuotes(command)) {
            return new Parsed(List.of(), true, "未配对引号", false, null);
        }
        String bodyMasked = maskQuotedHeredocBodies(command);
        for (int i = 0; i < DANGEROUS.length; i++) {
            if (DANGEROUS[i].matcher(bodyMasked).find()) {
                return new Parsed(split(bodyMasked), false, null, true, DANGEROUS_NAMES[i]);
            }
        }
        return new Parsed(split(bodyMasked), false, null, false, null);
    }

    /**
     * shell 不会展开/执行的片段先抹成空格，再交给结构正则：
     * 双引号里的 `\$`、`\`` 是字面量；带引号定界符的 heredoc 正文是纯数据。
     * 未加引号的定界符正文仍会展开，保持原样参与判定。
     */
    private static String maskEscapedDynamic(String s) {
        if (s.indexOf('\\') < 0) {
            return s;
        }
        char[] out = s.toCharArray();
        for (int i = 0; i + 1 < out.length; i++) {
            if (out[i] == '\\' && (out[i + 1] == '$' || out[i + 1] == '`')) {
                out[i] = ' ';
                out[i + 1] = ' ';
                i++;
            }
        }
        return new String(out);
    }

    private static String maskQuotedHeredocBodies(String command) {
        if (!command.contains("<<")) {
            return command;
        }
        String[] lines = command.split("\n", -1);
        StringBuilder out = new StringBuilder(command.length());
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            out.append(line);
            String delim = quotedHeredocDelimiter(line);
            if (delim == null) {
                if (i < lines.length - 1) {
                    out.append('\n');
                }
                continue;
            }
            int j = i + 1;
            for (; j < lines.length; j++) {
                out.append('\n');
                String body = lines[j];
                boolean end = body.strip().equals(delim);
                out.append(" ".repeat(body.length()));
                if (end) {
                    break;
                }
            }
            if (j >= lines.length) {
                i = lines.length - 1;
                continue;
            }
            i = j;
            if (i < lines.length - 1) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    /** 取本行 << 后的定界符；只有带引号（或反斜杠）的定界符才表示正文不展开。 */
    private static String quotedHeredocDelimiter(String line) {
        boolean single = false;
        boolean dbl = false;
        for (int i = 0; i + 1 < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '\'' && !dbl) {
                single = !single;
                continue;
            }
            if (c == '"' && !single) {
                dbl = !dbl;
                continue;
            }
            if (single || dbl || c != '<' || line.charAt(i + 1) != '<') {
                continue;
            }
            int j = i + 2;
            if (j < line.length() && line.charAt(j) == '<') {
                continue;
            }
            if (j < line.length() && line.charAt(j) == '-') {
                j++;
            }
            while (j < line.length() && (line.charAt(j) == ' ' || line.charAt(j) == '\t')) {
                j++;
            }
            if (j >= line.length()) {
                return null;
            }
            char q = line.charAt(j);
            if (q == '\'' || q == '"') {
                int end = line.indexOf(q, j + 1);
                return end > j + 1 ? line.substring(j + 1, end) : null;
            }
            if (q == '\\') {
                int end = j + 1;
                while (end < line.length() && !Character.isWhitespace(line.charAt(end))) {
                    end++;
                }
                return end > j + 1 ? line.substring(j + 1, end) : null;
            }
            return null;
        }
        return null;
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

    /** 命令替换结果与未知变量的占位值：路径类命令拿到它一律不放行，只有纯文本处理命令可接受。 */
    public static final char DYN = '\u0001';

    /** 高危形态识别（单条原子命令），供结构展开后复检。 */
    public static boolean dangerous(String subCommand) {
        for (Pattern p : DANGEROUS) {
            if (p.matcher(subCommand).find()) {
                return true;
            }
        }
        return false;
    }

    /** 非递归强制删除：与 {@link #dangerous} 分开，交给路径层判断目标是否都在工作区内。 */
    public static boolean forcedDelete(String subCommand) {
        return FORCE_DELETE.matcher(subCommand).find();
    }

    /** 递归删除（rm -r / rm -rf / --recursive）：由权限层按模式与目标路径决定是否免问。 */
    public static boolean recursiveDelete(String subCommand) {
        return RECURSIVE_DELETE.matcher(subCommand).find();
    }

    /** 不可解析形态识别（单条原子命令）：展开后每段都要再过一遍，`$()` 不能成为绕过 eval 的通道。 */
    public static boolean opaque(String subCommand) {
        String scan = maskEscapedDynamic(maskQuotedHeredocBodies(subCommand));
        for (Pattern p : UNPARSEABLE) {
            if (p.matcher(scan).find()) {
                return true;
            }
        }
        return unbalancedQuotes(subCommand);
    }

    /**
     * 第 40 层豁免用的结构展开：把 `$()`、子 shell、`for`/`if`/`while` 拆成原子命令列表，
     * 动态值以 {@link #DYN} 占位。`for d in a b; do git -C "$d" status; done` 会展开成
     * 两条含字面量仓库名的命令，所以路径仍可判定是否在工作区内。
     * 返回空列表表示判不了（反引号、`${}`、循环取值不可枚举、嵌套过深、引号不配对），交上层询问。
     */
    public static List<String> atoms(String command) {
        if (command == null || command.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        return new Expander(new LinkedHashMap<>(), out, 0).run(maskQuotedHeredocBodies(command)) ? out : List.of();
    }

    private static int matchParen(String s, int open) {
        int depth = 0;
        boolean single = false;
        boolean dbl = false;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '\'' && !dbl) {
                single = !single;
                continue;
            }
            if (c == '"' && !single) {
                dbl = !dbl;
                continue;
            }
            if (single || dbl) {
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    /** 展开器：一次处理一层结构，循环体按每个字面量取值再递归展开一遍。 */
    private static final class Expander {

        private final Map<String, String> env;
        private final List<String> out;
        private final int depth;
        private String loopVar;
        private List<String> loopItems;
        private List<String> loopBody;

        Expander(Map<String, String> env, List<String> out, int depth) {
            this.env = env;
            this.out = out;
            this.depth = depth;
        }

        boolean run(String s) {
            if (depth > 3) {
                return false;
            }
            StringBuilder cur = new StringBuilder();
            boolean single = false;
            boolean dbl = false;
            int i = 0;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '\\' && i + 1 < s.length()) {
                    cur.append(c).append(s.charAt(i + 1));
                    i += 2;
                    continue;
                }
                if (c == '\'' && !dbl) {
                    single = !single;
                    cur.append(c);
                    i++;
                    continue;
                }
                if (c == '"' && !single) {
                    dbl = !dbl;
                    cur.append(c);
                    i++;
                    continue;
                }
                if (single) {
                    cur.append(c);
                    i++;
                    continue;
                }
                if (c == '`') {
                    return false;
                }
                if (c == '$') {
                    /* 循环体收集期：原文保留，交给按字面量取值展开的那一遍再解析 */
                    if (loopVar != null) {
                        if (i + 1 < s.length() && s.charAt(i + 1) == '(') {
                            int end = matchParen(s, i + 1);
                            if (end < 0) {
                                return false;
                            }
                            cur.append(s, i, end + 1);
                            i = end + 1;
                            continue;
                        }
                        cur.append(c);
                        i++;
                        continue;
                    }
                    int next = resolveDollar(s, i, cur);
                    if (next < 0) {
                        return false;
                    }
                    i = next;
                    continue;
                }
                if (!dbl && (c == ';' || c == '|' || c == '&' || c == '\n')) {
                    if (!atom(cur.toString())) {
                        return false;
                    }
                    cur.setLength(0);
                    i++;
                    continue;
                }
                if (!dbl && c == '(' && cur.toString().isBlank()) {
                    int end = matchParen(s, i);
                    if (end < 0) {
                        return false;
                    }
                    if (!new Expander(new LinkedHashMap<>(env), out, depth + 1).run(s.substring(i + 1, end))) {
                        return false;
                    }
                    cur.setLength(0);
                    i = end + 1;
                    continue;
                }
                cur.append(c);
                i++;
            }
            if (single || dbl) {
                return false;
            }
            if (!atom(cur.toString())) {
                return false;
            }
            /* done 可能就是最后一段；循环仍未闭合才判不了 */
            return loopVar == null;
        }

        /** 返回下一个待扫描下标；-1 表示这段结构判不了。 */
        private int resolveDollar(String s, int at, StringBuilder cur) {
            if (at + 1 < s.length() && s.charAt(at + 1) == '(') {
                int end = matchParen(s, at + 1);
                if (end < 0) {
                    return -1;
                }
                if (!new Expander(new LinkedHashMap<>(env), out, depth + 1).run(s.substring(at + 2, end))) {
                    return -1;
                }
                cur.append(DYN);
                return end + 1;
            }
            if (at + 1 < s.length() && s.charAt(at + 1) == '{') {
                return -1;
            }
            int j = at + 1;
            StringBuilder name = new StringBuilder();
            while (j < s.length() && (Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '_')) {
                name.append(s.charAt(j));
                j++;
            }
            // $? $* $1 这类取不到值，一律按动态处理
            String value = name.length() == 0 ? String.valueOf(DYN)
                    : env.getOrDefault(name.toString(), String.valueOf(DYN));
            cur.append(value);
            return j;
        }

        private boolean atom(String raw) {
            String a = raw.trim();
            if (a.isEmpty()) {
                return true;
            }
            if (loopVar != null) {
                String t = a.startsWith("do ") ? a.substring(3).trim() : a;
                if (t.isEmpty() || t.equals("do")) {
                    return true;
                }
                if (!t.equals("done")) {
                    loopBody.add(t);
                    return true;
                }
                String joined = String.join("; ", loopBody);
                for (String item : loopItems) {
                    Map<String, String> child = new LinkedHashMap<>(env);
                    child.put(loopVar, item);
                    if (!new Expander(child, out, depth + 1).run(joined)) {
                        return false;
                    }
                }
                loopVar = null;
                loopItems = null;
                loopBody = null;
                return true;
            }
            for (String kw : new String[] {"if ", "elif ", "while ", "until ", "then ", "else "}) {
                if (a.startsWith(kw)) {
                    return atom(a.substring(kw.length()));
                }
            }
            if (a.startsWith("for ")) {
                return beginFor(a);
            }
            if (a.equals("then") || a.equals("else") || a.equals("fi") || a.equals("done") || a.equals("do")) {
                return true;
            }
            List<String> tokens = tokenize(a);
            int plain = 0;
            while (plain < tokens.size() && isLiteralAssignment(tokens.get(plain))) {
                String t = tokens.get(plain);
                int eq = t.indexOf('=');
                env.put(t.substring(0, eq), t.substring(eq + 1));
                plain++;
            }
            if (plain == tokens.size()) {
                return true;
            }
            out.add(a);
            return true;
        }

        /** 只认字面量赋值；带 $() 的赋值其内部命令已单独入列，变量值本身按动态处理。 */
        private boolean isLiteralAssignment(String token) {
            if (!token.matches("[A-Za-z_][A-Za-z0-9_]*=.*")) {
                return false;
            }
            String value = token.substring(token.indexOf('=') + 1);
            return !value.contains(String.valueOf(DYN)) && !value.contains("$") && !value.contains("`");
        }

        private boolean beginFor(String a) {
            List<String> t = tokenize(a);
            if (t.size() < 4 || !t.get(0).equals("for") || !t.get(2).equals("in")) {
                return false;
            }
            List<String> items = new ArrayList<>();
            for (int k = 3; k < t.size(); k++) {
                String it = t.get(k);
                if (it.indexOf(DYN) >= 0 || it.contains("$") || it.contains("`")
                        || it.matches(".*[*.?\\[\\]{}].*")) {
                    return false;
                }
                items.add(it);
            }
            if (items.isEmpty() || items.size() > 32) {
                return false;
            }
            loopVar = t.get(1);
            loopItems = items;
            loopBody = new ArrayList<>();
            return true;
        }
    }
}