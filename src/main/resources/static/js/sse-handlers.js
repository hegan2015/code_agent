import { modelDisplay, setChip } from './api.js';
import { addApproval, addQuestion, applyQuestionResult, removeApproval, syncQuestions } from './approvals.js';
import { applyTimeline } from './blocks.js';
import { collectTurnChanges, renderChangesPanel, renderPlanCard, resultChangesBlock, shouldRenderPlanCard } from './changes.js';
import { send } from './compose.js';
import { addMsgActs, attachUserImages, clearCompacting, clipReceipt, compactLine, compactOutcomeLine, eventCard, eventDetails, eventMeta, eventMetrics, finalizeTurnSteps, fmtEventNumber, fmtTok, mdBody, row, rowWithImages, shapeResultSummary, toolCard, updateFileToolResult } from './messages.js';
import { webNotify } from './notify.js';
import { paintExplorerRoot, relocateExplorer } from './panels.js';
import { renderQueue, syncApprovals } from './queue.js';
import { resetStream } from './sessions.js';
import { continueCurrentTurn, scheduleRender, scheduleThinkRender } from './sse.js';
import { RT, $, S, cacheDrop, el, hideWelcome, input, resetCacheState } from './state.js';
import { applyTasks, applyTodos, closeCompletedSteps, closeThinking, push, resetStepTracking, scrollStick, timelineAppend, uiNow, updateTurnSummary } from './timeline.js';
import { paintBudget, paintState, paintSubAgent, refresh } from './view.js';
/* SSE 事件处理器注册表：每个事件名映射到独立处理函数，取代巨型 switch。 */
export const handlers = Object.create(null);

/** 供扩展/测试注册或覆盖事件处理器。 */
export function registerHandler(name, fn) {
  handlers[name] = fn;
}

export function handle(name, p) {
  if (name === 'timeline') {
    applyTimeline(p);
    return;
  }
  if (RT.v2) {
    const side = v2Side[name];
    if (side) side(p);
    return;
  }
  const fn = handlers[name];
  if (fn) fn(p);
}

handlers['hello'] = (p) => {
    syncApprovals(p.pending_approvals || []);
    syncQuestions(p.pending_questions || []);
    return;
};

handlers['replay_notice'] = (p) => {
    if (p.tail) return; // 按本地快照续发的尾段：静默衔接，不插提示行
    if (RT.cacheState.painted) {
      // 服务端整段重放（缓存事件 id 已失效）：作废本地缓存，清屏按服务端重建
      cacheDrop(S.id);
      resetCacheState(); // 先丢内存态，避免 resetStream 的 flush 把失效缓存写回去
      resetStream();
    } else if (S.lastEventId) row('warn', '重连补发', p.note);
    return;
};

handlers['session_start'] = (p) => {
    setChip('sid', p.session_id);
    S.workspace = p.workspace;
    paintExplorerRoot();
    relocateExplorer();
    row('system', '会话', p.session_id + ' · ' + p.workspace + ' · ' + p.mode + ' · ' + modelDisplay(p.model));
    refresh();
    return;
};

handlers['phase'] = (p) => {
  paintState(p.state); return;
};

handlers['queue_changed'] = (p) => {
  renderQueue(p.queued_messages || []); return;
};

handlers['user_message'] = (p) => {
    // steered = 同一轮内的高优先级插话，不开启新轮，不能重置「本轮任务」窗口
    if (p.queued || p.steered) return;
    hideWelcome();
    resetStepTracking();
    /* 新一轮开始：上一轮的任务不再算「本轮任务」，等本轮 TaskUpdate 事件重新带回。 */
    S.tasks = [];
    S.turnStartRound = null;
    S.turnStartedAt = uiNow();
    if (p.internal) {
      // 子代理回执是系统注入的续跑输入，不伪装成用户发言
      row('system', '子代理回执', clipReceipt(p.text));
      return;
    }
    const userBody = rowWithImages('user', '你', p.text, p.images);
    S.lastUserBody = userBody;
    S.lastUserText = p.text;
    return;
};

