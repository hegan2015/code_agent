package com.codeagent.agent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 用户偏好自动沉淀：把本轮用户原话中稳定的沟通/工作流偏好抽出来，写成用户级记忆（type=user，固定召回）。
 * 规则确定性判定，不调用模型；上下文限定句（本项目/这个文件等）、疑问句与疑似密钥一律不归入用户偏好。
 */
public final class UserPreferenceSediment {

    private static final int MAX_CHARS = 200;
    private static final int MAX_PER_TURN = 5;

    private static final Pattern SECRET = Pattern.compile(
            "(?i)(api[_-]?key|access[_-]?token|secret|password|passwd|密码|令牌|密钥|token)\\s*[:=：]\\s*\\S+"
                    + "|(?:ghp_|gho_|sk-)[A-Za-z0-9_-]{8,}|Bearer\\s+[A-Za-z0-9._-]{8,}");
    private static final Pattern QUESTION = Pattern.compile(".*[?？]\\s*$");
    /** 明确指向当前项目/文件/轮次的语境，不当作跨会话用户偏好。 */
    private static final Pattern CONTEXT_BOUND = Pattern.compile(
            "这个项目|本项目|当前项目|该项目|这个仓库|本仓库|该仓库|这份代码|这个文件|这个模块|这个接口"
                    + "|这个方案|这个规范|这个需求|这个功能|这个页面|这个类|这个函数|这个脚本|这个设计|这个实现"
                    + "|这个思路|这个改动|这次|本轮|本次|当前会话|这份文档|数据库|迁移脚本|目录|路径|包名|类名|表结构|接口");
    private static final Pattern PERSONAL = Pattern.compile(
            "我(?:个人|自己)?(?:更|比较|很|平时|一直|通常|一般|特别)?(?:喜欢|偏好|习惯|讨厌|不喜欢|倾向于|偏爱)"
                    + "|我的(?:偏好|习惯|原则|风格|要求)是");
    private static final Pattern PERSONAL_WISH = Pattern.compile(
            "我(?:个人|自己)?(?:更|比较|很|平时|一直|通常|一般|特别)?(?:希望|要求|想)");
    private static final Pattern EXPLICIT_REMEMBER = Pattern.compile(
            "^(?:请)?(?:你)?(?:帮我)?(?:记住|记一下|记下来|记下)(?:[，,：:\\s]|$)");
    private static final Pattern STANDING = Pattern.compile("以后|今后|往后|从此|后续|将来");
    private static final Pattern UNIVERSAL = Pattern.compile(
            "每次|每次都|一律|始终|总是|全部|统一(?:用|按|采用|使用)?"
                    + "|默认(?:用|按|给|回复|回答|输出|采用|使用|走|选)"
                    + "|都(?:用|按|要|别|不要|必须|直接|先|给|回复|回答|统一)?");
    private static final Pattern DIRECTIVE = Pattern.compile(
            "用|说|写|给|保持|尽量|不要|别|必须|请|统一|默认|以后|今后|每次|一律|始终|总是"
                    + "|优先|避免|直接|只|记得|先|少写|少用|少加");
    private static final Pattern COMMUNICATION = Pattern.compile(
            "回复|回答|解释|沟通|交流|语气|口吻|表述|表达|先给结论|先说结论|结论先行|长话短说"
                    + "|别啰嗦|不要啰嗦|别废话|不要废话");
    private static final Pattern STYLE_ADJ = Pattern.compile(
            "简洁|简短|精炼|详细|啰嗦|长话短说|先给结论|先说结论|结论先行|通俗|口语|正式|风格|方式");
    private static final Pattern LANGUAGE_DIRECTIVE = Pattern.compile(
            "(?:用|说|写|统一|默认|以后|今后|每次|一律|始终|总是|请用|尽量用)(?:简体|繁体)?(?:中文|英文|英语|汉语|普通话)"
                    + "|(?:中文|英文|简体|繁体)(?:回复|回答|解释|沟通)");
    private static final Pattern CODE_STYLE = Pattern.compile(
            "代码风格|命名风格|注释风格|注释|命名|代码格式|缩进|引号|分号|emoji|表情符号");
    private static final Pattern STRONG_PHRASE = Pattern.compile(
            "不要问|别问|不用问|直接做|直接改|直接提交|直接推送|先给结论|先说结论|结论先行|长话短说"
                    + "|别啰嗦|不要啰嗦|别废话|不要废话|不要解释|别解释|不用解释|不要加注释|别加注释"
                    + "|不要写注释|别写注释|少写注释|少加注释|最小改动|不要过度设计|别过度设计"
                    + "|不要自作主张|别自作主张|不要擅自|别擅自|不要长篇大论|别长篇大论");
    private static final Pattern WORKFLOW = Pattern.compile(
            "提交|推送|测试|验证|验收|计划|方案|审批|询问|确认|汇报|报告|总结|先读|先看|先问"
                    + "|反复确认|自作主张|过度设计|最小改动|改动|代码");

