package com.codeagent.llm;

import com.codeagent.util.Json;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 本地确定性模型：零依赖、免 key，用于跑通并验证全套内核机制。
 * 它不是真 LLM，不具备真实编码能力；交付文档必须如实标注这一点。
 *
 * 两种驱动方式：
 *  1. 显式脚本 <script>[{"name":"ReadFile","args":{...}}, ...]</script> —— 验收用，逐步执行
 *  2. 中文/英文意图启发式 —— 演示用
 */
public class StubChatModel implements ChatModel {

    private static final Pattern QUOTED = Pattern.compile("[\"'“]([^\"'”]+)[\"'”]");
    private static final Pattern PATH = Pattern.compile("[\\w./\\-]+\\.[A-Za-z0-9]{1,8}");

    /**
     * 取最外层脚本块。子 Agent 的 prompt 里会再嵌一层 script，
     * 非贪婪正则会截到内层的 </script>，导致外层 JSON 解析失败、整轮不派单。
     */
    static String outerScript(String text) {
        if (text == null) {
            return null;
        }
        int open = text.indexOf("<script>");
        if (open < 0) {
            return null;
        }
        int depth = 1;
        int i = open + "<script>".length();
        while (i < text.length()) {
            if (text.startsWith("<script>", i)) {
                depth++;
                i += "<script>".length();
            } else if (text.startsWith("</script>", i)) {
                depth--;
                if (depth == 0) {
                    return text.substring(open + "<script>".length(), i);
                }
                i += "</script>".length();
            } else {
                i++;
            }
        }
        return null;
    }

    @Override
    public String name() {
        return "local-stub";
    }

    @Override
    public boolean supportsVision() {
        return false;
    }

    @Override
    public int contextWindow() {
        return 128_000;
    }

    @Override
    public ChatResponse call(List<ChatMessage> messages, List<Map<String, Object>> toolSchemas, DeltaSink sink) {
        int userIdx = lastUserIndex(messages);
        String userText = userIdx < 0 ? "" : messages.get(userIdx).content;
        List<Map<String, Object>> plan = planFor(userText, toolSchemas);
        int done = 0;
        for (int i = userIdx + 1; i < messages.size(); i++) {
            if ("tool".equals(messages.get(i).role)) {
                done++;
            }
        }

        ChatResponse resp = new ChatResponse();
        if (toolSchemas != null && !toolSchemas.isEmpty() && done < plan.size()) {
            Map<String, Object> step = plan.get(done);
            @SuppressWarnings("unchecked")
            Map<String, Object> args = (Map<String, Object>) step.get("args");
            resp.toolCalls.add(new ToolCall("tu_" + (userIdx + 1) + "_" + (done + 1),
                    String.valueOf(step.get("name")), args));
            resp.text = "第 " + (done + 1) + " 步：" + step.get("name");
        } else {
            resp.text = finalText(messages, userText, done);
        }
        emit(resp.text, sink);
        resp.usage = usageOf(messages, toolSchemas, resp.text);
        return resp;
    }

    @Override
    public ChatResponse complete(String systemPrompt, String body, int maxTokens) {
        ChatResponse resp = new ChatResponse();
        StringBuilder sb = new StringBuilder();
        sb.append("任务与约束：").append(firstLines(body, 3)).append('\n');
        LinkedHashSet<String> paths = collectPaths(body);
        sb.append("涉及文件：").append(paths.isEmpty() ? "（无）" : String.join(", ", paths)).append('\n');
        sb.append("已验证结论：").append(grepLines(body, "已写入|已替换|exit|通过|失败")).append('\n');
        sb.append("未完成：以最近一条待办与用户要求为准，工具原始输出已丢弃。");
        resp.text = sb.toString();
        resp.usage = new Usage(body.length() / 4, resp.text.length() / 4, 0, body.length() / 4, false);
        return resp;
    }

