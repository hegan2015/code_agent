import { api, fmtCompact, modelDisplay, setChip } from './api.js';
import { syncQuestions } from './approvals.js';
import { eventCard, eventDetails, fmtEventNumber } from './messages.js';
import { webNotify } from './notify.js';
import { estimateNote, paintExplorerRoot } from './panels.js';
import { renderQueue, syncApprovals } from './queue.js';
import { openPersisted, switchLive } from './sessions.js';
import { ensureContinueAction } from './sse.js';
import { $, S, el } from './state.js';
import { closeThinking, scrollStick, updateTurnSummary } from './timeline.js';
export function paintBudget(b) {
  if (!b) return;
  const pct = Math.max(0, Math.min(100, b.percent || 0));
  const fill = $('fill');
  fill.style.width = pct.toFixed(1) + '%';
  fill.className = 'fill' + (pct >= 92 ? ' err' : pct >= 80 ? ' warn' : '');
  $('budgetText').textContent = pct.toFixed(1) + '% · ' + fmtCompact(b.total) + ' / ' + fmtCompact(b.window);
  $('budgetText').title = '窗口 ' + b.total + ' / ' + b.window + '（' + pct.toFixed(1) + '%）'
    + ' · sys ' + b.system + ' tools ' + b.tools + ' skill ' + b.skills + ' mem ' + b.memory + ' msg ' + b.messages
    + ' · 口径：' + b.basis;
  $('roundText').classList.toggle('warn', b.round_warning === true);
  if (b.turn_rounds != null) {
    S.turnRounds = b.turn_rounds; S.maxRounds = b.max_rounds;
    $('roundText').textContent = '轮 ' + b.turn_rounds + '/' + b.max_rounds;
  }
  /* 每轮都校准「本轮任务」窗口：没有 TaskUpdate 的轮次只能靠这里把起点翻到新轮，
     否则上一轮的任务会一直被当成本轮任务（历史任务串轮）。 */
  if (b.turn_start_round != null && b.turn_start_round !== S.turnStartRound) {
    S.turnStartRound = b.turn_start_round;
    updateTurnSummary();
  }
  $('roundText').title = b.turn_rounds == null ? '' : '本轮 ' + b.turn_rounds + ' / ' + b.max_rounds + ' 轮';
}

export function paintSnapshot(s) {
  setChip('sid', s.session_id);
  if (s.workspace) { S.workspace = s.workspace; paintExplorerRoot(); }
  S.isolated = s.isolated === true;
  $('wtBtn').classList.toggle('hidden', !S.isolated);
  if (S.isolated) $('wtBtn').title = '隔离工作树 · 分支 ' + (s.worktree_branch || '');
  if (s.title) {
    $('title').textContent = s.title;
    $('title').title = s.title + '（' + s.session_id + '）';
  }
  paintState(s.waiting_workspace_lock ? 'WAITING_LOCK' : s.state);
  paintBudget(s.breakdown);
  if (s.model) { $('modelLabel').textContent = modelDisplay(s.model); S.pendingModel = s.model; }
  if (s.mode) { $('modeLabel').textContent = s.mode; S.pendingMode = s.mode; }
  if (s.cost) {
    const cur = s.cost.display_currency || s.cost.currency || 'CNY';
    const converted = s.cost.display_converted === true;
    const total = s.cost.display_cost_total != null ? s.cost.display_cost_total : s.cost.cost_total;
    if (cur === 'MIXED' || total == null) {
      $('costText').textContent = '混合币种';
    } else {
      const sym = cur === 'USD' ? '$' : '¥';
      $('costText').textContent = (converted ? '≈' : '') + sym + Number(total || 0).toFixed(4)
        + (s.cost.priced === false ? '（未定价）' : '')
        + (!converted && s.cost.cost_children
          ? '（含子 ' + Number(s.cost.cost_children).toFixed(4) + '）' : '');
    }
    $('costText').title = s.cost.usage_basis
      + (s.cost.display_basis ? ' · ' + s.cost.display_basis : '')
      + (s.cost.warning ? ' · ' + s.cost.warning : '');
    const hit = s.cost.cache_hit_rate;
    $('cacheText').textContent = hit == null ? '' : '缓存 ' + (Number(hit) * 100).toFixed(1) + '%';
    const est = estimateNote();
    if (est) $('costText').title += ' · ' + est;
  }
  $('timeText').textContent = '活跃 ' + Math.round((s.active_ms || 0) / 1000) + 's';
  $('roundText').textContent = S.turnRounds == null
    ? '轮 ' + (s.rounds || 0)
    : '轮 ' + S.turnRounds + '/' + S.maxRounds + '（累计 ' + (s.rounds || 0) + '）';
  if (s.last_stop_reason === 'max_rounds' && s.can_continue) {
    S.turnRounds = s.last_turn_rounds; S.maxRounds = s.last_max_rounds;
    $('roundText').textContent = '轮 ' + S.turnRounds + '/' + S.maxRounds + '（累计 ' + (s.rounds || 0) + '）';
    ensureContinueAction();
  }
  renderQueue(s.queued_messages || []);
  /* 待办只认本轮 todos 事件：快照里的 todos 来自跨轮持久化的 todo 文件，
     刷新（permission/result）时套用会把上一轮步骤注回本轮概览。
     任务台账快照是跨轮全量，展示时按 turn_start_round 过滤为本轮任务。 */
  if (s.turn_start_round != null) S.turnStartRound = s.turn_start_round;
  if (Array.isArray(s.tasks)) {
    S.tasks = s.tasks;
    updateTurnSummary();
  }
  syncApprovals(s.pending_approvals || []);
  syncQuestions(s.pending_questions || []);
  (s.subagent_tasks || []).forEach(paintSubAgent);
}