    private UserPreferenceSediment() {
    }

    public record Preference(String title, String body, String line) {
    }

    public record Result(List<Preference> preferences, List<String> projectConstraints) {
    }

    /**
     * 扫描用户原话与本轮新增硬约束：偏好行归用户级，其余新增硬约束保留为项目级。
     */
    public static Result extract(String userText, List<String> freshConstraints) {
        List<Preference> prefs = new ArrayList<>();
        Set<String> seenPrefs = new LinkedHashSet<>();
        if (userText != null) {
            boolean inFence = false;
            for (String raw : userText.split("\\R")) {
                String trimmed = raw.strip();
                if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                    inFence = !inFence;
                    continue;
                }
                if (inFence) {
                    continue;
                }
                addIfPreference(trimmed, prefs, seenPrefs);
                if (prefs.size() >= MAX_PER_TURN) {
                    break;
                }
            }
        }
        List<String> project = new ArrayList<>();
        Set<String> seenProject = new LinkedHashSet<>();
        if (freshConstraints != null) {
            for (String raw : freshConstraints) {
                if (raw == null) {
                    continue;
                }
                String norm = normalize(raw);
                if (norm.isEmpty()) {
                    continue;
                }
                if (prefs.size() < MAX_PER_TURN && isPreference(norm)) {
                    addIfPreference(raw, prefs, seenPrefs);
                } else if (seenProject.add(norm)) {
                    project.add(raw.strip());
                }
            }
        }
        return new Result(List.copyOf(prefs), List.copyOf(project));
    }

    private static void addIfPreference(String raw, List<Preference> prefs, Set<String> seen) {
        String norm = normalize(raw);
        if (norm.isEmpty() || seen.contains(norm) || !isPreference(norm)) {
            return;
        }
        if (seen.add(norm)) {
            String title = "偏好-" + ExperienceSediment.shortHash(norm);
            String body = "- " + norm + "\n- 类型：用户偏好（自动沉淀，固定召回）\n";
            prefs.add(new Preference(title, body, norm));
        }
    }

    public static boolean isPreference(String raw) {
        String line = normalize(raw);
        if (line.length() < 2) {
            return false;
        }
        if (SECRET.matcher(line).find() || QUESTION.matcher(line).matches()) {
            return false;
        }
        if (CONTEXT_BOUND.matcher(line).find()) {
            return false;
        }
        if (EXPLICIT_REMEMBER.matcher(line).find()) {
            return true;
        }
        boolean personal = PERSONAL.matcher(line).find();
        boolean comm = COMMUNICATION.matcher(line).find();
        boolean styleAdj = STYLE_ADJ.matcher(line).find();
        boolean language = LANGUAGE_DIRECTIVE.matcher(line).find();
        boolean codeStyle = CODE_STYLE.matcher(line).find();
        boolean strong = STRONG_PHRASE.matcher(line).find();
        boolean workflow = WORKFLOW.matcher(line).find();
        boolean directive = DIRECTIVE.matcher(line).find();
        boolean standing = STANDING.matcher(line).find();
        boolean universal = UNIVERSAL.matcher(line).find();

        if (strong) {
            return true;
        }
        if (personal) {
            return directive || comm || styleAdj || language || codeStyle || workflow;
        }
        if (PERSONAL_WISH.matcher(line).find()) {
            return comm || styleAdj || language || strong
                    || (codeStyle && directive);
        }
        if (standing) {
            if (universal) {
                return true;
            }
            return (comm && (directive || styleAdj)) || language || (codeStyle && directive)
                    || (workflow && directive);
        }
        if (universal) {
            return (comm && (directive || styleAdj)) || language || (codeStyle && directive) || workflow;
        }
        return false;
    }

    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String one = raw.replaceAll("\\s+", " ").strip();
        return one.length() <= MAX_CHARS ? one : one.substring(0, MAX_CHARS) + "…";
    }
}