handlers['token'] = (p) => {
  {
    hideWelcome();
    const mid = p.message_id || 'a';
    if (!S.live[mid]) {
      // 只在「新消息块开始」时收尾工具卡：每个增量都全文档 querySelector 会在
      // 长会话（数万节点）下变成几十毫秒的长任务，刷屏时打断输入
      closeCompletedSteps();
      closeThinking();
      const r = el('div', 'row assistant');
      r.appendChild(el('div', 'who', 'agent'));
      const b = el('div', 'body md');
      r.appendChild(b);
      addMsgActs(r, b, 'assistant');
      if (S.timeline) {
        S.timeline._body.appendChild(r);
        scrollStick();
      } else {
        push(r);
      }
      S.live[mid] = { row: r, body: b, raw: '', raf: 0 };
    }
    const live = S.live[mid];
    live.raw += (p.delta || '');
    S.lastAssistantRow = live.row;
    scheduleRender(live);
    return;
  }
};

handlers['thinking'] = (p) => {
  {
    if (!S.think) {
      // 同上：收尾检查只在思考块创建时做一次
      closeCompletedSteps();
      const d = el('details', 'think');
      d.open = true;
      d.dataset.status = 'running';
      const sum = el('summary', 'think-head', '思考中…');
      const pre = el('pre');
      d.append(sum, pre);
      timelineAppend(d);
      S.think = { el: d, pre: pre, raw: '', sum: sum, snippet: '', startedAt: uiNow(), raf: 0 };
    }
    S.think.raw += (p.delta || p.text || '');
    // 增量按帧合并渲染：思考流每秒几十条时，逐条写 DOM + 读 scrollHeight
    // 会把主线程占满（输入框的 IME 组合被打断）
    scheduleThinkRender(S.think);
    return;
  }
};

handlers['message'] = (p) => {
    if (p.role === 'assistant') {
      closeCompletedSteps();
      closeThinking();
    }
    if (p.role === 'assistant' && p.message_id && S.live[p.message_id]) {
      const live = S.live[p.message_id];
      if (live.raf) cancelAnimationFrame(live.raf);
      live.raw = p.content || live.raw;
      mdBody(live.body, live.raw);
      S.lastAssistantRow = live.row;
      delete S.live[p.message_id];
    } else if (p.role === 'assistant' && p.content) {
      hideWelcome();
      const b = row('assistant', 'agent', '', S.timeline ? S.timeline._body : null);
      b.classList.add('md');
      mdBody(b, p.content);
      S.lastAssistantRow = b.parentElement;
      if (S.timeline) scrollStick();
    } else if (p.role === 'user' && Array.isArray(p.images) && p.images.length) {
      /* 旧轨迹：图片只存在 message 记录里（dataURL），补到刚渲染的同文「你」气泡 */
      if (S.lastUserBody && (p.content || '') === S.lastUserText) {
        attachUserImages(S.lastUserBody, p.images);
      }
    }
    return;
};

handlers['model_switch'] = (p) => {
  {
    const to = String(p.to || p.next || '');
    const failed = p.failed ? String(p.failed) : '';
    const from = failed || (p.from && p.from !== 'null' ? String(p.from) : '');
    const why = String(p.note || p.reason || '');
    compactLine(failed ? 'warn' : 'info', failed ? '⚠' : '⇄',
      (failed ? failed + ' 调用失败 → ' : (from ? from + ' → ' : '本轮起用 ')) + to
      + (why ? '：' + why : ''));
    if (S.pendingModel === 'auto' && to) $('modelLabel').textContent = 'auto · ' + modelDisplay(to);
    return;
  }
};

handlers['budget'] = (p) => {
  paintBudget(p); return;
};

handlers['compacting'] = (p) => {
  {
    clearCompacting();
    const trigger = ({ evict: '降级', summary: '摘要', manual: '手动' })[p.trigger] || p.trigger || '自动';
    S.compactingCard = compactLine('running', '↔',
      '上下文压缩中 · ' + trigger + ' · 压缩前 ' + fmtTok(p.before_tokens) + ' tokens');
    return;
  }
};