export function paintSubAgent(p, doneSummary) {
  const id = p.task_id;
  if (!id) return;
  const summary = doneSummary || p.summary || {};
  if (S.subagents[id]) p = { ...S.subagents[id].task, ...p };
  const status = summary.status || p.status || 'running';
  const labels = { queued: '排队中', running: '运行中', completed: '已完成', failed: '失败', timeout: '超时', cancelled: '已取消' };
  const tone = status === 'completed' ? 'ok' : ['failed', 'timeout'].includes(status) ? 'error'
    : status === 'cancelled' ? 'warn' : 'running';
  let record = S.subagents[id];
  if (!record) {
    const ev = eventCard('subagent', tone, p.description || '子 Agent 任务', '◇', labels[status] || status);
    ev.card.dataset.subagentId = id;
    record = S.subagents[id] = ev;
  }
  record.task = p;
  record.card.className = 'card event-card event-subagent tone-' + tone;
  record.card.querySelector('.event-title').textContent = p.description || '子 Agent 任务';
  record.card.querySelector('.event-glyph').textContent = status === 'completed' ? '✓' : ['failed', 'timeout'].includes(status) ? '×' : '◇';
  if (record.badge) record.badge.textContent = labels[status] || status;
  let meta = record.head.querySelector('.event-meta');
  if (!meta) { meta = el('span', 'event-meta'); record.head.insertBefore(meta, record.badge); }
  const usage = summary.usage || {};
  meta.textContent = [id, p.type || '子任务', '轮 ' + (usage.rounds || p.round || 0) + '/' + (p.max_rounds || 30),
    '工具 ' + (p.completed_tools || 0) + (p.failed_tools ? '/' + p.failed_tools + ' 失败' : ''),
    'Token ' + fmtEventNumber(Number(usage.prompt_tokens || p.prompt_tokens || 0)
      + Number(usage.completion_tokens || p.completion_tokens || 0)),
    ((p.elapsed_ms || 0) / 1000).toFixed(1) + 's'].join(' · ');
  record.body.textContent = '';
  const activity = summary.conclusion || p.activity || p.error || summary.error;
  if (activity) record.body.appendChild(el('div', 'event-message', activity));
  const bits = [];
  if (p.current_tool) bits.push('当前工具：' + p.current_tool);
  if (p.last_tool) bits.push('最近工具：' + p.last_tool);
  if (p.workspace) bits.push('工作区：' + p.workspace);
  if (bits.length) record.body.appendChild(el('div', 'event-meta', bits.join(' · ')));
  const changed = p.changed_files || summary.changed_files || [];
  if (changed.length) record.body.appendChild(eventDetails('修改文件 ' + changed.length, changed.join('\n')));
  if (summary.open_questions && summary.open_questions.length) {
    record.body.appendChild(eventDetails('待解决问题 ' + summary.open_questions.length, summary.open_questions.join('\n'), true));
  }
  scrollStick();
}
/* 后台会话完成/待审批的页面内提醒：轮询到状态跃迁才提示，点击跳到该会话。 */
export function notifySession(title, text, sessId, kind) {
  let wrap = document.getElementById('toasts');
  if (!wrap) {
    wrap = el('div');
    wrap.id = 'toasts';
    wrap.className = 'toast-wrap';
    document.body.appendChild(wrap);
  }
  const jump = () => {
    if (sessId && S.sessData.live.some((s) => s.session_id === sessId)) switchLive(sessId);
    else if (sessId) openPersisted(sessId);
  };
  const t = el('div', 'toast');
  t.appendChild(el('div', 't-title', title));
  t.appendChild(el('div', 't-body', text));
  t.onclick = () => { t.remove(); jump(); };
  wrap.appendChild(t);
  setTimeout(() => t.remove(), 8000);
  if (kind) webNotify(kind, title, text, jump);
}

export function paintState(state) {
  const n = $('state');
  const waiting = state === 'WAITING_LOCK';
  n.textContent = waiting ? '等待写锁' : state;
  n.className = 'chip ' + (state === 'RUNNING' ? 'state-running'
    : state === 'AWAITING_APPROVAL' || waiting ? 'state-awaiting' : 'state-idle');
  S.busy = state === 'RUNNING' || state === 'AWAITING_APPROVAL' || waiting;
  $('btnSend').textContent = S.busy ? '排队' : '发送';
  if (!S.busy && S.think) closeThinking();
}

export async function refresh() {
  if (!S.id) return;
  try { paintSnapshot(await api('/sessions/' + S.id)); } catch (e) { /* 快照失败不影响事件流 */ }
}
