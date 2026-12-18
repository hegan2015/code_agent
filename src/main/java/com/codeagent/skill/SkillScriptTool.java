package com.codeagent.skill;

import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import com.codeagent.util.Json;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 技能自带工具（§6.6）。script executor 走 argv 数组，不做 shell 拼接。
 * 仍经唯一 ToolExecutor，无旁路。
 */
public class SkillScriptTool implements Tool {

    private static final long DEFAULT_TIMEOUT_MS = 30_000L;
    private static final int OUTPUT_CAP = 30_000;
    private static final long DRAIN_JOIN_MS = 1_000L;

    private final String qualifiedName;
    private final Map<String, Object> definition;
    private final Path skillDir;
    private final String scope;

    @SuppressWarnings("unchecked")
    public SkillScriptTool(String skillName, Map<String, Object> definition, Path skillDir, String scope) {
        this.qualifiedName = "skill__" + skillName + "__" + definition.get("name");
        this.definition = definition;
        this.skillDir = skillDir;
        this.scope = scope;
    }

    @Override
    public String name() {
        return qualifiedName;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> spec() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("name", qualifiedName);
        s.put("description", definition.get("description"));
        s.put("parameters", definition.getOrDefault("parameters", Map.of("type", "object", "properties", Map.of())));
        return s;
    }

    @Override
    public boolean readOnly() {
        return Boolean.TRUE.equals(definition.get("readOnly"));
    }

    @Override
    @SuppressWarnings("unchecked")
    public long timeoutMs() {
        Object ex = definition.get("executor");
        if (ex instanceof Map<?, ?> m && m.get("timeout_ms") instanceof Number n) {
            return n.longValue();
        }
        return DEFAULT_TIMEOUT_MS;
    }

    @Override
    @SuppressWarnings("unchecked")
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        Object ex = definition.get("executor");
        if (!(ex instanceof Map<?, ?> em)) {
            return ToolResult.fail("技能工具缺 executor 定义：" + qualifiedName);
        }
        Map<String, Object> executor = (Map<String, Object>) em;
        String type = String.valueOf(executor.get("type"));
        if ("bean".equals(type)) {
            if (!"project".equals(scope)) {
                return ToolResult.fail("安全红线：用户级技能不得使用 bean executor（等于提权）。请改 script 或移到项目级。");
            }
            return ToolResult.fail("bean executor 未在本会话注册实现：" + executor.get("name")
                    + "。请在项目内提供实现 Tool 的 Bean 并重启。");
        }
        if (!"script".equals(type)) {
            return ToolResult.fail("executor.type 非法：" + type + "，只能 script / bean。");
        }
        String interpreter = String.valueOf(executor.getOrDefault("interpreter", "bash"));
        if (!List.of("bash", "sh", "python3", "node").contains(interpreter)) {
            return ToolResult.fail("解释器不在白名单：" + interpreter + "，只能 bash / sh / python3 / node。");
        }
        String rel = String.valueOf(executor.get("path"));
        Path script = skillDir.resolve(rel).normalize();
        if (!script.startsWith(skillDir)) {
            return ToolResult.fail("脚本路径越出技能包：" + rel);
        }
        if (!Files.exists(script)) {
            return ToolResult.fail("脚本不存在：" + script);
        }
        List<String> argv = new ArrayList<>(List.of(interpreter, script.toString()));
        argv.add(Json.write(args));
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.directory(ctx.workspaceRoot.toFile());
            pb.environment().keySet().retainAll(List.of("PATH", "HOME", "LANG", "LC_ALL", "TZ", "TMPDIR"));
            pb.environment().put("PATH", System.getenv("PATH"));
            Process p = pb.start();
            CappedSink outSink = new CappedSink();
            CappedSink errSink = new CappedSink();
            Thread outDrain = drain(p.getInputStream(), outSink, "skill-script-out");
            Thread errDrain = drain(p.getErrorStream(), errSink, "skill-script-err");
            boolean ok = p.waitFor(timeoutMs(), TimeUnit.MILLISECONDS);
            if (!ok) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                joinQuietly(outDrain);
                joinQuietly(errDrain);
                return ToolResult.fail("技能脚本超时（" + timeoutMs() + "ms）已终止：" + rel);
            }
            joinQuietly(outDrain);
            joinQuietly(errDrain);
            String out = outSink.text();
            String err = errSink.text();
            String body = "exit_code=" + p.exitValue() + "\n" + out + (err.isBlank() ? "" : "\n--- stderr ---\n" + err);
            return p.exitValue() == 0 ? ToolResult.ok(body) : ToolResult.fail(body);
        } catch (Exception e) {
            return ToolResult.fail("技能脚本执行失败：" + rel + "，" + e.getMessage());
        }
    }

    private static Thread drain(InputStream in, CappedSink sink, String name) {
        Thread t = Thread.ofPlatform().daemon().name(name).unstarted(() -> {
            try (InputStream s = in) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = s.read(buf)) > 0) {
                    sink.append(buf, n);
                }
            } catch (Exception ignored) {
                // 进程被销毁或流关闭时停止读取，已收集的部分仍作为排障证据
            }
        });
        t.start();
        return t;
    }

    private static void joinQuietly(Thread t) {
        try {
            t.join(DRAIN_JOIN_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }


    /** 有界输出收集：只保留上限内的字节，避免脚本大量输出撑爆内存。 */
    private static final class CappedSink {
        private final StringBuilder head = new StringBuilder();
        private long total;

        synchronized void append(byte[] buf, int len) {
            total += len;
            if (head.length() < OUTPUT_CAP) {
                int take = Math.min(len, OUTPUT_CAP - head.length());
                head.append(new String(buf, 0, take, StandardCharsets.UTF_8));
            }
        }

        synchronized String text() {
            String kept = head.toString();
            return total <= OUTPUT_CAP ? kept : kept + "\n[已截断，原长度 " + total + "]";
        }
    }
}
