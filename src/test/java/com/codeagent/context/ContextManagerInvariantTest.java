package com.codeagent.context;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.error.ErrorCode;
import com.codeagent.hook.HookBus;
import com.codeagent.llm.ChatMessage;
import com.codeagent.llm.ChatModel;
import com.codeagent.llm.ChatResponse;
import com.codeagent.llm.ModelException;
import com.codeagent.llm.ToolCall;
import com.codeagent.llm.Usage;
import com.codeagent.tool.ToolContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 压缩不变量：摘要调用不持历史锁、切点不拆散工具配对、摘要失败只降级淘汰。 */
class ContextManagerInvariantTest {

    @TempDir
    Path temp;

    private static final class RecordingModel implements ChatModel {
        final List<ChatMessage> history;
        final boolean fail;
        final AtomicBoolean heldHistoryLock = new AtomicBoolean();
        final AtomicInteger calls = new AtomicInteger();

        RecordingModel(List<ChatMessage> history, boolean fail) {
            this.history = history;
            this.fail = fail;
        }

        @Override
        public String name() {
            return "fake-summarizer";
        }

        @Override
        public boolean supportsVision() {
            return false;
        }

        @Override
        public int contextWindow() {
            return 200_000;
        }

        @Override
        public ChatResponse call(List<ChatMessage> messages, List<Map<String, Object>> toolSchemas,
                                 DeltaSink sink) throws ModelException {
            throw new UnsupportedOperationException();
        }

        @Override
        public ChatResponse complete(String systemPrompt, String body, int maxTokens) throws ModelException {
            calls.incrementAndGet();
            heldHistoryLock.set(Thread.holdsLock(history));
            if (fail) {
                throw new ModelException(ErrorCode.E_MODEL_REJECTED, "boom");
            }
            ChatResponse r = new ChatResponse();
            r.text = "SUMMARY";
            r.usage = new Usage(100, 20, 0, 100, true);
            return r;
        }
    }

    private ContextManager manager(AgentSession s) {
        AppProps props = new AppProps();
        SettingsStore settings = mock(SettingsStore.class);
        when(settings.section(any(), eq("compact"))).thenReturn(Map.of());
        HookBus hooks = mock(HookBus.class);
        when(hooks.fire(any(), any(), any()))
                .thenReturn(new HookBus.Result(false, "", "", List.of(), List.of()));
        CompactEventBus bus = mock(CompactEventBus.class);
        return new ContextManager(props, settings, hooks, new CostAccountant(new PricingTable(props)), bus, null);
    }

    private static AgentSession session(Path ws) throws Exception {
        Files.createDirectories(ws);
        return new AgentSession("s_inv", ws, "local-stub");
    }

    private static void assertPairsIntact(List<ChatMessage> history) {
        Set<String> seenCalls = new HashSet<>();
        for (ChatMessage m : history) {
            if (m.hasToolCalls()) {
                for (ToolCall tc : m.toolCalls) {
                    seenCalls.add(tc.id);
                }
            }
            if ("tool".equals(m.role)) {
                assertTrue(seenCalls.contains(m.toolUseId), "tool 消息不得先于其 assistant(tool_calls) 出现");
            }
        }
    }

    @Test
    void summaryModelIsCalledWithoutHoldingHistoryLock() throws Exception {
        Path ws = temp.resolve("ws-lock");
        AgentSession s = session(ws);
        for (int i = 0; i < 5; i++) {
            s.history.add(ChatMessage.user("question " + i));
            s.history.add(ChatMessage.assistant("answer " + i));
        }
        ContextManager cm = manager(s);
        RecordingModel model = new RecordingModel(s.history, false);
        ToolContext ctx = new ToolContext(s, ws, s.additionalDirectories);

        ContextManager.CompressResult r = cm.compressNow(s, ctx, model, 200_000,
                "", List.of(), "", "", null);

        assertEquals("summary", r.kind());
        assertEquals("SUMMARY", r.summary());
        assertEquals(1, model.calls.get());
        assertFalse(model.heldHistoryLock.get(), "摘要模型调用期间不得持有 s.history 锁");
        assertEquals("[早前会话摘要] SUMMARY", s.history.get(0).content);
        assertEquals(7, s.history.size(), "10 条历史按 keepRecent=6 保留 6 条并折叠为 1 条摘要");
        assertEquals(1, s.compactionCalls);
        assertTrue(s.history.stream().skip(1).noneMatch(m -> String.valueOf(m.content).startsWith("[早前会话摘要]")));
    }

