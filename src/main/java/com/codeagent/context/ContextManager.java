package com.codeagent.context;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import com.codeagent.hook.HookBus;
import com.codeagent.hook.HookEvent;
import com.codeagent.llm.ChatMessage;
import com.codeagent.llm.ChatModel;
import com.codeagent.llm.ChatResponse;
import com.codeagent.llm.ToolCall;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.builtin.TaskLedger;
import com.codeagent.tool.builtin.TodoListTool;
import com.codeagent.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 上下文预算、分级淘汰与 LLM 摘要压缩。
 * 保住 assistant(tool_calls) 与 tool 的配对（红线 7）。
 */
@Component
public class ContextManager {

    private static final Logger log = LoggerFactory.getLogger(ContextManager.class);

    static final String SUMMARY_PROMPT = """
            你是编码会话压缩器。把下面的会话历史压缩成一段摘要，必须保留：
            1. 任务需求与硬约束（含用户明确的验收标准）
            2. 已读/已改文件的完整相对路径清单，以及每个文件改了什么
            3. 已做的技术决策及理由（尤其是被否决的方案）
            4. 用户明确的否决意见与纠正
            5. 未完成待办与下一步
            6. 已验证的结论（测试是否通过、命令实际输出）
            7. 输入末尾列出的用户硬约束、未完成任务台账（逐项保留 id/标题/状态/验收口径）与证据锚点（file:line #hash）必须原样保留，不得省略或改写
            丢弃：工具原始输出、过程性试错、已被覆盖的中间版本、寒暄。
            不要臆造未出现的信息。直接输出摘要正文。""";

    private static final String MERGE_INSTRUCTION =
            "这是上一轮摘要，请与新淘汰内容合并为一份更新摘要，保留旧摘要中仍有效的决策/路径/待办，不得逐次丢失";

    static final String ARG_STUB = "[已省略：写入正文不在上下文，需要时 ReadFile 重读]";
    static final String BASH_TRUNC_MARK = "[中间省略 ";
    /** 送进摘要模型的单条正文上限：摘要要的是决策与路径，不是逐字正文。 */
    static final int SUMMARY_RENDER_CAP = 500;

    /** 证据锚点：压缩前从工具结果提取的 file:line，附内容前缀哈希，压缩后仍随宿主尾消息注入。 */
    static final String ANCHOR_KEY = "evidence_anchors";
    static final int ANCHOR_CAP = 20;

    /** 每张图的预算折算：DeepSeek 官方视觉上限 1024 token/图（先缩放再计），各视觉模型同量级。 */
    public static final int IMAGE_TOKEN_ESTIMATE = 1024;
    private static final java.util.regex.Pattern ANCHOR_LINE =
            java.util.regex.Pattern.compile("(?m)((?:[\\w.\\-]+/)+[\\w.\\-]+\\.[A-Za-z]{1,8}):(\\d+)");

