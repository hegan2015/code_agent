package com.codeagent.context;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.hook.HookBus;
import com.codeagent.hook.HookEvent;
import com.codeagent.llm.ChatMessage;
import com.codeagent.llm.ChatModel;
import com.codeagent.llm.ModelCatalog;
import com.codeagent.observability.MetricsRegistry;
import com.codeagent.tool.ToolContext;
import com.codeagent.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 上下文预算、压缩编排与对外门面。
 * 决策在 {@link CompactionPlanner}，历史改写与尾注入在 {@link HistoryRewriter}，
 * 摘要模型调用在 {@link SummaryInvoker}（调用期间绝不持有历史锁）；
 * 保住 assistant(tool_calls) 与 tool 的配对（红线 7）。
 */
@Component
public class ContextManager {

    private static final Logger log = LoggerFactory.getLogger(ContextManager.class);

    static final String SUMMARY_PROMPT = SummaryInvoker.SUMMARY_PROMPT;

    static final String ARG_STUB = HistoryRewriter.ARG_STUB;
    static final String BASH_TRUNC_MARK = HistoryRewriter.BASH_TRUNC_MARK;
    /** 送进摘要模型的单条正文上限：摘要要的是决策与路径，不是逐字正文。 */
    static final int SUMMARY_RENDER_CAP = 500;

    /** 证据锚点：压缩前从工具结果提取的 file:line，附内容前缀哈希，压缩后仍随宿主尾消息注入。 */
    static final String ANCHOR_KEY = HistoryRewriter.ANCHOR_KEY;
    static final int ANCHOR_CAP = HistoryRewriter.ANCHOR_CAP;

    /** 每张图的预算折算：DeepSeek 官方视觉上限 1024 token/图（先缩放再计），各视觉模型同量级。 */
    public static final int IMAGE_TOKEN_ESTIMATE = 1024;

    private final AppProps props;
    private final SettingsStore settings;
    private final HookBus hooks;
    private final CostAccountant cost;
    private final CompactEventBus bus;
    private final CompactionPlanner planner;
    private final HistoryRewriter rewriter;
    private final SummaryInvoker summaries = new SummaryInvoker();
    private volatile MetricsRegistry metrics;

    @Autowired(required = false)
    public void setMetrics(MetricsRegistry metrics) {
        this.metrics = metrics;
    }

    /** toolSchemas 的全量序列化长度：同一轮预算算 3–4 次，按列表实例缓存。 */
    private record SchemaChars(List<Map<String, Object>> ref, int chars) {
    }

    private final Map<String, SchemaChars> schemaChars = new ConcurrentHashMap<>();

    private int toolChars(AgentSession s, List<Map<String, Object>> toolSchemas) {
        if (toolSchemas == null || toolSchemas.isEmpty()) {
            return 0;
        }
        SchemaChars c = schemaChars.get(s.id);
        if (c != null && c.ref() == toolSchemas) {
            return c.chars();
        }
        int chars = Json.write(toolSchemas).length();
        schemaChars.put(s.id, new SchemaChars(toolSchemas, chars));
        return chars;
    }

    public ContextManager(AppProps props, SettingsStore settings, HookBus hooks, CostAccountant cost,
                          CompactEventBus bus, ModelCatalog models) {
        this.props = props;
        this.settings = settings;
        this.hooks = hooks;
        this.cost = cost;
        this.bus = bus;
        this.planner = new CompactionPlanner(props);
        this.rewriter = new HistoryRewriter(props);
    }

    public BudgetBreakdown budget(AgentSession s, String systemPrompt, List<Map<String, Object>> toolSchemas,
                                  String skillMeta, String memory) {
        return budget(s, systemPrompt, toolSchemas, skillMeta, memory, props.getContextWindow());
    }

    /** 压缩/预算判定以当前模型真实窗口为准，取不到时才退回全局兜底值。 */
    public int windowFor(ChatModel model) {
        int w = model == null ? 0 : model.contextWindow();
        return w > 0 ? w : props.getContextWindow();
    }

    public BudgetBreakdown budget(AgentSession s, String systemPrompt, List<Map<String, Object>> toolSchemas,
                                  String skillMeta, String memory, ChatModel model) {
        return budget(s, systemPrompt, toolSchemas, skillMeta, memory, windowFor(model));
    }

