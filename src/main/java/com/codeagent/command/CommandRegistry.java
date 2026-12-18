package com.codeagent.command;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 命令目录：内置控制类 + 用户级/项目级提示类。内置名为保留名，自定义不得覆盖。 */
@Component
public class CommandRegistry {

    private final AppProps props;
    private final List<Command> builtins;
    private final List<String> loadWarnings = new ArrayList<>();

    public CommandRegistry(AppProps props, BuiltinCommands builtinCommands) {
        this.props = props;
        this.builtins = builtinCommands.list();
        builtinCommands.bind(this);
    }

    public Path userDir() {
        return Path.of(props.getHome(), "commands");
    }

    public Path projectDir(AgentSession s) {
        return s.workspace.resolve(".codeagent/commands");
    }

    public Map<String, Command> catalog(AgentSession s) {
        Map<String, Command> out = new LinkedHashMap<>();
        loadWarnings.clear();
        for (Command c : builtins) {
            out.put(c.name(), c);
        }
        loadDir(userDir(), "user", out);
        loadDir(projectDir(s), "project", out);
        return out;
    }

    public List<String> warnings() {
        return new ArrayList<>(loadWarnings);
    }

    private void loadDir(Path dir, String scope, Map<String, Command> out) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (var st = Files.list(dir)) {
            for (Path p : st.filter(x -> x.toString().endsWith(".md")).sorted().toList()) {
                String file = p.getFileName().toString();
                String base = file.substring(0, file.length() - 3);
                Command c = parse(base, scope, Files.readString(p));
                if (c == null) {
                    loadWarnings.add("命令加载失败（缺 name/description 或 name 与文件名不一致）：" + p);
                    continue;
                }
                if (isReserved(c.name())) {
                    loadWarnings.add("自定义命令占用内置保留名，已拒绝加载：" + p
                            + "（否则用户以为改了宿主状态，实际只发了一段 prompt）");
                    continue;
                }
                out.put(c.name(), c);
            }
        } catch (Exception e) {
            loadWarnings.add("命令目录读取失败：" + dir + "，" + e.getMessage());
        }
    }

    public boolean isReserved(String name) {
        return builtins.stream().anyMatch(c -> c.name().equals(name));
    }

    private Command parse(String fileBase, String scope, String text) {
        String name = fileBase;
        String description = null;
        String hint = "";
        List<String> allowed = new ArrayList<>();
        String body = text;
        if (text.startsWith("---")) {
            int end = text.indexOf("\n---", 3);
            if (end < 0) {
                return null;
            }
            String front = text.substring(3, end);
            body = text.substring(end + 4).replaceFirst("^\\s*\n", "");
            for (String line : front.split("\n")) {
                String t = line.trim();
                if (t.startsWith("name:")) {
                    name = t.substring(5).trim();
                } else if (t.startsWith("description:")) {
                    description = t.substring(12).trim();
                } else if (t.startsWith("argument-hint:")) {
                    hint = t.substring(14).trim();
                } else if (t.startsWith("allowed-tools:")) {
                    for (String x : t.substring(14).trim().replace("[", "").replace("]", "").split(",")) {
                        if (!x.isBlank()) {
                            allowed.add(x.trim());
                        }
                    }
                }
            }
        }
        if (description == null || description.isBlank() || !name.equals(fileBase)
                || !name.matches("[a-z0-9]+(-[a-z0-9]+)*")) {
            return null;
        }
        return Command.prompt(name, description, hint, body, allowed, scope);
    }

    public record Expanded(String text, List<String> warnings) {
    }

    /** 提示类展开：占位符替换在 Hook 之前（§7.5 不变量一）。 */
    @SuppressWarnings("unchecked")
    public Expanded expand(AgentSession s, Command c, String args) {
        List<String> warnings = new ArrayList<>();
        String[] positional = args == null || args.isBlank() ? new String[0] : args.trim().split("\\s+");
        String out = c.body().replace("$ARGUMENTS", args == null ? "" : args.trim());
        List<String> missing = new ArrayList<>();
        Matcher m = Pattern.compile("\\$(\\d+)").matcher(c.body());
        while (m.find()) {
            int idx = Integer.parseInt(m.group(1));
            String token = "$" + idx;
            if (idx >= 1 && idx <= positional.length) {
                out = out.replace(token, positional[idx - 1]);
            } else if (!missing.contains(token)) {
                missing.add(token);
            }
        }
        if (!missing.isEmpty()) {
            out = out + "\n[提示：参数 " + missing + " 未提供，占位符按原文保留，请补充后重发]";
            warnings.add("参数 " + missing + " 未提供，占位符按原文保留（不静默丢参）");
        }
        if (!c.allowedTools().isEmpty()) {
            List<Object> narrow = (List<Object>) s.extra.computeIfAbsent(
                    "tool_narrowing", k -> new ArrayList<Object>());
            narrow.add(new ArrayList<>(c.allowedTools()));
            warnings.add("命令 allowed-tools 已收窄本会话工具为 " + c.allowedTools() + "（只收窄不供给）");
        }
        return new Expanded(out, warnings);
    }
}