    private LinkedHashSet<String> collectPaths(String body) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        Matcher m = PATH.matcher(body);
        while (m.find()) {
            String p = m.group();
            if (!p.startsWith("http")) {
                set.add(p);
            }
        }
        return set;
    }

    private String grepLines(String body, String regex) {
        Pattern p = Pattern.compile(regex);
        List<String> hits = new ArrayList<>();
        for (String line : body.split("\n")) {
            if (p.matcher(line).find()) {
                hits.add(line.length() > 160 ? line.substring(0, 160) : line);
            }
            if (hits.size() >= 5) {
                break;
            }
        }
        return hits.isEmpty() ? "（无）" : String.join(" / ", hits);
    }

    private String firstLines(String body, int n) {
        String[] lines = body.split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(n, lines.length); i++) {
            sb.append(lines[i], 0, Math.min(120, lines[i].length())).append(' ');
        }
        return sb.toString().trim();
    }

    private int lastUserIndex(List<ChatMessage> messages) {
        int latest = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage m = messages.get(i);
            if (!"user".equals(m.role) || m.content == null || m.content.startsWith("[早前会话摘要]")) {
                continue;
            }
            // 宿主会在用户话之后追加指令（plan/explore nudge），脚本驱动必须仍落在真实用户消息上
            if (m.content.contains("<script>")) {
                return i;
            }
            if (latest < 0) {
                latest = i;
            }
        }
        return latest;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> planFor(String text, List<Map<String, Object>> toolSchemas) {
        List<Map<String, Object>> plan = new ArrayList<>();
        if (text == null) {
            return plan;
        }
        String scriptBody = outerScript(text);
        if (scriptBody != null) {
            try {
                Object parsed = Json.read(scriptBody);
                if (parsed instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> map) {
                            plan.add((Map<String, Object>) map);
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // 脚本非法时退化为纯文本回复，不臆造工具调用
            }
            return plan;
        }
        if (toolSchemas == null || toolSchemas.isEmpty()) {
            return plan;
        }
        Set<String> available = new HashSet<>();
        for (Map<String, Object> s : toolSchemas) {
            available.add(String.valueOf(s.get("name")));
        }
        String path = firstPath(text);
        if (path != null) {
            Matcher q = QUOTED.matcher(text);
            List<String> quoted = new ArrayList<>();
            while (q.find()) {
                quoted.add(q.group(1));
            }
            boolean edit = text.contains("改成") || text.contains("替换") || text.contains("replace");
            if (edit && quoted.size() >= 2 && available.contains("EditFile")) {
                plan.add(step("ReadFile", map("path", path)));
                plan.add(step("EditFile", map("path", path, "old_string", quoted.get(0), "new_string", quoted.get(1))));
                return plan;
            }
            if ((text.contains("写") || text.contains("write")) && available.contains("WriteFile")) {
                String content = quoted.isEmpty() ? text : quoted.get(0);
                plan.add(step("WriteFile", map("path", path, "content", content)));
                return plan;
            }
            if (available.contains("ReadFile")) {
                plan.add(step("ReadFile", map("path", path)));
                return plan;
            }
        }
        Matcher run = Pattern.compile("(?:跑|执行|run)\\s*[`\"']?([^`\"'\\n]+)").matcher(text);
        if (run.find() && available.contains("Bash")) {
            plan.add(step("Bash", map("command", run.group(1).trim())));
            return plan;
        }
        if ((text.contains("搜索") || text.contains("grep")) && available.contains("Grep")) {
            Matcher q = QUOTED.matcher(text);
            String pat = q.find() ? q.group(1) : "TODO";
            plan.add(step("Grep", map("pattern", pat, "output_mode", "content", "-n", true)));
            return plan;
        }
        if ((text.contains("列出") || text.contains("glob")) && available.contains("Glob")) {
            Matcher q = QUOTED.matcher(text);
            String pat = q.find() ? q.group(1) : "**/*";
            plan.add(step("Glob", map("pattern", pat)));
        }
        return plan;
    }

    private String firstPath(String text) {
        Matcher m = PATH.matcher(text);
        while (m.find()) {
            String p = m.group();
            if (!p.startsWith("http") && p.contains(".")) {
                return p;
            }
        }
        return null;
    }

    private Map<String, Object> step(String name, Map<String, Object> args) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("args", args);
        return m;
    }

    private Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    private String finalText(List<ChatMessage> messages, String userText, int done) {
        if (done == 0) {
            return "本地确定性模型（local-stub）已收到需求：" + shorten(userText)
                    + "。它按显式脚本或意图启发式驱动工具，不具备真实推理能力；接真实模型请在 settings.json 的 models 段声明端点，再用 /model 切换。";
        }
        StringBuilder sb = new StringBuilder("已完成 " + done + " 步工具调用。结果证据：\n");
        int n = 0;
        for (int i = messages.size() - 1; i >= 0 && n < 5; i--) {
            ChatMessage m = messages.get(i);
            if ("tool".equals(m.role)) {
                sb.append("- ").append(shorten(m.content)).append('\n');
                n++;
            }
        }
        sb.append("以上为工具真实回执，未做推断。");
        return sb.toString();
    }

    private String shorten(String s) {
        if (s == null) {
            return "";
        }
        String one = s.replace('\n', ' ');
        return one.length() > 200 ? one.substring(0, 200) + "…" : one;
    }

    private void emit(String text, DeltaSink sink) {
        if (sink == null) {
            return;
        }
        int step = 12;
        for (int i = 0; i < text.length(); i += step) {
            sink.onToken(text.substring(i, Math.min(text.length(), i + step)));
        }
    }

    private Usage usageOf(List<ChatMessage> messages, List<Map<String, Object>> tools, String out) {
        int chars = 0;
        for (ChatMessage m : messages) {
            chars += m.chars();
        }
        if (tools != null) {
            chars += String.valueOf(tools).length();
        }
        int in = Math.max(1, chars / 4);
        return new Usage(in, Math.max(1, out.length() / 4), 0, in, false);
    }
}