    public BudgetBreakdown budget(AgentSession s, String systemPrompt, List<Map<String, Object>> toolSchemas,
                                  String skillMeta, String memory, int window) {
        int sysChars = len(systemPrompt);
        int toolChars = toolChars(s, toolSchemas);
        int skillChars = len(skillMeta);
        int memChars = len(memory);
        int msgChars;
        int imageCount;
        synchronized (s.history) {
            // 图片 dataURL 按字符计会把一张截图放大成几十万 token；文本走字符估算，图片按视觉上限单独折算。
            msgChars = s.history.stream().mapToInt(ChatMessage::textChars).sum();
            imageCount = s.history.stream().mapToInt(m -> m.images.size()).sum();
        }
        // 尾注入台账与步骤只进请求不进历史，但必须计入预算，与真实线上报文一致
        msgChars += len(hostTail(s));
        int totalChars = sysChars + toolChars + skillChars + memChars + msgChars;
        double ratio = s.charToTokenRatio;
        int sys = (int) (sysChars * ratio);
        int tools = (int) (toolChars * ratio);
        int skills = (int) (skillChars * ratio);
        int mem = (int) (memChars * ratio);
        int msgs = (int) (msgChars * ratio) + IMAGE_TOKEN_ESTIMATE * imageCount;
        int total = sys + tools + skills + mem + msgs;
        s.lastTotalChars = totalChars;
        s.lastImageCount = imageCount;
        return new BudgetBreakdown(sys, tools, skills, mem, msgs, total, window,
                window <= 0 ? 0 : (double) total / window,
                s.lastPromptTokens > 0 ? "EMA 校准（实测 usage / 全口径字符）" : "保守初值（未校准）");
    }

    /** 用真实 usage 校准系数，分母必须是全口径字符数；图片 token 单独扣除，避免 base64 污染文本系数。 */
    public void calibrate(AgentSession s, int promptTokens) {
        if (promptTokens <= 0 || s.lastTotalChars <= 0) {
            return;
        }
        int textTokens = Math.max(0, promptTokens - IMAGE_TOKEN_ESTIMATE * s.lastImageCount);
        double observed = (double) textTokens / s.lastTotalChars;
        s.charToTokenRatio = 0.3 * observed + 0.7 * s.charToTokenRatio;
        s.lastPromptTokens = promptTokens;
    }

    public record CompressResult(boolean rejected, boolean changed, String kind, int before, int after,
                                 String summary, List<String> warnings) {
    }

    /** window 为会话模型的窗口（阈值分母）；model 仅用于生成摘要与记账，两者可能不同（auto 路由）。 */
    public CompressResult compressIfNeeded(AgentSession s, ToolContext ctx, ChatModel model, int window,
                                           String systemPrompt, List<Map<String, Object>> toolSchemas,
                                           String skillMeta, String memory) {
        return compress(s, ctx, model == null ? List.of() : List.of(model), window,
                systemPrompt, toolSchemas, skillMeta, memory, false, null);
    }

    /** 摘要候选按优先级依次尝试（健康/便宜在前，主模型兜底）；全部失败才保留 evict-only。 */
    public CompressResult compressIfNeeded(AgentSession s, ToolContext ctx, List<ChatModel> candidates,
                                           ChatModel main, int window,
                                           String systemPrompt, List<Map<String, Object>> toolSchemas,
                                           String skillMeta, String memory) {
        return compress(s, ctx, CompactionPlanner.mergeCandidates(candidates, main), window,
                systemPrompt, toolSchemas, skillMeta, memory, false, null);
    }

    /** /compact：跳过阈值判断立即压缩，可带聚焦指示。 */
    public CompressResult compressNow(AgentSession s, ToolContext ctx, ChatModel model, int window,
                                      String systemPrompt, List<Map<String, Object>> toolSchemas,
                                      String skillMeta, String memory, String focus) {
        return compress(s, ctx, model == null ? List.of() : List.of(model), window,
                systemPrompt, toolSchemas, skillMeta, memory, true, focus);
    }

    private CompressResult compress(AgentSession s, ToolContext ctx, List<ChatModel> candidates, int window,
                                    String systemPrompt, List<Map<String, Object>> toolSchemas,
                                    String skillMeta, String memory, boolean force, String focus) {
        CompressResult cr = compressInternal(s, ctx, candidates, window, systemPrompt, toolSchemas,
                skillMeta, memory, force, focus);
        MetricsRegistry m = metrics;
        if (m != null && cr.changed()) {
            String kind = cr.kind() == null ? "unknown" : cr.kind();
            m.inc("context.compactions", "kind", kind);
            m.add("context.compaction.saved_tokens", Math.max(0, cr.before() - cr.after()), "kind", kind);
        }
        return cr;
    }