handlers['compressed'] = (p) => {
  {
    clearCompacting();
    compactOutcomeLine(p);
    if (p.breakdown) paintBudget(p.breakdown);
    return;
  }
};

handlers['workspace_lock'] = (p) => {
  {
    if (p.state === 'waiting') {
      paintState('WAITING_LOCK');
      const who = p.holder_title ? '《' + p.holder_title + '》'
        : (p.holder_session || '其他会话');
      S.lockBody = row('warn', '排队等待工作区写锁',
        '同一工作区的 ' + who + ' 正在写入。本会话已排队，获得写锁后自动继续；避免两个会话并发改写同一工作区。');
    } else if (p.state === 'acquired') {
      if (S.lockBody) {
        S.lockBody.appendChild(el('div', 'lock-note',
          '已获得写锁（等待 ' + Math.round((p.waited_ms || 0) / 1000) + ' 秒），开始执行。'));
        S.lockBody = null;
      }
      paintState('RUNNING');
    }
    return;
  }
};

handlers['tool_call'] = (p) => {
    /* 提问本身已有对话内选择卡，不再另起一张工具卡 */
    if (p.name === 'AskUserQuestion') { S.askToolIds.add(p.tool_use_id); return; }
    toolCard(p); if (S.chg.open) renderChangesPanel(); return;
};

handlers['tool_result'] = (p) => {
  {
    if (p.tool_use_id && S.askToolIds.has(p.tool_use_id)) { S.askToolIds.delete(p.tool_use_id); return; }
    const c = S.cards[p.tool_use_id];
    if (c && c.dataset.kind === 'file') {
      updateFileToolResult(c, p);
      delete S.cards[p.tool_use_id];
    } else if (c) {
      c.className = 'card tool-card ' + (p.ok ? 'ok' : 'fail');
      const badge = c.querySelector('.badge');
      const ms = (p.duration_ms != null ? p.duration_ms : 0) + 'ms';
      const note = p.ok ? (c.dataset.tool === 'Bash' ? '已运行 · ' + ms : ms) : '失败 · ' + ms;
      badge.textContent = note + (p.truncated ? ' · 已截断' : '');
      badge.className = 'badge ' + (p.ok ? 'ok' : 'fail');
      const bodyWrap = c.querySelector('.cardbody');
      bodyWrap.appendChild(el('pre', 'result', p.text || '(空)'));
      (p.images || []).forEach((img) => {
        if (!img || !img.url) return;
        const link = el('a', 'tool-image');
        link.href = img.url;
        link.target = '_blank';
        link.rel = 'noopener';
        link.title = '新窗口打开原图：' + (img.name || '');
        const im = el('img');
        im.src = img.url;
        im.alt = img.alt || img.name || '工具图片';
        im.loading = 'lazy';
        link.appendChild(im);
        bodyWrap.appendChild(link);
      });
      const copy = el('button', 'ghost mini copyres', '复制结果');
      copy.onclick = (ev) => { ev.stopPropagation(); MD.copyText(p.text || '').then(() => {
        copy.textContent = '已复制'; setTimeout(() => { copy.textContent = '复制结果'; }, 1200);
      }); };
      c.querySelector('.head').appendChild(copy);
      c.open = !!(p.images && p.images.length);
      updateTurnSummary();
      if (S.chg.open) renderChangesPanel();
      delete S.cards[p.tool_use_id];
    } else {
      row(p.ok ? 'system' : 'error', '工具结果', p.text || '');
    }
    (p.warnings || []).forEach((w) => row('warn', 'Hook 告警', w, S.activeStep && S.activeStep._body));
    return;
  }
};

handlers['permission_ask'] = (p) => {
    if (!p.replayed || S.pendingApprovals.has(p.request_id)) addApproval(p);
    return;
};

handlers['permission_result'] = (p) => {
  {
    removeApproval(p.request_id);
    S.pendingApprovals.delete(p.request_id);
    const allowed = p.decision === 'allow';
    const ev = eventCard('permission', allowed ? 'ok' : 'warn', '权限判定', allowed ? '✓' : '×', allowed ? '允许' : '拒绝', S.timeline && S.timeline._body);
    eventMeta(ev.head, p.tool || '未知工具');
    eventMeta(ev.head, [p.by, p.scope, p.layer && '层 ' + p.layer].filter(Boolean).join(' · '));
    if (p.reason) ev.body.appendChild(el('div', 'event-message', p.reason));
    refresh();
    return;
  }
};

