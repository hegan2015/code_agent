package com.codeagent.agent;

import com.codeagent.index.WikiPlan;
import com.codeagent.llm.ChatMessage;
import com.codeagent.store.SessionStore;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolRegistry;
import com.codeagent.tool.ToolResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 宿主开轮证据预取：混合检索结果与 wiki 权威事实作为证据包紧跟用户消息注入，
 * 超时/失败一律放行，不拖住主循环。
 */
final class EvidencePrefetcher {

    private static final Logger log = LoggerFactory.getLogger(EvidencePrefetcher.class);
    private static final int EVIDENCE_PACK_CHARS = 1800;
    private static final long EVIDENCE_PACK_TIMEOUT_MS = 8_000;

    private final ToolRegistry registry;
    private final SessionStore store;
    private final SessionEventBus bus;
    private final ExecutorService pool;

    EvidencePrefetcher(ToolRegistry registry, SessionStore store, SessionEventBus bus, ExecutorService pool) {
        this.registry = registry;
        this.store = store;
        this.bus = bus;
        this.pool = pool;
    }

    /**
     * Qoder UserPromptSubmit 式宿主预取：每条用户消息开轮即做一次混合检索，
     * 命中位置作为证据包紧跟用户消息注入——不依赖模型自述 TurnPlan，模型不申报也拿得到证据。
     * 仅宿主抢占的机械收尾轮（提交/汇报）跳过；超时/失败一律放行，不拖住主循环。
     */
    void prefetch(TurnState t) {
        AgentSession s = t.s;
        if (t.latchKind == TurnPlan.Kind.COMMIT || t.latchKind == TurnPlan.Kind.REPORT) {
            return;
        }
        // wiki_plan 式知识预干预：用户维护的权威事实先于检索结论注入，检索为空也照样到达现场
        String facts = WikiPlan.factsBlock(s.workspace);
        Tool search = registry.find(t.ctx, "SemanticSearch");
        if (search == null) {
            if (!facts.isEmpty()) {
                injectEvidencePack(t, facts);
            }
            return;
        }
        s.extra.put("evidence_pack_done", true);
        List<String> queries = EvidencePrefetch.queries(s, t.userText);
        long deadline = System.currentTimeMillis() + EVIDENCE_PACK_TIMEOUT_MS;
        List<String> bodies = new ArrayList<>();
        boolean anyResult = false;
        for (String q : queries) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            ToolResult r = runPrefetch(search, t.ctx, q, remaining);
            if (r == null) {
                continue;
            }
            anyResult = true;
            if (r.ok && !r.text.contains("[无结果]")) {
                bodies.add(r.text);
            }
        }
        String searchBody = EvidencePrefetch.mergeSearchBodies(bodies);
        if (facts.isEmpty() && searchBody.isEmpty()) {
            List<String> focus;
            synchronized (s.focusFiles) {
                focus = List.copyOf(s.focusFiles);
            }
            String focusBody = EvidencePrefetch.focusSnippets(s.root(), focus);
            if (!focusBody.isEmpty()) {
                injectEvidencePack(t, focusBody);
                return;
            }
            if (anyResult) {
                s.extra.put("evidence_pack_empty", true);
                bus.emit(s.id, "evidence_pack", Map.of("round", 0, "chars", 0, "escalate", false));
            }
            return;
        }
        String body = facts.isEmpty() ? searchBody
                : (searchBody.isEmpty() ? facts : facts + "\n\n" + searchBody);
        injectEvidencePack(t, body);
    }

    private void injectEvidencePack(TurnState t, String body) {
        AgentSession s = t.s;
        if (body.length() > EVIDENCE_PACK_CHARS) {
            body = body.substring(0, EVIDENCE_PACK_CHARS) + "\n…（已截断）";
        }
        ChatMessage msg = ChatMessage.user(SystemPrompts.EVIDENCE_PACK_HEADER + "\n" + body);
        s.history.add(msg);
        store.recordMessage(s, msg, "u_" + UUID.randomUUID().toString().substring(0, 8));
        bus.emit(s.id, "evidence_pack", Map.of("round", 0,
                "chars", body.length(), "escalate", false));
    }

    /**
     * 预取为空时的升级判定：等模型声明计划后，只有取证类轮（问答/定位/验证且无写入）
     * 才升能力档——写入轮检索为空可能是新仓库无索引，不该因此换贵模型。
     */
    void escalateIfPackEmpty(TurnState t) {
        AgentSession s = t.s;
        if (!s.extra.containsKey("evidence_pack_empty")) {
            return;
        }
        TurnPlan.Kind kind = TurnPlan.declared(s);
        if (kind == null) {
            return;
        }
        s.extra.remove("evidence_pack_empty");
        boolean evidenceTurn = (kind == TurnPlan.Kind.QUESTION || kind == TurnPlan.Kind.VERIFY
                || kind == TurnPlan.Kind.LOCATE)
                && !Boolean.TRUE.equals(s.extra.get(TurnPlan.WRITE_NEEDED));
        if (evidenceTurn) {
            s.extra.put("escalate_turn", true);
            bus.emit(s.id, "evidence_pack", Map.of("round", t.turnRounds, "chars", 0, "escalate", true));
        }
    }

    /** 预取放在虚拟线程里限时执行：索引刷新再慢也不能拖住主循环，超时即放弃（不升级）。 */
    private ToolResult runPrefetch(Tool search, ToolContext ctx, String query, long timeoutMs) {
        Future<ToolResult> f = pool.submit(() -> search.execute(ctx,
                Map.of("query", query, "max_results", 6)));
        try {
            return f.get(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            log.warn("evidence prefetch timeout query={}", query);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            log.warn("evidence prefetch failed query={}", query, e.getCause());
            return null;
        }
    }
}