    private CompressResult compressInternal(AgentSession s, ToolContext ctx, List<ChatModel> candidates, int window,
                                            String systemPrompt, List<Map<String, Object>> toolSchemas,
                                            String skillMeta, String memory, boolean force, String focus) {
        CompactSettings cfg = CompactSettings.resolve(settings, s.workspace,
                props.getCompactEvictRatio(), props.getCompactSummaryRatio(), props.isCompactAdaptive());
        bus.markMerged(s.id, false);
        List<String> warnings = new ArrayList<>();
        BudgetBreakdown b = budget(s, systemPrompt, toolSchemas, skillMeta, memory, window);
        int before = b.total();
        cfg = cfg.adapt(s.cacheHitTokens, s.promptTokens, b.ratio(), s.cost);
        // enabled=false 只关自动压缩；force（手动 /compact）是用户显式命令，优先于开关
        if (!CompactionPlanner.shouldCompact(force, cfg, b.ratio())) {
            return new CompressResult(false, false, null, before, before, null, warnings);
        }
        int historySize;
        synchronized (s.history) {
            historySize = s.history.size();
        }
        if (planner.tooShort(historySize)) {
            warnings.add("历史仅 " + historySize + " 条，不足可压缩量（保留最近 "
                    + planner.keepRecent() + " 条），未做摘要");
            if (planner.rejectRatio(b.ratio())) {
                return new CompressResult(true, false, null, before, before, null, warnings);
            }
            return new CompressResult(false, false, null, before, before, null, warnings);
        }

        Map<String, Object> prePayload = new LinkedHashMap<>();
        prePayload.put("before_tokens", before);
        prePayload.put("trigger", b.ratio() >= cfg.summaryRatio() ? "summary" : "evict");
        HookBus.Result pre = hooks.fire(HookEvent.PRE_COMPACT, s, prePayload);
        warnings.addAll(pre.warnings());
        if (pre.blocked()) {
            warnings.add("压缩被 Hook 阻断：" + pre.reason());
            return new CompressResult(false, false, null, before, before, null, warnings);
        }

        Map<String, Object> starting = new LinkedHashMap<>();
        starting.put("before_tokens", before);
        starting.put("trigger", force ? "manual" : prePayload.get("trigger"));
        starting.put("evict_ratio", cfg.evictRatio());
        starting.put("summary_ratio", cfg.summaryRatio());
        starting.put("adaptive", cfg.adaptive());
        bus.emit(s.id, "compacting", starting);

        /* 批处理淘汰：压缩改写历史会打断服务端提示缓存，evict 档（未到摘要阈值）可按间隔轮次跳过，
           摘要档与手动 /compact 始终立即执行。默认 1 = 每轮都评估，行为与旧版一致。 */
        if (planner.skipEvictTier(force, String.valueOf(prePayload.get("trigger")), s.rounds.get())) {
            return new CompressResult(false, false, null, before, before, null, warnings);
        }

        boolean evicted = rewriter.evict(s);
        if (evicted) {
            s.extra.put("compact_evicted_round", s.rounds.get());
        }
        rewriter.captureAnchors(s, ctx);
        BudgetBreakdown afterEvict = budget(s, systemPrompt, toolSchemas, skillMeta, memory, window);
        if (!force && afterEvict.ratio() < cfg.summaryRatio()) {
            if (planner.rejectRatio(afterEvict.ratio())) {
                return new CompressResult(true, evicted, "evict", before, afterEvict.total(), null, warnings);
            }
            return new CompressResult(false, evicted, evicted ? "evict" : null, before,
                    afterEvict.total(), null, warnings);
        }

        int cut = rewriter.cutIndex(s);
        if (cut <= 0) {
            return new CompressResult(planner.rejectRatio(afterEvict.ratio()), evicted,
                    "evict", before, afterEvict.total(), null, warnings);
        }
        List<ChatMessage> old;
        synchronized (s.history) {
            old = new ArrayList<>(s.history.subList(0, cut));
        }
        // 增量摘要：history[0] 若是既有摘要则单独置顶全文渲染（不截断），且不在淘汰区重复渲染
        boolean mergedPrevious = false;
        int renderFrom = 0;
        ChatMessage head = old.get(0);
        if (head.content != null && head.content.startsWith("[早前会话摘要]")) {
            mergedPrevious = true;
            renderFrom = 1;
        }
        int renderCap = planner.renderCap();
        List<String> anchors = HistoryRewriter.anchors(s);
        String render = HistoryRewriter.renderSummaryInput(s, old, renderFrom, renderCap, anchors);
        String prompt = CompactionPlanner.buildPrompt(mergedPrevious, focus);
        // 摘要模型调用不持任何历史锁：历史快照已在上面取出，模型耗时数十秒也不能阻塞其他读写
        SummaryInvoker.Outcome outcome = summaries.invoke(s,
                planner.usableSummarizers(candidates, null, render.length()),
                prompt, render, planner.summaryOutputTokens());
        if (!outcome.succeeded()) {
            Exception lastErr = outcome.error();
            log.warn("compact summary fail session={} before={} after_evict={} msg={}",
                    s.id, before, afterEvict.total(), lastErr == null ? "no summarizer output" : lastErr.getMessage());
            warnings.add("摘要压缩失败，保留分级淘汰结果："
                    + (lastErr == null ? "无可用摘要模型" : lastErr.getMessage()));
            return new CompressResult(false, evicted, "evict", before, afterEvict.total(), null, warnings);
        }
        String summary = outcome.summary();
        s.compactionCalls++;
        cost.record(s, outcome.model().name(), outcome.response().usage, "compaction");
        s.extra.put("compact_summarized_round", s.rounds.get());
        rewriter.applySummary(s, cut, summary);
        BudgetBreakdown after = budget(s, systemPrompt, toolSchemas, skillMeta, memory, window);
        bus.markMerged(s.id, mergedPrevious);
        return new CompressResult(planner.rejectRatio(after.ratio()), true, "summary",
                before, after.total(), summary, warnings);
    }