handlers['question_ask'] = (p) => {
    /* 历史里的提问也渲染成卡（关闭态）；仍在挂起的由 hello/snapshot 的 pending_questions 重新打开 */
    if (!p.replayed) {
      const first = (p.questions && p.questions[0] && p.questions[0].question) || '';
      webNotify('approval', '需要你拍板', first, null, 'question-' + (p.request_id || ''));
    }
    addQuestion(p);
    return;
};

handlers['question_result'] = (p) => {
    applyQuestionResult(p);
    return;
};

handlers['cost_notice'] = (p) => {
  compactLine('warn', '¥', String(p.message || ''));
  webNotify('cost', '成本提醒', String(p.message || p.note || ''));
  return;
};

handlers['cost_estimate'] = (p) => {
  S.costEstimate = p; return;
};

handlers['failure_hint'] = (p) => {
    compactLine('warn', '!', '同一错误连续出现 · ' + String(p.tool || '工具')
      + (p.round ? ' · 第 ' + p.round + ' 轮' : ''));
    return;
};

handlers['verify_nudge'] = (p) => {
    compactLine('info', '✓', '改动后待验证 · 已给出验证建议'
      + (p.round ? '（第 ' + p.round + ' 轮）' : ''));
    return;
};

handlers['verify_run'] = (p) => {
  {
    const vOk = p.ok !== false;
    compactLine(vOk ? 'ok' : 'warn', vOk ? '✓' : '✗',
      '宿主自动验收' + (vOk ? '通过' : '失败') + ' · ' + String(p.command || '')
      + (p.duration_ms != null ? ' · ' + Math.round(Number(p.duration_ms) / 1000) + 's' : ''));
    return;
  }
};

handlers['spec_card'] = (p) => {
    compactLine('info', '⌘', '编辑规格已确认 · 范围：' + String(p.scope || '默认')
      + ' · 验收：' + String(p.verify || '默认'));
    return;
};

handlers['error'] = (p) => {
  {
    clearCompacting();
    const loopWarning = p.code === 'E_LOOP_WARN' || p.code === 'E_LOOP_MAX_ROUNDS';
    const title = ({ E_LOOP_WARN: '轮次预警', E_LOOP_MAX_ROUNDS: '轮次已达上限' })[p.code] || '运行错误';
    /* 同一错误连续重试会逐条冒出，合并成一张卡并累计次数，避免把消息流刷屏。
     * 回放时卡片挂在本轮时间线容器下，因此判断同容器末位而不是 stream 直接子节点；
     * 网关每次返回的 request_id 不同，签名前先归一化 UUID，否则同一错误永远合并不上。 */
    const sig = (p.code || 'ERROR') + '\u0001'
      + (p.message || '').replace(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/gi, '<id>');
    const prev = S.errAgg;
    const atTail = prev && prev.card.isConnected && prev.card.parentElement
      && prev.card.parentElement.lastElementChild === prev.card;
    if (!loopWarning && atTail && prev.sig === sig) {
      prev.count += 1;
      prev.badge.textContent = (p.code || 'ERROR') + ' ×' + prev.count;
      return;
    }
    const ev = eventCard('loop', loopWarning ? 'warn' : 'error', title, loopWarning ? '!' : '×', p.code || 'ERROR');
    ev.body.appendChild(el('div', 'event-message', (p.message || '')
      + (p.code === 'E_LOOP_MAX_ROUNDS' ? ''
        : p.recoverable === false ? '（不可恢复）' : '')));
    if (p.code === 'E_LOOP_MAX_ROUNDS') {
      const go = el('button', 'ghost mini loop-continue', '收尾中…');
      go.disabled = true;
      go.title = '本轮收尾完成后可继续';
      go.onclick = () => continueCurrentTurn(go);
      S.continueBtn = go;
      ev.body.appendChild(go);
    }
    S.errAgg = loopWarning ? null : { sig, card: ev.card, badge: ev.badge, count: 1 };
    return;
  }
};

