package com.codeagent.context;

import com.codeagent.agent.AgentSession;
import com.codeagent.agent.SystemPrompts;
import com.codeagent.llm.ChatMessage;
import com.codeagent.llm.ToolCall;
import com.codeagent.tool.ToolContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContextTokenSavingTest {

    @TempDir
    Path temp;

    private static ChatMessage assistantWith(String tool, Map<String, Object> args) {
        ChatMessage m = ChatMessage.assistant("");
        m.toolCalls.add(new ToolCall("tu_1", tool, args));
        return m;
    }

    @Test
    void writeBodyStubbedButPathAndIdentityKept() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("path", "src/A.java");
        args.put("content", "x".repeat(5000));
        ChatMessage m = assistantWith("WriteFile", args);

        assertTrue(ContextManager.stubWriteArgs(m));
        assertEquals("src/A.java", m.toolCalls.get(0).arguments.get("path"));
        assertEquals(ContextManager.ARG_STUB, m.toolCalls.get(0).arguments.get("content"));
        assertEquals("tu_1", m.toolCalls.get(0).id);
        assertEquals("WriteFile", m.toolCalls.get(0).name);
        assertFalse(ContextManager.stubWriteArgs(m), "重复淘汰必须幂等");
    }

    @Test
    void editBodiesStubbedAndReadToolsUntouched() {
        Map<String, Object> edit = new LinkedHashMap<>();
        edit.put("path", "src/B.java");
        edit.put("old_string", "old body");
        edit.put("new_string", "new body");
        ChatMessage em = assistantWith("EditFile", edit);
        assertTrue(ContextManager.stubWriteArgs(em));
        assertEquals(ContextManager.ARG_STUB, em.toolCalls.get(0).arguments.get("old_string"));
        assertEquals(ContextManager.ARG_STUB, em.toolCalls.get(0).arguments.get("new_string"));

        Map<String, Object> grep = new LinkedHashMap<>();
        grep.put("pattern", "some-pattern");
        ChatMessage gm = assistantWith("Grep", grep);
        assertFalse(ContextManager.stubWriteArgs(gm));
        assertEquals("some-pattern", gm.toolCalls.get(0).arguments.get("pattern"));
    }

    @Test
    void bashTruncationReachesFixedPoint() {
        String long1 = "line-".repeat(40) + "\n";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            sb.append(i).append("-").append(long1);
        }
        String once = ContextManager.truncateBashOutput(sb.toString());
        assertTrue(once.contains("[中间省略 "));
        assertTrue(once.length() < sb.length());
        assertEquals(once, ContextManager.truncateBashOutput(once), "重复淘汰必须幂等，否则每轮都发压缩卡");
    }

    @Test
    void repeatedEvictOnSameHistoryReportsNoChange() throws Exception {
        Path ws = temp.resolve("ws2");
        AgentSession s = new AgentSession("s2", ws, "local-stub");
        ChatMessage call = ChatMessage.assistant("");
        call.toolCalls.add(new ToolCall("tu_9", "Bash", new LinkedHashMap<>(Map.of("command", "ls"))));
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            out.append(i).append('-').append("x".repeat(200)).append('\n');
        }
        s.history.add(call);
        s.history.add(ChatMessage.tool("tu_9", out.toString()));

        ContextManager cm = new ContextManager(new com.codeagent.config.AppProps(), null, null, null, null, null);
        java.lang.reflect.Method ev = ContextManager.class.getDeclaredMethod("evict", AgentSession.class);
        ev.setAccessible(true);
        assertEquals(Boolean.TRUE, ev.invoke(cm, s), "首次淘汰应截断长 Bash 输出");
        assertEquals(Boolean.FALSE, ev.invoke(cm, s), "同一历史再次淘汰必须无变更，否则每轮都发「节省 0」压缩卡");
    }

    @Test
    void evictDigestKeepsHeadTailAndSavesMostTokens() {
        StringBuilder body = new StringBuilder("1\tclass A {\n");
        for (int i = 0; i < 200; i++) {
            body.append(i).append("\tint field").append(i).append(" = ").append(i).append(";\n");
        }
        body.append("202\t}\n");
        String digest = ContextManager.evictDigest("ReadFile", body.toString());
        assertTrue(digest.startsWith("[已读取摘要]"), digest);
        assertTrue(digest.contains("…已省略 "), "长结果必须标注省略行数");
        assertTrue(digest.contains("class A {"), "头部保留");
        assertTrue(digest.contains("}\n"), "尾部保留");
        assertTrue(digest.length() < body.length() / 3, "摘要应显著小于原文");

        String shortBody = "1\tl1\n2\tl2\n";
        String keep = ContextManager.evictDigest("Grep", shortBody);
        assertTrue(keep.contains("1\tl1") && keep.contains("2\tl2"));
    }

    @Test
    void evictingReadFileResultInvalidatesReadState() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws3"));
        Files.writeString(ws.resolve("a.txt"), "l1\nl2\n");
        AgentSession s = new AgentSession("s3", ws, "local-stub");
        s.readState.put("a.txt", new AgentSession.ReadState(1L, "h", true));
        ChatMessage call = ChatMessage.assistant("");
        call.toolCalls.add(new ToolCall("tu_r", "ReadFile", new LinkedHashMap<>(Map.of("path", "a.txt"))));
        s.history.add(call);
        s.history.add(ChatMessage.tool("tu_r", "1\tl1\n2\tl2\n"));
        for (int i = 0; i < 8; i++) {
            s.history.add(ChatMessage.user("filler " + i));
        }

        ContextManager cm = new ContextManager(new com.codeagent.config.AppProps(), null, null, null, null, null);
        java.lang.reflect.Method ev = ContextManager.class.getDeclaredMethod("evict", AgentSession.class);
        ev.setAccessible(true);
        assertEquals(Boolean.TRUE, ev.invoke(cm, s));
        assertFalse(s.readState.containsKey("a.txt"),
                "正文被占位后读状态必须失效，否则重读会被误判「未变更」拿不到内容");
    }

    @Test
    void summaryInputKeepsPinnedConstraintsOpenTasksAndAnchors() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws-sum"));
        Files.createDirectories(ws.resolve(".codeagent/tasks"));
        Files.writeString(ws.resolve(".codeagent/tasks/s_sum.json"), """
                {"version":1,"rev":2,"tasks":[
                  {"id":"t_open","content":"补齐失败归类","status":"in_progress","acceptance":"./mvnw -o test","note":"进行中"},
                  {"id":"t_done","content":"已完成的旧任务","status":"completed","acceptance":"true"},
                  {"id":"t_drop","content":"放弃的任务","status":"dropped","drop_reason":"不需要"}
                ]}""");
        AgentSession s = new AgentSession("s_sum", ws, "local-stub");
        s.pinnedConstraints.add("不得改动数据库配置");
        List<ChatMessage> old = List.of(ChatMessage.user("请按约束完成"));

        String render = ContextManager.renderSummaryInput(s, old, 0, 500, List.of("src/A.java:1 #abcd1234"));

        assertTrue(render.contains("不得改动数据库配置"), "硬约束必须进入摘要输入并要求保留");
        assertTrue(render.contains("t_open") && render.contains("补齐失败归类")
                && render.contains("in_progress") && render.contains("验收：./mvnw -o test"),
                "未完成任务台账必须逐项进入摘要输入：" + render);
        assertFalse(render.contains("t_done"), "已完成任务不应挤占摘要保真输入");
        assertFalse(render.contains("t_drop"), "已放弃任务不应挤占摘要保真输入");
        assertTrue(render.contains("src/A.java:1 #abcd1234"), "证据锚点必须保留");
        assertTrue(ContextManager.SUMMARY_PROMPT.contains("未完成任务台账"), "摘要提示必须要求逐项保留台账");
        assertTrue(ContextManager.SUMMARY_PROMPT.contains("用户硬约束") && ContextManager.SUMMARY_PROMPT.contains("证据锚点"));
    }

    @Test
    void compressionKeepsEvidenceAnchors() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws4"));
        Files.createDirectories(ws.resolve("src"));
        Files.writeString(ws.resolve("src/A.java"), "class A {}\n");
        AgentSession s = new AgentSession("s4", ws, "local-stub");
        ChatMessage call = ChatMessage.assistant("");
        call.toolCalls.add(new ToolCall("tu_a", "ReadFile", new LinkedHashMap<>(Map.of("path", "src/A.java"))));
        s.history.add(call);
        s.history.add(ChatMessage.tool("tu_a", "1\tclass A {}\n"));

        ContextManager cm = new ContextManager(new com.codeagent.config.AppProps(), null, null, null, null, null);
        java.lang.reflect.Method cap = ContextManager.class.getDeclaredMethod(
                "captureAnchors", AgentSession.class, ToolContext.class);
        cap.setAccessible(true);
        cap.invoke(cm, s, new ToolContext(s, ws, s.additionalDirectories));

        var anchors = ContextManager.anchors(s);
        assertTrue(anchors.stream().anyMatch(a -> a.startsWith("src/A.java:1 #")), anchors.toString());
        String tail = ContextManager.hostTail(s);
        assertTrue(tail.contains("[证据锚点]"));
        assertTrue(tail.contains("src/A.java:1"));
        assertTrue(ContextManager.shortHash(ws.resolve("src/A.java")).startsWith("#"));
    }

    @Test
    void hostTailInjectedOnlyWhenNeeded() {
        assertTrue(ContextManager.shouldInjectHostTail(true, false, false), "本轮首轮必须注入");
        assertFalse(ContextManager.shouldInjectHostTail(false, false, false), "内容未变且非首轮不重复注入");
        assertTrue(ContextManager.shouldInjectHostTail(false, false, true), "内容变化必须注入");
        assertTrue(ContextManager.shouldInjectHostTail(false, true, false), "摘要压缩丢失历史后必须重注入");
    }

    @Test
    void ledgerAndStepsGoToHostTailNotSystemPrompt() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        Files.createDirectories(ws.resolve(".codeagent/tasks"));
        Files.writeString(ws.resolve(".codeagent/tasks/s1.json"),
                "{\"version\":1,\"rev\":3,\"tasks\":[{\"id\":\"t_1\",\"content\":\"任务乙\",\"status\":\"pending\"}]}");
        Files.createDirectories(ws.resolve(".codeagent/todos"));
        Files.writeString(ws.resolve(".codeagent/todos/s1.json"),
                "[{\"content\":\"步骤甲\",\"status\":\"in_progress\"}]");
        AgentSession s = new AgentSession("s1", ws, "local-stub");

        String tail = ContextManager.hostTail(s);
        assertTrue(tail.startsWith("[宿主注入]"));
        assertTrue(tail.contains("- [pending] 任务乙（t_1）"), "台账必须注入宿主尾");
        assertTrue(tail.contains("[本轮执行步骤]"));
        assertTrue(tail.contains("- [in_progress] 步骤甲"), "本轮步骤必须注入宿主尾");

        ToolContext ctx = new ToolContext(s, ws, s.additionalDirectories);
        assertFalse(SystemPrompts.main(s, ctx, "", "").contains("步骤甲"),
                "系统提示不得再携带待办，否则 prompt cache 前缀每轮失效");

        Files.delete(ws.resolve(".codeagent/todos/s1.json"));
        String onlyLedger = ContextManager.hostTail(s);
        assertTrue(onlyLedger.contains("任务乙"), "步骤清空后仍注入台账");
        assertFalse(onlyLedger.contains("[本轮执行步骤]"), "无步骤时不得出现空步骤段");
    }

    @Test
    void imageCountedAsFixedTokensNotBase64Chars() {
        Path ws = temp.resolve("ws-img");
        AgentSession s = new AgentSession("s_img", ws, "local-stub");
        s.history.add(ChatMessage.user("看看这张图", List.of("data:image/png;base64," + "A".repeat(875_000))));

        ContextManager cm = new ContextManager(new com.codeagent.config.AppProps(), null, null, null, null, null);
        BudgetBreakdown b = cm.budget(s, "", java.util.List.of(), "", "");

        assertTrue(b.messages() >= ContextManager.IMAGE_TOKEN_ESTIMATE
                        && b.messages() < ContextManager.IMAGE_TOKEN_ESTIMATE + 100,
                "一张图按视觉上限折算固定 token，不得按 87.5 万 base64 字符放大：" + b.messages());
        assertTrue(b.total() < 5_000, "图片不得再把窗口占满：" + b.total());
        assertEquals(1, s.lastImageCount);
    }

    @Test
    void budgetRatioFollowsGivenWindowNotGlobalFallback() {
        Path ws = temp.resolve("ws-win");
        AgentSession s = new AgentSession("s_win", ws, "local-stub");
        s.charToTokenRatio = 1.0;
        s.history.add(ChatMessage.user("x".repeat(60_000)));

        ContextManager cm = new ContextManager(new com.codeagent.config.AppProps(), null, null, null, null, null);
        BudgetBreakdown small = cm.budget(s, "", java.util.List.of(), "", "", 128_000);
        BudgetBreakdown large = cm.budget(s, "", java.util.List.of(), "", "", 1_000_000);

        assertTrue(small.ratio() > 0.4, "128k 窗口下 6 万字符应接近半窗：" + small.ratio());
        assertTrue(large.ratio() < 0.1, "1M 窗口下同一历史只占几个百分点：" + large.ratio());
        assertEquals(1_000_000, large.window());
    }

    @Test
    void evictDropsOnlyOlderImagesAndKeepsLatest() throws Exception {
        Path ws = temp.resolve("ws-evict-img");
        AgentSession s = new AgentSession("s_evict_img", ws, "local-stub");
        s.history.add(ChatMessage.user("图一", java.util.List.of("data:image/png;base64,AAA")));
        s.history.add(ChatMessage.user("图二", java.util.List.of("data:image/png;base64,BBB")));
        s.history.add(ChatMessage.user("图三（最新）", java.util.List.of("data:image/png;base64,CCC")));

        ContextManager cm = new ContextManager(new com.codeagent.config.AppProps(), null, null, null, null, null);
        java.lang.reflect.Method ev = ContextManager.class.getDeclaredMethod("evict", AgentSession.class);
        ev.setAccessible(true);

        assertEquals(Boolean.TRUE, ev.invoke(cm, s));
        assertTrue(s.history.get(0).images.isEmpty());
        assertTrue(s.history.get(0).content.contains("图片已省略 1 张"));
        assertTrue(s.history.get(1).images.isEmpty());
        assertFalse(s.history.get(2).images.isEmpty(), "最新一条用户消息的图片必须保留");
        assertEquals(1, s.history.get(2).images.size());
        assertEquals(Boolean.FALSE, ev.invoke(cm, s), "重复淘汰必须幂等");
    }

    @Test
    void calibrationSubtractsImageTokensFromTextRatio() {
        Path ws = temp.resolve("ws-cal");
        AgentSession s = new AgentSession("s_cal", ws, "local-stub");
        s.charToTokenRatio = 0.2;
        s.history.add(ChatMessage.user("x".repeat(1_000),
                java.util.List.of("data:image/png;base64," + "A".repeat(400_000))));

        ContextManager cm = new ContextManager(new com.codeagent.config.AppProps(), null, null, null, null, null);
        cm.budget(s, "", java.util.List.of(), "", "");
        assertEquals(1_000 + ContextManager.hostTail(s).length(), s.lastTotalChars,
                "校准分母只统计文本字符，不把 base64 算进去");

        // 实测 1524 tokens = 500 文本 + 1024 图片：扣除图片后 observed=0.5，EMA 后应为 0.29
        cm.calibrate(s, 500 + ContextManager.IMAGE_TOKEN_ESTIMATE);
        assertEquals(0.3 * 0.5 + 0.7 * 0.2, s.charToTokenRatio, 1e-9);
    }

    @Test
    void hostTailInjectsReadLedgerWithoutBodies() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws"));
        AgentSession s = new AgentSession("s", ws, "local-stub");
        s.recordReadLedger("src/A.java", "abcdef1234567890", 120, true);
        s.recordReadLedger("src/B.java", "ffeedd0011223344", 8, false);

        String tail = ContextManager.hostTail(s);
        assertTrue(tail.contains("[已读文件台账]"), tail);
        assertTrue(tail.contains("src/A.java"));
        assertTrue(tail.contains("#abcdef12"), "只展示 8 位哈希前缀");
        assertTrue(tail.contains("部分"), "分段读必须标注部分");
        assertFalse(tail.contains("body"), "台账不得携带文件正文");
    }

    @Test
    void focusFilesGoToHostTailNotSystemPrompt() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws-focus"));
        AgentSession s = new AgentSession("s_focus", ws, "local-stub");
        s.touchFocus("src/A.java");
        ToolContext ctx = new ToolContext(s, ws, s.additionalDirectories);

        String tail = ContextManager.hostTail(s);
        assertTrue(tail.contains("[会话焦点文件]"), tail);
        assertTrue(tail.contains("src/A.java"));
        assertFalse(SystemPrompts.main(s, ctx, "", "").contains("src/A.java"),
                "焦点每轮都在变，放系统提示等于每轮改写前缀、打断服务端缓存");
    }

    @Test
    void readLedgerRenderingIsStableAcrossRounds() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws-ledger"));
        AgentSession s = new AgentSession("s_ledger", ws, "local-stub");
        s.recordReadLedger("src/A.java", "abcdef1234567890", 120, true);
        String before = ContextManager.hostTail(s);
        assertFalse(before.contains("轮"), "台账渲染不得带轮号，否则尾注入哈希每轮都变、去抖失效");
        s.rounds.incrementAndGet();
        s.rounds.incrementAndGet();
        assertEquals(before, ContextManager.hostTail(s), "只推进轮次不应改变尾注入内容");
    }

    @Test
    void evictDowngradesReadLedgerToPartial() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws-downgrade"));
        Files.writeString(ws.resolve("a.txt"), "l1\nl2\n");
        AgentSession s = new AgentSession("s_dg", ws, "local-stub");
        s.recordReadLedger("a.txt", "abcdef1234567890", 2, true);
        ChatMessage call = ChatMessage.assistant("");
        call.toolCalls.add(new ToolCall("tu_dg", "ReadFile", new LinkedHashMap<>(Map.of("path", "a.txt"))));
        s.history.add(call);
        s.history.add(ChatMessage.tool("tu_dg", "1\tl1\n2\tl2\n"));
        for (int i = 0; i < 8; i++) {
            s.history.add(ChatMessage.user("filler " + i));
        }

        ContextManager cm = new ContextManager(new com.codeagent.config.AppProps(), null, null, null, null, null);
        java.lang.reflect.Method ev = ContextManager.class.getDeclaredMethod("evict", AgentSession.class);
        ev.setAccessible(true);
        assertEquals(Boolean.TRUE, ev.invoke(cm, s));
        assertFalse(s.readLedger.get("a.txt").full(),
                "正文被淘汰后台账不能再声称整篇读过，否则模型凭记忆复述");
        assertTrue(ContextManager.hostTail(s).contains("部分"));
    }

    @Test
    void oldFailedBashOutputIsDigestedAndIdempotent() throws Exception {
        Path ws = Files.createDirectories(temp.resolve("ws-failbash"));
        AgentSession s = new AgentSession("s_fb", ws, "local-stub");
        ChatMessage call = ChatMessage.assistant("");
        call.toolCalls.add(new ToolCall("tu_fb", "Bash", new LinkedHashMap<>(Map.of("command", "make"))));
        StringBuilder out = new StringBuilder("exit_code=1\n");
        for (int i = 0; i < 200; i++) {
            out.append("step ").append(i).append(' ').append("x".repeat(80)).append('\n');
        }
        out.append("error: undefined reference to foo\n");
        s.history.add(call);
        s.history.add(ChatMessage.tool("tu_fb", out.toString()));
        for (int i = 0; i < 8; i++) {
            s.history.add(ChatMessage.user("filler " + i));
        }

        ContextManager cm = new ContextManager(new com.codeagent.config.AppProps(), null, null, null, null, null);
        java.lang.reflect.Method ev = ContextManager.class.getDeclaredMethod("evict", AgentSession.class);
        ev.setAccessible(true);
        assertEquals(Boolean.TRUE, ev.invoke(cm, s), "保留窗口外的失败输出也该摘要，不能每轮重发");
        String kept = s.history.get(1).content;
        assertTrue(kept.contains("error: undefined reference to foo"), "关键错误行必须保留");
        assertTrue(kept.length() < out.length() / 2);
        assertEquals(Boolean.FALSE, ev.invoke(cm, s), "摘要必须幂等");
    }
}