    /** 台账+步骤尾注入去抖：首轮、摘要压缩后、内容变化时才注入，避免每轮重复发送同一段。 */
    public static boolean shouldInjectHostTail(boolean firstRound, boolean summarized, boolean changedSinceLast) {
        return HistoryRewriter.shouldInjectHostTail(firstRound, summarized, changedSinceLast);
    }

    /** 任务台账、本轮步骤、逐字需求与假设以宿主尾消息注入：只进本轮请求、不进历史，系统提示前缀保持稳定以便命中缓存。 */
    public static String hostTail(AgentSession s) {
        return HistoryRewriter.hostTail(s);
    }

    /** 摘要输入渲染（保留原入口，实现位于 {@link HistoryRewriter}）。 */
    static String renderSummaryInput(AgentSession s, List<ChatMessage> old, int renderFrom, int cap,
                                     List<String> anchors) {
        return HistoryRewriter.renderSummaryInput(s, old, renderFrom, cap, anchors);
    }

    /** 压缩前采集证据锚点（保留原入口，实现位于 {@link HistoryRewriter}）。 */
    private void captureAnchors(AgentSession s, ToolContext ctx) {
        rewriter.captureAnchors(s, ctx);
    }

    @SuppressWarnings("unchecked")
    static List<String> anchors(AgentSession s) {
        return HistoryRewriter.anchors(s);
    }

    /** 文件前 64KB 的 SHA-256 前 8 位：够区分内容版本，又不读整文件。 */
    static String shortHash(Path file) {
        return HistoryRewriter.shortHash(file);
    }

    /** 分级淘汰（保留原入口，实现位于 {@link HistoryRewriter}）。 */
    boolean evict(AgentSession s) {
        return rewriter.evict(s);
    }

    /** 旧写工具调用只留路径：整文件正文留在 history 里会随每轮请求反复重发。 */
    static boolean stubWriteArgs(ChatMessage m) {
        return HistoryRewriter.stubWriteArgs(m);
    }

    /** 淘汰旧读取结果为首尾轻量摘要（保留原入口，实现位于 {@link HistoryRewriter}）。 */
    static String evictDigest(String toolName, String text) {
        return HistoryRewriter.evictDigest(toolName, text);
    }

    /** 首尾各留 20 行；结果视为不动点（保留原入口，实现位于 {@link HistoryRewriter}）。 */
    static String truncateBashOutput(String text) {
        return HistoryRewriter.truncateBashOutput(text);
    }

    private int len(String s) {
        return s == null ? 0 : s.length();
    }
}