handlers['result'] = (p) => {
  {
    clearCompacting();
    const status = String(p.status || '').toLowerCase();
    const success = status === 'success';
    const partial = status === 'partial';
    finalizeTurnSteps(p.turn_rounds, success ? 'ok' : 'fail');
    /* 阶段结束会折叠「执行完成」；把最终答复抽成独立结果汇总块，过程留在折叠区里。 */
    const summaryRow = S.lastAssistantRow;
    if (summaryRow && summaryRow.isConnected && summaryRow.closest('.run-timeline-body')
        && S.pendingMode !== 'PLAN' && String(p.final_text || '').trim()) {
      const box = el('section', 'result-summary');
      const head = el('div', 'result-summary-head');
      head.appendChild(el('span', 'result-summary-title', '结果汇总'));
      const acts = Array.from(summaryRow.children).find((c) => c.classList.contains('msgacts'));
      if (acts) head.appendChild(acts);
      box.appendChild(head);
      shapeResultSummary(summaryRow, p.ledger);
      box.appendChild(summaryRow);
      push(box);
    }
    S.lastAssistantRow = null;
    const statusText = ({ success: '成功', partial: '部分完成', failed: '失败', interrupted: '已中断', cancelled: '已取消' })[status] || p.status || '已结束';
    const ev = eventCard('result', success ? 'ok' : partial ? 'warn' : 'error', '本轮结束', success ? '✓' : partial ? '!' : '■', statusText);
    eventMeta(ev.head, 'stop=' + (p.stop_reason || 'unknown'));
    ev.body.appendChild(eventMetrics([
      ['本轮轮次', fmtEventNumber(p.turn_rounds)],
      ['工具调用', fmtEventNumber(p.tool_calls || 0)],
      ['Token', '+' + fmtEventNumber(p.prompt_tokens) + ' / ' + fmtEventNumber(p.completion_tokens)],
      ['累计金额', Number(p.cost_total || 0).toFixed(4) + (p.currency ? ' ' + p.currency : '')],
      ['活跃', Math.round((p.active_ms || 0) / 1000) + 's']
    ]));
    /* 失败归因：本轮用过哪些模型、为什么选它、空答复重试与验收覆盖，都摆在结果卡上 */
    if (Array.isArray(p.models_used) && p.models_used.length) {
      ev.body.appendChild(eventMetrics([
        ['模型', p.models_used.join(' → ')],
        ['选模理由', p.model_reason || '—'],
        ['空答复重试', fmtEventNumber(p.empty_retries || 0)]
      ]));
    }
    if (p.verify && Number(p.verify.with_acceptance || 0) > 0) {
      const unverified = Array.isArray(p.verify.unverified) ? p.verify.unverified.length : 0;
      ev.body.appendChild(eventMetrics([
        ['验收通过', fmtEventNumber(p.verify.passed || 0) + ' / ' + fmtEventNumber(p.verify.with_acceptance)],
        ['未验证项', String(unverified)]
      ]));
    }
    if (p.citations && Number(p.citations.total || 0) > 0
        && Array.isArray(p.citations.missing) && p.citations.missing.length) {
      const cc = el('div', 'result-note',
        '引用未核实（' + p.citations.verified + '/' + p.citations.total + ' 通过）：'
        + p.citations.missing.slice(0, 5).join('、'));
      ev.body.appendChild(cc);
    }
    if (p.pollution) {
      const pc = el('div', 'result-note', '只读轮检测到工作区变化：' + p.pollution);
      ev.body.appendChild(pc);
    }
    const changed = collectTurnChanges();
    if (changed.files.length) ev.body.appendChild(resultChangesBlock(changed.files));
    if (p.stop_reason === 'blocked') {
      const card = el('div', 'result-summary');
      const head = el('div', 'result-summary-head');
      head.appendChild(el('span', 'result-summary-title', '已暂停 · 需要你的决定'));
      card.appendChild(head);
      card.appendChild(el('div', 'result-note', p.blocked_reason || '当前路线无进展或关键前提缺失，宿主已停止继续执行。'));
      const btn = el('button', 'ghost mini', '处理好了，继续');
      btn.onclick = () => { input.value = '我处理好了，继续'; send(); };
      card.appendChild(btn);
      ev.body.appendChild(card);
    }
    if (p.stop_reason === 'max_rounds' && S.continueBtn) {
      S.continueBtn.disabled = false;
      S.continueBtn.textContent = '继续当前会话（恢复工具）';
      ev.body.appendChild(S.continueBtn);
      input.placeholder = '本轮已达上限，点「继续当前会话」或直接发送消息；无需新建会话';
    }
    if (p.stop_reason !== 'max_rounds' && S.continueBtn) {
      S.continueBtn.remove();
      S.continueBtn = null;
      input.placeholder = '给 code-agent 发消息…';
    }
    if (p.team_summary) ev.body.appendChild(eventDetails('团队汇总', JSON.stringify(p.team_summary, null, 2)));
    if (S.pendingMode === 'PLAN' && status !== 'failed' && shouldRenderPlanCard(p)) {
      renderPlanCard(p.final_text);
    }
    if (S.think) closeThinking();
    refresh();
    return;
  }
};