    @Test
    void summaryCutNeverOrphansToolMessages() throws Exception {
        Path ws = temp.resolve("ws-cut");
        AgentSession s = session(ws);
        s.history.add(ChatMessage.user("old question"));
        s.history.add(ChatMessage.assistant("old answer"));
        ChatMessage call = ChatMessage.assistant("");
        call.toolCalls.add(new ToolCall("tu_pair", "ReadFile",
                new LinkedHashMap<>(Map.of("path", "src/A.java"))));
        s.history.add(call);
        s.history.add(ChatMessage.tool("tu_pair", "1\tline one\n2\tline two\n"));
        for (int i = 0; i < 5; i++) {
            s.history.add(ChatMessage.user("filler " + i));
        }
        HistoryRewriter rewriter = new HistoryRewriter(new AppProps());
        assertEquals(2, rewriter.cutIndex(s), "切点落在 tool 消息上时必须前移到 assistant(tool_calls) 之前");

        ContextManager cm = manager(s);
        RecordingModel model = new RecordingModel(s.history, false);
        ToolContext ctx = new ToolContext(s, ws, s.additionalDirectories);
        ContextManager.CompressResult r = cm.compressNow(s, ctx, model, 200_000,
                "", List.of(), "", "", null);

        assertEquals("summary", r.kind());
        assertEquals("[早前会话摘要] SUMMARY", s.history.get(0).content);
        assertTrue(s.history.get(1).hasToolCalls(), "被保留的 assistant(tool_calls) 仍在摘要之后");
        assertEquals("tool", s.history.get(2).role);
        assertEquals("tu_pair", s.history.get(2).toolUseId);
        assertPairsIntact(s.history);
    }

    @Test
    void summaryFailureFallsBackToEvictOnly() throws Exception {
        Path ws = temp.resolve("ws-fail");
        AgentSession s = session(ws);
        ChatMessage call = ChatMessage.assistant("");
        call.toolCalls.add(new ToolCall("tu_bash", "Bash", new LinkedHashMap<>(Map.of("command", "ls"))));
        s.history.add(call);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            out.append(i).append('-').append("x".repeat(200)).append('\n');
        }
        s.history.add(ChatMessage.tool("tu_bash", out.toString()));
        for (int i = 0; i < 8; i++) {
            s.history.add(ChatMessage.user("filler " + i));
        }
        String beforeBash = s.history.get(1).content;
        ContextManager cm = manager(s);
        RecordingModel model = new RecordingModel(s.history, true);
        ToolContext ctx = new ToolContext(s, ws, s.additionalDirectories);

        ContextManager.CompressResult r = cm.compressNow(s, ctx, model, 200_000,
                "", List.of(), "", "", null);

        assertEquals("evict", r.kind());
        assertEquals(null, r.summary());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("摘要压缩失败")), r.warnings().toString());
        assertFalse(model.heldHistoryLock.get());
        assertEquals(10, s.history.size(), "摘要失败不得改写历史");
        assertTrue(s.history.stream().noneMatch(m -> String.valueOf(m.content).startsWith("[早前会话摘要]")));
        assertTrue(s.history.get(1).content.length() < beforeBash.length(), "失败时保留分级淘汰结果");
        assertPairsIntact(s.history);
    }

    @Test
    void evictTierIntervalAndPromptAssembly() {
        AppProps props = new AppProps();
        props.setEvictEveryRounds(3);
        CompactionPlanner planner = new CompactionPlanner(props);

        assertTrue(planner.skipEvictTier(false, "evict", 4), "未到间隔轮次的 evict 档跳过");
        assertFalse(planner.skipEvictTier(false, "evict", 6), "间隔轮次执行");
        assertFalse(planner.skipEvictTier(false, "summary", 4), "摘要档不受间隔限制");
        assertFalse(planner.skipEvictTier(true, "evict", 4), "手动 /compact 不受间隔限制");

        String prompt = CompactionPlanner.buildPrompt(true, "只保留编译错误");
        assertTrue(prompt.contains(SummaryInvoker.MERGE_INSTRUCTION), "合并旧摘要时必须带合并指令");
        assertTrue(prompt.contains("只保留编译错误"), "聚焦指示必须进入摘要提示");
    }
}