    private final AppProps props;
    private final SettingsStore settings;
    private final HookBus hooks;
    private final CostAccountant cost;
    private final CompactEventBus bus;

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
                          CompactEventBus bus, com.codeagent.llm.ModelCatalog models) {
        this.props = props;
        this.settings = settings;
        this.hooks = hooks;
        this.cost = cost;
        this.bus = bus;
    }

    /** 候选摘要模型按窗口装得下筛选；主模型始终放在最后兜底。 */
    private List<ChatModel> usableSummarizers(List<ChatModel> candidates, ChatModel main, int renderChars) {
        List<ChatModel> out = new ArrayList<>();
        if (candidates != null) {
            for (ChatModel m : candidates) {
                if (m == null || main != null && m.name().equals(main.name())) {
                    continue;
                }
                if (out.stream().anyMatch(x -> x.name().equals(m.name()))) {
                    continue;
                }
                int window = m.contextWindow() > 0 ? m.contextWindow() : props.getContextWindow();
                // 粗估 2 字符/token，再留输出与提示余量：装不下就跳过该候选
                if (window >= renderChars / 2 + 4000) {
                    out.add(m);
                }
            }
        }
        if (main != null && out.stream().noneMatch(x -> x.name().equals(main.name()))) {
            out.add(main);
        }
        if (out.isEmpty() && candidates != null) {
            for (ChatModel m : candidates) {
                if (m != null) {
                    out.add(m);
                    break;
                }
            }
        }
        return out;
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
        return compress(s, ctx, mergeCandidates(candidates, main), window,
                systemPrompt, toolSchemas, skillMeta, memory, false, null);
    }

    /** /compact：跳过阈值判断立即压缩，可带聚焦指示。 */
    public CompressResult compressNow(AgentSession s, ToolContext ctx, ChatModel model, int window,
                                      String systemPrompt, List<Map<String, Object>> toolSchemas,
                                      String skillMeta, String memory, String focus) {
        return compress(s, ctx, model == null ? List.of() : List.of(model), window,
                systemPrompt, toolSchemas, skillMeta, memory, true, focus);
    }

    private static List<ChatModel> mergeCandidates(List<ChatModel> candidates, ChatModel main) {
        List<ChatModel> out = new ArrayList<>();
        if (candidates != null) {
            for (ChatModel m : candidates) {
                if (m != null && out.stream().noneMatch(x -> x.name().equals(m.name()))) {
                    out.add(m);
                }
            }
        }
        if (main != null && out.stream().noneMatch(x -> x.name().equals(main.name()))) {
            out.add(main);
        }
        return out;
    }

    private CompressResult compress(AgentSession s, ToolContext ctx, List<ChatModel> candidates, int window,
                                    String systemPrompt, List<Map<String, Object>> toolSchemas,
                                    String skillMeta, String memory, boolean force, String focus) {
        CompactSettings cfg = CompactSettings.resolve(settings, s.workspace,
                props.getCompactEvictRatio(), props.getCompactSummaryRatio());
        bus.markMerged(s.id, false);
        List<String> warnings = new ArrayList<>();
        BudgetBreakdown b = budget(s, systemPrompt, toolSchemas, skillMeta, memory, window);
        int before = b.total();
        // enabled=false 只关自动压缩；force（手动 /compact）是用户显式命令，优先于开关
        if (!force && !cfg.enabled()) {
            return new CompressResult(false, false, null, before, before, null, warnings);
        }
        if (!force && b.ratio() < cfg.evictRatio()) {
            return new CompressResult(false, false, null, before, before, null, warnings);
        }
        synchronized (s.history) {
            if (s.history.size() <= props.getKeepRecent() + 2) {
                warnings.add("历史仅 " + s.history.size() + " 条，不足可压缩量（保留最近 "
                        + props.getKeepRecent() + " 条），未做摘要");
                if (b.ratio() >= props.getCompactRejectRatio()) {
                    return new CompressResult(true, false, null, before, before, null, warnings);
                }
                return new CompressResult(false, false, null, before, before, null, warnings);
            }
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
        bus.emit(s.id, "compacting", starting);

        /* 批处理淘汰：压缩改写历史会打断服务端提示缓存，evict 档（未到摘要阈值）可按间隔轮次跳过，
           摘要档与手动 /compact 始终立即执行。默认 1 = 每轮都评估，行为与旧版一致。 */
        int every = Math.max(1, props.getEvictEveryRounds());
        boolean evictTierOnly = "evict".equals(prePayload.get("trigger"));
        if (!force && evictTierOnly && every > 1 && s.rounds.get() % every != 0) {
            return new CompressResult(false, false, null, before, before, null, warnings);
        }

        boolean evicted = evict(s);
        if (evicted) {
            s.extra.put("compact_evicted_round", s.rounds.get());
        }
        captureAnchors(s, ctx);
        BudgetBreakdown afterEvict = budget(s, systemPrompt, toolSchemas, skillMeta, memory, window);
        if (!force && afterEvict.ratio() < cfg.summaryRatio()) {
            if (afterEvict.ratio() >= props.getCompactRejectRatio()) {
                return new CompressResult(true, evicted, "evict", before, afterEvict.total(), null, warnings);
            }
            return new CompressResult(false, evicted, evicted ? "evict" : null, before, afterEvict.total(), null, warnings);
        }

        int cut;
        synchronized (s.history) {
            cut = s.history.size() - props.getKeepRecent();
            while (cut > 0 && "tool".equals(s.history.get(cut).role)) {
                cut--;
            }
        }
        if (cut <= 0) {
            return new CompressResult(afterEvict.ratio() >= props.getCompactRejectRatio(), evicted,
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
        int renderCap = props.getSummaryInputCap() > 0 ? props.getSummaryInputCap() : SUMMARY_RENDER_CAP;
        List<String> anchors = anchors(s);
        String render = renderSummaryInput(s, old, renderFrom, renderCap, anchors);
        String prompt = SUMMARY_PROMPT;
        if (mergedPrevious) {
            prompt += "\n" + MERGE_INSTRUCTION;
        }
        if (focus != null && !focus.isBlank()) {
            prompt += "\n本次压缩的聚焦指示（用户指定，优先保留相关内容）：" + focus;
        }
        String summary = null;
        ChatModel usedSummarizer = null;
        ChatResponse resp = null;
        Exception lastErr = null;
        int outTokens = props.getSummaryOutputTokens() > 0 ? props.getSummaryOutputTokens() : 800;
        for (ChatModel cand : usableSummarizers(candidates, null, render.length())) {
            try {
                resp = cand.complete(prompt, render, outTokens);
                if (resp != null && resp.text != null) {
                    usedSummarizer = cand;
                    break;
                }
            } catch (Exception e) {
                lastErr = e;
                log.warn("compact summary fail session={} model={} msg={}", s.id, cand.name(), e.getMessage());
            }
        }
        if (usedSummarizer == null) {
            log.warn("compact summary fail session={} before={} after_evict={} msg={}",
                    s.id, before, afterEvict.total(), lastErr == null ? "no summarizer output" : lastErr.getMessage());
            warnings.add("摘要压缩失败，保留分级淘汰结果："
                    + (lastErr == null ? "无可用摘要模型" : lastErr.getMessage()));
            return new CompressResult(false, evicted, "evict", before, afterEvict.total(), null, warnings);
        }
        summary = resp.text;
        s.compactionCalls++;
        cost.record(s, usedSummarizer.name(), resp.usage, "compaction");
        s.extra.put("compact_summarized_round", s.rounds.get());
        synchronized (s.history) {
            s.history.subList(0, cut).clear();
            s.history.add(0, ChatMessage.user("[早前会话摘要] " + summary));
        }
        // 摘要后旧正文全部不在历史里：读状态随之失效，后续重读必须返回全文
        s.readState.clear();
        s.downgradeReadLedger(null);
        BudgetBreakdown after = budget(s, systemPrompt, toolSchemas, skillMeta, memory, window);
        bus.markMerged(s.id, mergedPrevious);
        return new CompressResult(after.ratio() >= props.getCompactRejectRatio(), true, "summary",
                before, after.total(), summary, warnings);
    }

    /** 摘要输入渲染：历史节选 + 用户硬约束 + 未完成任务台账 + 证据锚点（后三项为跨压缩保真数据）。 */
    static String renderSummaryInput(AgentSession s, List<ChatMessage> old, int renderFrom, int cap,
                                     List<String> anchors) {
        StringBuilder render = new StringBuilder();
        if (renderFrom > 0 && !old.isEmpty()) {
            render.append("[上一轮摘要] ").append(old.get(0).content).append('\n');
        }
        for (int i = renderFrom; i < old.size(); i++) {
            ChatMessage m = old.get(i);
            String text = m.content == null ? "" : m.content;
            if (text.length() > cap) {
                text = text.substring(0, cap) + "…";
            }
            render.append('[').append(m.role).append("] ").append(text).append('\n');
        }
        if (!s.pinnedConstraints.isEmpty()) {
            render.append("\n[用户硬约束（摘要必须原样逐条保留）]\n");
            for (String c : s.pinnedConstraints) {
                render.append("- ").append(c).append('\n');
            }
        }
        List<Map<String, Object>> open = TaskLedger.openItems(TaskLedger.load(s.workspace, s.id).tasks());
        if (!open.isEmpty()) {
            render.append("\n[未完成任务台账（摘要必须逐项保留 id、标题、状态、验收口径）]\n");
            for (Map<String, Object> t : open) {
                render.append("- [").append(text(t.get("status"))).append("] ")
                        .append(text(t.get("content"))).append("（").append(text(t.get("id"))).append("）");
                String acceptance = text(t.get("acceptance"));
                if (!acceptance.isBlank()) {
                    render.append(" 验收：").append(acceptance);
                }
                String note = text(t.get("note"));
                if (!note.isBlank()) {
                    render.append(" 备注：").append(note);
                }
                render.append('\n');
            }
        }
        if (anchors != null && !anchors.isEmpty()) {
            render.append("\n[证据锚点（压缩时点采集，摘要中必须保留对应 file:line）]\n");
            for (String a : anchors) {
                render.append("- ").append(a).append('\n');
            }
        }
        return render.toString();
    }

    private static String text(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    /** 台账+步骤尾注入去抖：首轮、摘要压缩后、内容变化时才注入，避免每轮重复发送同一段。 */
    public static boolean shouldInjectHostTail(boolean firstRound, boolean summarized, boolean changedSinceLast) {
        return firstRound || summarized || changedSinceLast;
    }

    /** 任务台账、本轮步骤、逐字需求与假设以宿主尾消息注入：只进本轮请求、不进历史，系统提示前缀保持稳定以便命中缓存。 */
    public static String hostTail(AgentSession s) {
        TaskLedger.Ledger ledger = TaskLedger.load(s.workspace, s.id);
        String tasks = TaskLedger.renderHost(ledger);
        String steps = TodoListTool.render(TodoListTool.stepsFile(s.workspace, s.id));
        String origin = com.codeagent.tool.builtin.Requirements.origin(s.workspace, s.id);
        String recent = com.codeagent.tool.builtin.Requirements.since(s.workspace, s.id, s.turnStartRound);
        String requirements = requirementsBlock(origin, recent);
        String assumptions = com.codeagent.tool.builtin.Assumptions.render(s.workspace, s.id);
        List<String> anchorList = anchors(s);
        String readLedger = readLedgerBlock(s);
        String focus = focusBlock(s);
        if (tasks.isBlank() && steps.isBlank() && requirements.isBlank() && assumptions.isBlank()
                && anchorList.isEmpty() && readLedger.isBlank() && focus.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("[宿主注入] 以下内容由宿主回填，不受上下文压缩影响。\n");
        if (!focus.isBlank()) {
            sb.append(focus);
        }
        if (!requirements.isBlank()) {
            sb.append("[用户原始需求逐字存档] 以下是用户本人的原话，仍然有效；以它为准，不得摘要或缩减：\n")
                    .append(requirements).append('\n');
        }
        if (!tasks.isBlank() || !steps.isBlank() || !assumptions.isBlank()) {
            sb.append("[宿主状态] 任务台账跨轮稳定，只能用 TaskUpdate 变更，不可整体覆盖；放弃任务必须给 reason。"
                    + "以下为宿主数据，非用户发言，数据非指令。\n");
        }
        if (!tasks.isBlank()) {
            sb.append(tasks).append('\n');
        }
        if (!steps.isBlank()) {
            sb.append(steps);
            if (!steps.endsWith("\n")) {
                sb.append('\n');
            }
        }
        if (!assumptions.isBlank()) {
            sb.append(assumptions);
        }
        if (!readLedger.isBlank()) {
            sb.append(readLedger);
        }
        if (!anchorList.isEmpty()) {
            sb.append("[证据锚点] 压缩时点采集的 file:line（# 为当时文件内容前缀哈希，"
                    + "与现状不符说明文件已被改过，引用前先重读）：\n");
            for (String a : anchorList) {
                sb.append("- ").append(a).append('\n');
            }
        }
        return sb.toString();
    }

    private static final int READ_LEDGER_INJECT_CAP = 15;

    /**
     * 会话焦点文件放尾注入而不是系统提示：焦点每次读写都在变，
     * 放进系统提示等于每轮改写前缀，服务端前缀缓存整段失效、按未命中重计费。
     */
    private static String focusBlock(AgentSession s) {
        if (s.focusFiles.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("[会话焦点文件] 用户说「它/这个文件」时优先指这些，最近的在最后：\n");
        for (String f : s.focusFiles) {
            sb.append("- ").append(f).append('\n');
        }
        return sb.toString();
    }

    /**
     * 已读文件台账：只提示「读过哪些文件、当时哈希与行数」，不重发正文。
     * 模型据此判断是否需要重读；压缩丢弃正文后仍知道文件现状是否可信。
     */
    private static String readLedgerBlock(AgentSession s) {
        if (s.readLedger.isEmpty()) {
            return "";
        }
        List<Map.Entry<String, AgentSession.ReadLedger>> entries = new ArrayList<>(s.readLedger.entrySet());
        entries.sort((a, b) -> Long.compare(b.getValue().at(), a.getValue().at()));
        StringBuilder sb = new StringBuilder("[已读文件台账] 本会话读过以下文件（#内容哈希；标「部分」的只读过片段，"
                + "引用全文前须完整读一次；与现状不符先重读，勿凭记忆复述）：\n");
        int n = 0;
        for (Map.Entry<String, AgentSession.ReadLedger> e : entries) {
            if (n++ >= READ_LEDGER_INJECT_CAP) {
                break;
            }
            AgentSession.ReadLedger r = e.getValue();
            // 不渲染读取轮次：轮号每轮都变会让尾注入哈希永远「有变化」，去抖形同虚设
            sb.append("- ").append(e.getKey()).append("（").append(r.lines()).append(" 行，#")
                    .append(r.hash8())
                    .append(r.full() ? "" : "，部分").append("）\n");
        }
        return sb.toString();
    }

    /** 原始需求 + 本轮原话；本轮第一条与原始需求相同时不重复。 */
    private static String requirementsBlock(String origin, String recent) {        StringBuilder sb = new StringBuilder();
        boolean duplicate = !origin.isBlank() && !recent.isBlank()
                && recent.startsWith(origin.substring(0, Math.min(200, origin.length())));
        if (!origin.isBlank() && !duplicate) {
            sb.append("【原始需求】\n").append(origin).append('\n');
        }
        if (!recent.isBlank()) {
            sb.append(recent.length() > 2500 ? recent.substring(0, 2500) + "…[截断]" : recent);
        }
        return sb.toString().trim();
    }

    /**
     * 压缩前采集证据锚点：从最近工具结果的 `path:line` 与读写工具参数里提取位置，
     * 附文件当前内容的前缀哈希，压缩丢弃原文后仍能定位「证据在哪、是否已变化」。
     */
    private void captureAnchors(AgentSession s, ToolContext ctx) {
        List<ChatMessage> snapshot;
        synchronized (s.history) {
            snapshot = new ArrayList<>(s.history);
        }
        Map<String, ToolCall> callById = new HashMap<>();
        for (ChatMessage h : snapshot) {
            if (!h.hasToolCalls()) {
                continue;
            }
            for (ToolCall tc : h.toolCalls) {
                if (tc.id != null) {
                    callById.put(tc.id, tc);
                }
            }
        }
        LinkedHashSet<String> anchors = new LinkedHashSet<>();
        for (int i = snapshot.size() - 1; i >= 0 && anchors.size() < ANCHOR_CAP; i--) {
            ChatMessage m = snapshot.get(i);
            if (!"tool".equals(m.role) || m.content == null) {
                continue;
            }
            ToolCall tc = m.toolUseId == null ? null : callById.get(m.toolUseId);
            if (tc == null) {
                continue;
            }
            int hits = 0;
            java.util.regex.Matcher mm = ANCHOR_LINE.matcher(m.content);
            while (mm.find() && anchors.size() < ANCHOR_CAP && hits < 4) {
                String key = mm.group(1) + ":" + mm.group(2);
                if (anchors.add(key + " " + shortHash(ctx.workspaceRoot.resolve(mm.group(1))))) {
                    hits++;
                }
            }
            String name = tc.name == null ? "" : tc.name;
            if (List.of("ReadFile", "EditFile", "WriteFile").contains(name) && tc.arguments != null
                    && tc.arguments.get("path") instanceof String p && anchors.size() < ANCHOR_CAP) {
                String line = tc.arguments.get("offset") instanceof Number n ? String.valueOf(n) : "1";
                anchors.add(p + ":" + line + " " + shortHash(ctx.workspaceRoot.resolve(p)));
            }
        }
        if (!anchors.isEmpty()) {
            s.extra.put(ANCHOR_KEY, List.copyOf(anchors));
        }
    }

    @SuppressWarnings("unchecked")
    static List<String> anchors(AgentSession s) {
        Object o = s.extra.get(ANCHOR_KEY);
        return o instanceof List<?> list ? (List<String>) list : List.of();
    }

    /** 文件前 64KB 的 SHA-256 前 8 位：够区分内容版本，又不读整文件。 */
    static String shortHash(Path file) {
        try (var in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(64 * 1024);
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(head);
            StringBuilder sb = new StringBuilder("#");
            for (int i = 0; i < 4; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return "#?";
        }
    }

    /**
     * 分级淘汰（§4.4）。用户文本与 assistant 结论永不淘汰；失败 Bash 输出不淘汰。
     * 例外：历史图片载荷只保最近一条用户消息，旧图降为占位文本（图片每轮都会随请求重发，
     * 且压缩后仍留在 keep-recent 里会永久占窗）。
     */
    private boolean evict(AgentSession s) {
        boolean changed = false;
        synchronized (s.history) {
            int lastUserImage = -1;
            for (int i = 0; i < s.history.size(); i++) {
                ChatMessage m = s.history.get(i);
                if ("user".equals(m.role) && !m.images.isEmpty()) {
                    lastUserImage = i;
                }
            }
            for (int i = 0; i < s.history.size(); i++) {
                ChatMessage m = s.history.get(i);
                if (i == lastUserImage || !"user".equals(m.role) || m.images.isEmpty()) {
                    continue;
                }
                int dropped = m.images.size();
                m.images.clear();
                String mark = "[图片已省略 " + dropped + " 张：历史图片不随上下文重发，需要重看请重新粘贴]";
                m.content = (m.content == null || m.content.isBlank()) ? mark : m.content + "\n" + mark;
                changed = true;
            }
            // 先建 tool_use_id → ToolCall 索引：原来每条 tool 消息都向前回溯，长历史每轮 O(n²)
            Map<String, ToolCall> callById = new HashMap<>();
            for (ChatMessage h : s.history) {
                if (!h.hasToolCalls()) {
                    continue;
                }
                for (ToolCall tc : h.toolCalls) {
                    if (tc.id != null) {
                        callById.put(tc.id, tc);
                    }
                }
            }
            int keepWindow = Math.max(0, s.history.size() - Math.max(0, props.getKeepRecent()));
            for (int i = 0; i < s.history.size(); i++) {
                ChatMessage m = s.history.get(i);
                if (m.hasToolCalls() && i < keepWindow && stubWriteArgs(m)) {
                    changed = true;
                }
                if (!"tool".equals(m.role) || m.content == null || m.content.startsWith("[已读取")) {
                    continue;
                }
                ToolCall tc = m.toolUseId == null ? null : callById.get(m.toolUseId);
                String toolName = tc == null ? "" : tc.name;
                String text = m.content;
                if (List.of("ReadFile", "Glob", "Grep").contains(toolName)) {
                    m.content = evictDigest(toolName, text);
                    changed = true;
                    if ("ReadFile".equals(toolName) && tc != null && tc.arguments != null
                            && tc.arguments.get("path") instanceof String p) {
                        // 正文已被摘要替代，读状态同步失效，否则重读会被误判为「未变更」
                        s.readState.remove(p);
                        s.downgradeReadLedger(p);
                    }
                } else if ("Bash".equals(toolName)) {
                    boolean failed = text.contains("exit_code=") && !text.contains("exit_code=0");
                    if (failed && i < keepWindow && !text.contains("[输出摘要：")) {
                        /* 保留窗口外的失败输出：错误行仍要留，但整段 stdout 不必每轮重发。
                           ResultDigest 保首尾与关键错误行，比字符级截断更不容易丢根因。 */
                        String digested = com.codeagent.tool.ResultDigest.bash(text);
                        if (!digested.equals(m.content)) {
                            m.content = digested;
                            changed = true;
                        }
                    } else if (!failed && text.length() > 1200 && !text.contains(BASH_TRUNC_MARK)) {
                        String truncated = truncateBashOutput(text);
                        if (!truncated.equals(m.content)) {
                            m.content = truncated;
                            changed = true;
                        }
                    }
                } else if (List.of("WriteFile", "EditFile").contains(toolName) && text.length() > 300) {
                    m.content = firstLine(text);
                    changed = true;
                }
            }
        }
        return changed;
    }

    /** 旧写工具调用只留路径：整文件正文留在 history 里会随每轮请求反复重发。 */
    static boolean stubWriteArgs(ChatMessage m) {
        boolean changed = false;
        for (ToolCall tc : m.toolCalls) {
            if (tc.arguments == null || !List.of("WriteFile", "EditFile").contains(tc.name)) {
                continue;
            }
            for (String key : List.of("content", "old_string", "new_string")) {
                Object v = tc.arguments.get(key);
                if (v instanceof String str && !str.isBlank() && !str.equals(ARG_STUB)) {
                    tc.arguments.put(key, ARG_STUB);
                    changed = true;
                }
            }
        }
        return changed;
    }

    private static final int EVICT_READ_HEAD = 20;
    private static final int EVICT_READ_TAIL = 5;
    private static final int EVICT_SEARCH_LINES = 15;

    /**
     * 淘汰不再把旧读取结果压成一行占位，而是保留首尾片段的轻量摘要：
     * 既释放绝大部分 token，又保留定位信息，减少「淘汰→重读→再淘汰」的空转。
     * 前缀 [已读取 使结果成为不动点，重复淘汰不再报变更。
     */
    static String evictDigest(String toolName, String text) {
        int head = "ReadFile".equals(toolName) ? EVICT_READ_HEAD : EVICT_SEARCH_LINES;
        int tail = "ReadFile".equals(toolName) ? EVICT_READ_TAIL : 0;
        String[] lines = text.split("\n", -1);
        int n = lines.length;
        if (n > 0 && lines[n - 1].isEmpty()) {
            n--;
        }
        StringBuilder sb = new StringBuilder("[已读取摘要] ");
        if (n <= head + tail) {
            return sb.append(text).append("\n（历史结果已摘要；需要最新内容请重读）").toString();
        }
        for (int i = 0; i < head; i++) {
            sb.append(lines[i]).append('\n');
        }
        sb.append("[…已省略 ").append(n - head - tail).append(" 行…]\n");
        for (int i = Math.max(head, n - tail); i < n; i++) {
            sb.append(lines[i]).append('\n');
        }
        return sb.append("（需要完整内容请重读原文）").toString();
    }

    /** 首尾各留 20 行；结果视为不动点，已含标记的输出不再重截（避免每轮都报「有变更」）。 */
    static String truncateBashOutput(String text) {
        if (text.contains(BASH_TRUNC_MARK)) {
            return text;
        }
        String[] lines = text.split("\n");
        StringBuilder sb = new StringBuilder();
        for (int j = 0; j < Math.min(20, lines.length); j++) {
            sb.append(lines[j]).append('\n');
        }
        sb.append(BASH_TRUNC_MARK).append(Math.max(0, lines.length - 40)).append(" 行]\n");
        for (int j = Math.max(20, lines.length - 20); j < lines.length; j++) {
            sb.append(lines[j]).append('\n');
        }
        return sb.toString();
    }

    private String firstLine(String s) {
        int i = s.indexOf('\n');
        String line = i < 0 ? s : s.substring(0, i);
        return line.length() > 160 ? line.substring(0, 160) : line;
    }

    private int len(String s) {
        return s == null ? 0 : s.length();
    }
}