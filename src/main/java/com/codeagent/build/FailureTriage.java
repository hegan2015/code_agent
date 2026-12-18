package com.codeagent.build;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 验证/命令失败根因归类：给模型一条定向修复提示，避免拿到原始输出后盲目重试。
 * 规则按「越具体越先判」排序；匹配不到时归 other，提示先读报错首行而不是换命令碰运气。
 */
public final class FailureTriage {

    public record Result(String kind, String hint) {
    }

    private static final Pattern COMMAND_NOT_FOUND = Pattern.compile(
            "(?is)command not found|no such file or directory[^\\n]*(?:command|exec|spawn)"
                    + "|not recognized as an internal"
                    + "|executable file not found|spawn [^\\n]* ENOENT|\\bENOENT\\b.*spawn");
    private static final Pattern PERMISSION = Pattern.compile(
            "(?is)permission denied|\\bEACCES\\b|operation not permitted|access denied|not authorized"
                    + "|\\b403\\b.*forbidden");
    private static final Pattern DEPENDENCY = Pattern.compile(
            "(?is)could not resolve dependencies|failed to read artifact descriptor|non-resolvable"
                    + "|could not find artifact|could not transfer artifact|failed to collect dependencies"
                    + "|cannot find module|module not found|no module named|modulenotfounderror"
                    + "|package [^\\n]+ does not exist|is not in std|no required module|cannot find crate"
                    + "|failed to download|unable to resolve dependency");
    private static final Pattern TIMEOUT = Pattern.compile(
            "(?is)timed out|timeout(?:exception|expired|s)?\\b|\\bETIMEDOUT\\b|killed[^\\n]*timeout");
    private static final Pattern TEST_FAILURE = Pattern.compile(
            "(?is)failed tests|tests? failed|failures: [1-9]|errors: [1-9]|tests run: \\d+, failures: [1-9]"
                    + "|assertion(?:error|failed|failure)|expected[:<].{0,80}(?:but was|to be)"
                    + "|there (?:were|was) \\d+ failures"
                    + "|\\b[1-9]\\d* failed\\b|\\bFAILED\\b[^\\n]*(?:test|spec)|pytest[^\\n]*failed");
    private static final Pattern COMPILE = Pattern.compile(
            "(?is)compilation (?:error|failed)|failed to compile|compile (?:error|failed)|cannot find symbol"
                    + "|incompatible types|unexpected token|syntax error|build failure"
                    + "|\\berror\\b[^\\n]*\\.(?:java|kt|ts|tsx|go|rs|py):\\d+");

    private FailureTriage() {
    }

    public static Result classify(String command, String output) {
        String text = (output == null ? "" : output) + "\n" + (command == null ? "" : command);
        String lower = text.toLowerCase(Locale.ROOT);
        if (COMMAND_NOT_FOUND.matcher(lower).find()) {
            return new Result("command_not_found",
                    "命令或可执行文件不存在：先确认命令名与 PATH，或项目自带的构建入口（mvnw/gradlew/package.json scripts）；"
                            + "缺少依赖或权限时先补齐前置条件，不要原样重跑。");
        }
        if (PERMISSION.matcher(lower).find()) {
            return new Result("permission",
                    "权限不足：不要换写法绕过权限或原样重试；确认文件/目录权限、是否被 deny 规则拦截，"
                            + "需要用户授权的动作直接说明需要什么权限。");
        }
        if (DEPENDENCY.matcher(lower).find()) {
            return new Result("dependency",
                    "依赖缺失或拉取失败：检查依赖声明与本地仓库/离线缓存（本项目构建为 ./mvnw -o），"
                            + "不要反复重跑同一命令；确需联网下载或改依赖声明时说明原因。");
        }
        if (TIMEOUT.matcher(lower).find()) {
            return new Result("timeout",
                    "命令超时：先缩小范围（单个测试类/方法或降低并发），排查死循环、阻塞等待或外部服务；"
                            + "不要只靠加大超时重试。");
        }
        if (TEST_FAILURE.matcher(lower).find()) {
            return new Result("test",
                    "测试断言失败：先读失败用例名与期望/实际值，判断是实现缺陷还是测试过期；"
                            + "只修相关处后重跑同一验证命令，不要跳过或删除失败用例。");
        }
        if (COMPILE.matcher(lower).find() || !BuildOutputParser.parse(output).isEmpty()) {
            return new Result("compile",
                    "编译失败：按首条报错定位 file:line 与类型/签名问题，只改必要处后重跑同一验证命令；不要一次改多处。");
        }
        return new Result("other",
                "未归类的失败：先读报错首行与上下文定位根因，换修复方案后再重试同一验证命令；"
                        + "同一失败签名连续出现会被止损，届时如实说明阻塞点。");
    }
}