handlers['command_result'] = (p) => {
  {
    clearCompacting();
    /* /compact 直接调用压缩器，没有 compressed 事件；用命令返回的同一组数字渲染单行。 */
    if (p.command === 'compact' && p.data && p.data.before_tokens != null) {
      compactOutcomeLine(p.data);
      if (p.data.breakdown) paintBudget(p.data.breakdown);
      if (!p.ok && p.text) compactLine('warn', '!', String(p.text));
      refresh();
      return;
    }
    const ev = eventCard('command', p.ok ? 'ok' : 'error', '命令结果', p.ok ? '›' : '×', p.ok ? '成功' : '失败');
    eventMeta(ev.head, '/' + p.command + (p.kind ? ' · ' + p.kind : ''));
    if (p.audited) eventMeta(ev.head, '已审计');
    if (p.text) ev.body.appendChild(eventDetails('查看输出（' + fmtEventNumber(String(p.text).length) + ' 字符）', String(p.text), !p.ok));
    if (p.data && Object.keys(p.data).length) ev.body.appendChild(eventDetails('结构化数据', JSON.stringify(p.data, null, 2)));
    (p.warnings || []).forEach((w) => ev.body.appendChild(el('div', 'event-warning', w)));
    if (p.data && p.data.needs_confirm) RT.pendingConfirm = p.command;
    refresh();
    return;
  }
};

handlers['subagent_start'] = (p) => {

};

handlers['subagent_progress'] = (p) => {
  {
    paintSubAgent(p);
    return;
  }
};

handlers['subagent_done'] = (p) => {
  {
    paintSubAgent(p, p.summary || {});
    return;
  }
};

handlers['todos'] = (p) => {
    applyTodos(p.todos || []);
    return;
};

handlers['tasks'] = (p) => {
    if (p.turn_start_round != null) S.turnStartRound = p.turn_start_round;
    applyTasks(p.tasks || []);
    return;
};

handlers['plan_approved'] = (p) => {
  {
    if (p.mode) { $('modeLabel').textContent = p.mode; S.pendingMode = p.mode; }
    const card = S.planCard;
    if (card && !card.dataset.state) {
      card.dataset.state = 'approved';
      const kicker = card.querySelector('.plan-kicker');
      if (kicker) kicker.textContent = 'PLAN 已确认 · 执行中';
      const go = card.querySelector('.plan-go');
      if (go) { go.disabled = true; go.textContent = '已确认，执行中…'; }
    }
    return;
  }
};

handlers['checkpoint_reverted'] = (p) => {
  {
    const rows = p.restored || [];
    const restored = rows.filter((x) => x.action === 'restored').length;
    const removed = rows.filter((x) => x.action === 'removed').length;
    row('system', '回退', '已回到轮次 ' + p.from_round + ' 之前：恢复 ' + restored + ' 个文件'
      + (removed ? '，删除 ' + removed + ' 个新建文件' : '')
      + ((p.skipped || []).length ? '，跳过 ' + p.skipped.length + ' 个（超大或越界）' : '')
      + ((p.errors || []).length ? '，失败 ' + p.errors.length + ' 个' : ''));
    refresh();
    return;
  }
};

handlers['worktree'] = (p) => {
  {
    if (p.removed === true && p.enabled !== true) {
      $('wtBtn').classList.add('hidden');
      S.isolated = false;
    }
    if (p.message) {
      const extra = p.conflicts && p.conflicts.length ? ' 冲突文件：' + p.conflicts.join(', ') : '';
      row(p.ok === false ? 'warn' : 'ok', '隔离工作树', p.message + extra);
    }
    return;
  }
};

/* v2：对话流由 timeline 块渲染，原始事件只驱动旁路状态（审批托盘/提问/预算/任务/变更/计划/通知） */
export const v2Side = Object.create(null);

v2Side.hello = handlers['hello'];
v2Side.replay_notice = () => { /* 快照已是权威内容：整段/尾段回放的原始帧不再清屏重建 */ };
v2Side.user_message = (p) => {
  if (p.queued || p.steered) return;
  hideWelcome();
};
v2Side.token = () => {};
v2Side.thinking = () => {};
v2Side.message = (p) => {
  if (p.role === 'user' && Array.isArray(p.images) && p.images.length) {
    // 旧轨迹的附图由块合并补齐；这里只兜底更新已渲染用户块
  }
};
v2Side.model_switch = (p) => {
  const to = String(p.to || p.next || '');
  if (S.pendingModel === 'auto' && to) $('modelLabel').textContent = 'auto · ' + modelDisplay(to);
};
v2Side.budget = handlers['budget'];
v2Side.compacting = () => {};
v2Side.compressed = (p) => {
  if (p.breakdown) paintBudget(p.breakdown);
};
v2Side.workspace_lock = (p) => {
  if (p.state === 'waiting') paintState('WAITING_LOCK');
  else if (p.state === 'acquired') paintState('RUNNING');
};
v2Side.tool_call = () => {};
v2Side.tool_result = () => {};
v2Side.permission_ask = handlers['permission_ask'];
v2Side.permission_result = (p) => {
  removeApproval(p.request_id);
  S.pendingApprovals.delete(p.request_id);
  refresh();
};
v2Side.question_ask = (p) => {
  if (!p.replayed && p.request_id) S.pendingQuestions.add(p.request_id);
  if (!p.replayed) {
    const first = (p.questions && p.questions[0] && p.questions[0].question) || '';
    webNotify('approval', '需要你拍板', first, null, 'question-' + (p.request_id || ''));
  }
};
v2Side.question_result = (p) => {
  applyQuestionResult(p);
};
v2Side.cost_notice = (p) => {
  webNotify('cost', '成本提醒', String(p.message || p.note || ''));
};
v2Side.cost_estimate = handlers['cost_estimate'];
v2Side.failure_hint = () => {};
v2Side.verify_nudge = () => {};
v2Side.verify_run = () => {};
v2Side.spec_card = () => {};
v2Side.error = () => { clearCompacting(); };
v2Side.result = (p) => {
  clearCompacting();
  refresh();
};
v2Side.command_result = (p) => {
  clearCompacting();
  if (p.command === 'compact' && p.data && p.data.before_tokens != null) {
    if (p.data.breakdown) paintBudget(p.data.breakdown);
    refresh();
    return;
  }
  if (p.data && p.data.needs_confirm) RT.pendingConfirm = p.command;
  refresh();
};
v2Side.subagent_progress = handlers['subagent_progress'];
v2Side.subagent_done = handlers['subagent_done'];
v2Side.todos = handlers['todos'];
v2Side.tasks = handlers['tasks'];
v2Side.plan_approved = handlers['plan_approved'];
v2Side.checkpoint_reverted = () => { refresh(); };
v2Side.worktree = (p) => {
  if (p.removed === true && p.enabled !== true) {
    $('wtBtn').classList.add('hidden');
    S.isolated = false;
  }
};
