import { openChangesPanel, snapshotCompletedTurn } from './changes.js';
import { changeStats } from './diff.js';
import { row } from './messages.js';
import { flushThink } from './sse.js';
import { $, RT, S, el, pageHidden, stream } from './state.js';
import { refresh } from './view.js';
/* 轨迹回放模式：回放期间不做滚动/全量 DOM 扫描/摘要重算（这些是历史内容，
   每次都做会退化成 O(n²)，首开 42MB 会话实测 20s；结束后统一收尾一次）。 */
export function markReplay(p) {
  if (!p || !p.replayed) return;
  RT.replaying = true;
  clearTimeout(RT.replayIdleTimer);
  RT.replayIdleTimer = setTimeout(finishReplay, 1200);
}

export function finishReplay() {
  RT.replayIdleTimer = 0;
  if (!RT.replaying) return;
  RT.replaying = false;
  closeCompletedSteps(true);
  if (RT.summaryDirty) { RT.summaryDirty = false; updateTurnSummary(); }
  /* 回放收尾只给「仍在贴底」的用户补一次贴底；回放/续传期间用户已上翻回看时保持原位，
     不能被这次强制滚动拽回底部（断线重连补发尾段时尤其明显）。 */
  if (RT.followBottom) stream.scrollTop = stream.scrollHeight;
}
/* 自动跟随底部：贴底时内容增长立即贴底；用户上翻后暂停，滚回底部附近自动恢复。 */
export const STICK_THRESHOLD = 60;
export function atBottom() {
  return stream.scrollHeight - stream.scrollTop - stream.clientHeight < STICK_THRESHOLD;
}
stream.addEventListener('scroll', () => { RT.followBottom = atBottom(); }, { passive: true });
/* 流式 Markdown、图片、折叠卡片会异步撑高；高度变化时也补一次贴底。 */
export const bottomObserver = new ResizeObserver(() => stickBottom());
let stickRaf = 0;
function applyStick() {
  stickRaf = 0;
  if (!RT.followBottom || RT.replaying) return;
  /* 回放期跳过同步布局（scrollHeight 读一次等于全文档重排），结束时统一滚到底 */
  stream.scrollTop = stream.scrollHeight;
}
export function stickBottom(force) {
  if (force) {
    RT.followBottom = true;
    if (RT.replaying) return;
    if (stickRaf) { cancelAnimationFrame(stickRaf); stickRaf = 0; }
    stream.scrollTop = stream.scrollHeight;
    return;
  }
  if (!RT.followBottom || RT.replaying || stickRaf) return;
  stickRaf = requestAnimationFrame(applyStick);
}
export function push(node) {
  stream.appendChild(node);
  bottomObserver.observe(node);
  stickBottom();
  return node;
}
export function scrollStick() { stickBottom(); }

export function stopTimeline() {
  if (S.timelineTimer) clearInterval(S.timelineTimer);
  S.timelineTimer = 0;
  S.timeline = null;
}
export function ensureTimeline() {
  if (S.timeline) return S.timeline;
  const t = el('details', 'card run-timeline');
  t.open = true;
  t.dataset.status = 'running';
  const head = el('summary', 'run-timeline-head');
  const spinner = el('span', 'run-timeline-spinner');
  spinner.setAttribute('aria-hidden', 'true');
  const title = el('span', 'run-timeline-title', '正在执行中');
  const meta = el('span', 'run-timeline-meta', ' · 0秒');
  const badge = el('span', 'badge', '运行中');
  head.append(spinner, title, meta, badge);
  const body = el('div', 'run-timeline-body');
  t.append(head, body);
  t._title = title;
  t._meta = meta;
  t._badge = badge;
  t._body = body;
  t._start = uiNow();
  push(t);
  S.timeline = t;
  S.timelineTimer = setInterval(() => {
    if (!S.timeline || pageHidden()) return;
    S.timeline._meta.textContent = ' · ' + timelineSeconds(S.timeline) + '秒';
    const step = S.activeStep;
    if (step && step._roundEnd == null && step._secs) {
      step._secs.textContent = ' · ' + roundSeconds(step) + '秒';
    }
  }, 1000);
  return t;
}
/* 回放时事件是瞬间灌入的：计时一律走 uiNow，回放按事件 ts，实时按墙钟。 */
export function uiNow() {
  return S.replayClock != null ? S.replayClock : Date.now();
}
export function timelineSeconds(t) {
  return Math.max(0, Math.floor((uiNow() - t._start) / 1000));
}
export function roundSeconds(step) {
  if (step._roundStart == null) return 0;
  return Math.max(0, Math.floor(((step._roundEnd == null ? uiNow() : step._roundEnd) - step._roundStart) / 1000));
}
export function stampRoundSecs(step) {
  if (!step || step._roundEnd != null || step._roundStart == null) return;
  step._roundEnd = uiNow();
  if (step._secs) step._secs.textContent = ' · ' + roundSeconds(step) + '秒';
}
export function refreshTimelineCount() {
  /* 头部不再展示动作计数，保留空实现供既有调用点使用 */
}
export function timelineAppend(node) {
  const t = ensureTimeline();
  t.open = true;
  t._body.appendChild(node);
  scrollStick();
  return node;
}
export function finishTimeline(status = 'ok') {
  const t = S.timeline;
  if (!t) return;
  stampRoundSecs(S.activeStep);
  t.dataset.status = status;
  t._meta.textContent = ' · ' + timelineSeconds(t) + '秒';
  t._title.textContent = status === 'fail' ? '执行失败' : '执行完成';
  t._badge.textContent = status === 'fail' ? '失败' : '完成';
  t._badge.className = 'badge ' + (status === 'fail' ? 'fail' : 'ok');
  t.open = false;
  stopTimeline();
  updateTurnSummary();
}
export function thinkSnippet(text) {
  const flat = String(text || '').replace(/\s+/g, ' ').trim();
  if (!flat) return '';
  return flat.length > 72 ? flat.slice(0, 72) + '…' : flat;
}
export function closeThinking() {
  if (!S.think) return;
  const t = S.think;
  flushThink(t);
  t.el.dataset.status = 'ok';
  t.el.open = false;
  const secs = Math.max(0, Math.round((uiNow() - t.startedAt) / 1000));
  t.sum.textContent = '已思考' + (t.snippet ? ' · ' + t.snippet : '') + ' · ' + secs + '秒';
  S.think = null;
}

export function resetStepTracking() {
  /* 新一轮开始前把上一轮完结的变更存进历史，抽屉里仍可回看对比。 */
  snapshotCompletedTurn();
  S.turnSnapshotTaken = false;
  S.chg.scope = 'current';
  S.steps = {};
  S.stepList = [];
  S.activeStep = null;
  if (S.timeline) finishTimeline('ok');
  stopTimeline();
  S.think = null;
  S.activeRound = null;
  S.turnTotal = null;
  S.turnStartedAt = null;
  S.turnElapsedMs = null;
  S.turnFinished = false;
  S.hasTools = false;
  S.turnTools = new Set();
  S.todos = [];
  S.chg.unchecked = new Set();
  S.planCard = null;
  S.lastPlanHash = '';
  $('turnSummary').classList.add('hidden');
  $('turnSummaryPopover').classList.add('hidden');
  $('turnSummaryToggle').setAttribute('aria-expanded', 'false');
}
export function closeCompletedSteps(force) {
  /* 回放期每次事件都全量 querySelector 会退化成 O(n²)，收尾时统一做一次 */
  if (RT.replaying && !force) return;
  S.stepList.forEach((step) => {
    if (step.dataset.status !== 'running') step.open = false;
  });
  document.querySelectorAll('#stream .tool-card:not(.running)').forEach((card) => { card.open = false; });
}
export function summarizeFileChanges(items) {
  const successful = items.filter((item) => item.classList.contains('ok'));
  const failedItems = items.filter((item) => item.classList.contains('fail'));
  const running = items.length - successful.length - failedItems.length;
  const netChanges = new Map();
  successful.forEach((item) => {
    const change = item._change;
    if (!change) return;
    const previous = netChanges.get(item._path);
    if (previous) { previous.after = change.after; previous.kind = change.kind; }
    else netChanges.set(item._path, { path: item._path, kind: change.kind, before: change.before, after: change.after });
  });
  let added = 0, removed = 0;
  const files = [...netChanges.values()].map((change) => {
    const hasStat = change.before != null && change.after != null;
    const stat = changeStats(change.before, change.after);
    added += stat.added;
    removed += stat.removed;
    return Object.assign({}, change, stat, { hasStat: hasStat });
  });
  /* 同一路径失败后又改成功，只算失败尝试，不算失败文件。 */
  const failedPaths = new Set(failedItems.filter((item) => !netChanges.has(item._path)).map((item) => item._path));
  return { files, count: files.length, added, removed, failed: failedPaths.size, running };
}
export function updateAgentStep(step) {
  const stats = summarizeFileChanges([...step._list.querySelectorAll('.change-item')]);
  step.dataset.status = stats.running ? 'running' : stats.failed ? 'fail' : 'ok';
  step._label.textContent = stats.count ? stats.count + ' 个文件已修改'
    : stats.failed ? '文件修改失败' : stats.running ? '文件变更' : '无文件变更';
  step._label.title = step._label.textContent;
  step._add.textContent = '+' + stats.added;
  step._del.textContent = '−' + stats.removed;
  // 没有正文（超过 1MB 被截断）时不出 ±：0 行比不显示更误导
  step._stats.classList.toggle('hidden', !stats.files.some((f) => f.hasStat));
  step._badge.textContent = stats.running ? '运行中' : stats.failed ? stats.failed + ' 失败'
    : stats.count ? stats.count + ' 成功' : '已完成';
  step._badge.className = 'badge ' + (stats.running ? '' : stats.failed ? 'fail' : 'ok');
  updateTurnSummary();
}
export function ensureAgentStep(round) {
  const number = Math.max(1, Number(round) || 1);
  closeThinking();
  S.activeRound = number;
  S.hasTools = true;
  const t = ensureTimeline();
  if (S.activeStep && S.activeStep._round === number && S.activeStep._timeline === t) {
    t.open = true;
    S.activeStep.open = true;
    updateTurnSummary();
    return S.activeStep;
  }
  closeCompletedSteps();
  if (S.steps[number] && S.steps[number]._timeline === t) {
    S.activeStep = S.steps[number];
    t.open = true;
    S.activeStep.open = true;
    updateTurnSummary();
    return S.activeStep;
  }
  stampRoundSecs(S.activeStep);
  const step = el('details', 'card agent-step');
  step.open = true;
  step._round = number;
  step._roundStart = uiNow();
  const head = el('summary', 'agent-step-head');
  head.appendChild(el('span', 'agent-step-title', '轮次 ' + number));
  const secsEl = el('span', 'agent-step-secs', ' · 0秒');
  head.appendChild(secsEl);
  const labelEl = el('span', 'agent-step-label', '文件变更');
  head.appendChild(labelEl);
  const stats = el('span', 'agent-step-stats hidden');
  stats.appendChild(el('span', 'change-stat add', '+0'));
  stats.appendChild(el('span', 'change-stat del', '−0'));
  head.appendChild(stats);
  head.appendChild(el('span', 'badge', '运行中'));
  const body = el('div', 'agent-step-body');
  const list = el('div', 'changes-list');
  body.appendChild(list);
  step.append(head, body);
  step._label = labelEl;
  step._secs = secsEl;
  step._stats = stats;
  step._add = stats.querySelector('.add');
  step._del = stats.querySelector('.del');
  step._badge = head.querySelector('.badge');
  step._body = body;
  step._list = list;
  step._step = head.querySelector('.agent-step-title');
  timelineAppend(step);
  step._timeline = S.timeline;
  S.steps[number] = step;
  S.stepList.push(step);
  S.activeStep = step;
  updateAgentStep(step);
  return step;
}
export function currentFileStats() {
  const items = S.stepList.flatMap((step) => [...step._list.querySelectorAll('.change-item')]);
  return summarizeFileChanges(items);
}
export function renderTaskLedger(tasks) {
  const list = $('turnSummaryTasksList');
  const head = $('turnSummaryTaskHead');
  list.textContent = '';
  if (!tasks.length) {
    list.classList.add('hidden');
    head.classList.add('hidden');
    return;
  }
  const order = { in_progress: 0, pending: 1, completed: 2, dropped: 3 };
  const sorted = [...tasks].sort((a, b) => (order[a && a.status] ?? 9) - (order[b && b.status] ?? 9));
  sorted.forEach((t) => {
    if (!t) return;
    const status = ['completed', 'in_progress', 'dropped'].includes(t.status) ? t.status : 'pending';
    const rowEl = el('div', 'summary-step summary-step-' + status);
    if (status === 'dropped') {
      rowEl.appendChild(el('span', 'summary-step-mark', '⊘'));
      rowEl.appendChild(el('span', 'summary-step-text', String(t.content || '')));
      if (t.drop_reason) rowEl.title = '已放弃：' + t.drop_reason;
    } else {
      const icon = stepIcon(status);
      icon.classList.add('summary-step-mark');
      rowEl.appendChild(icon);
      rowEl.appendChild(el('span', 'summary-step-text', String(t.content || '')));
      if (t.note) rowEl.title = String(t.note);
    }
    list.appendChild(rowEl);
  });
  list.classList.remove('hidden');
  head.classList.remove('hidden');
}
export function renderTurnSummarySteps(todos) {
  const list = $('turnSummaryStepsList');
  list.textContent = '';
  if (!todos.length) {
    list.classList.add('hidden');
    return;
  }
  todos.forEach((t) => {
    if (!t) return;
    const status = t.status === 'completed' ? 'completed' : t.status === 'in_progress' ? 'in_progress' : 'pending';
    const rowEl = el('div', 'summary-step summary-step-' + status);
    const icon = stepIcon(status);
    icon.classList.add('summary-step-mark');
    rowEl.appendChild(icon);
    rowEl.appendChild(el('span', 'summary-step-text', String(t.content || '')));
    if (t.activeForm) rowEl.title = String(t.activeForm);
    list.appendChild(rowEl);
  });
  list.classList.remove('hidden');
}
export function renderTurnSummaryFiles(files) {
  const list = $('turnSummaryFilesList');
  list.textContent = '';
  if (!files.length) {
    list.appendChild(el('div', 'turn-summary-empty', '本轮暂无文件变更'));
    return;
  }
  files.forEach((file) => {
    const row = el('button', 'summary-file');
    row.type = 'button';
    row.appendChild(el('span', 'chg-file-kind ' + (file.kind === 'created' ? 'created' : 'modified'),
      file.kind === 'created' ? '新增' : '修改'));
    const path = el('span', 'summary-file-path', file.path);
    path.title = '在变更窗口中查看完整对比：' + file.path;
    row.append(path);
    if (file.hasStat !== false) {
      row.append(el('span', 'change-stat add', '+' + file.added), el('span', 'change-stat del', '−' + file.removed));
    }
    row.onclick = () => { closeTurnSummary(); openChangesPanel(file.path); };
    list.appendChild(row);
  });
}
/* 任务台账跨轮持久化；「本轮概览」只展示本轮新建或本轮有实质推进（非 pending）的任务。
   「顺手改备注把历史条目降回 pending」不算本轮，历史沿用项不出现。完整台账看 /tasks。 */
export function turnScopedTasks() {
  const all = Array.isArray(S.tasks) ? S.tasks : [];
  // 本轮起点未知时不能把整本台账当本轮：那是历史任务，等 budget/tasks/快照给出起点后再展示
  if (S.turnStartRound == null) return [];
  return all.filter((t) => t && (Number(t.created_round || 0) > S.turnStartRound
    || (Number(t.updated_round || 0) > S.turnStartRound && t.status !== 'pending')));
}
export function updateTurnSummary() {
  if (RT.replaying) { RT.summaryDirty = true; return; }
  const tasks = turnScopedTasks();
  if (!S.hasTools && !tasks.length) return;
  const summary = $('turnSummary');
  const stats = currentFileStats();
  const tools = [...S.turnTools];
  const failures = stats.failed + tools.filter((card) => card.classList.contains('fail')).length;
  const running = S.hasTools && !S.turnFinished && (stats.running > 0 || tools.some((card) => card.classList.contains('running')));
  const state = failures ? 'fail' : running || (S.hasTools && !S.turnFinished) ? 'running' : 'ok';
  summary.classList.remove('hidden');
  summary.dataset.state = state;
  $('turnSummaryFiles').textContent = stats.count ? stats.count + ' 个文件已修改'
    : S.turnFinished ? '本轮无文件变更' : stats.failed ? '文件修改失败' : '暂无文件变更';
  $('turnSummaryAdd').textContent = '+' + stats.added;
  $('turnSummaryDel').textContent = '−' + stats.removed;
  $('turnSummaryStats').classList.toggle('hidden', stats.count === 0 || !stats.files.some((f) => f.hasStat));
  $('turnSummaryState').textContent = failures ? failures + ' 失败'
    : !S.hasTools ? '就绪' : S.turnFinished ? '已完成' : '运行中';
  const tasksEl = $('turnSummaryTasks');
  const taskTotal = tasks.filter((t) => t && t.status !== 'dropped').length;
  const taskDone = tasks.filter((t) => t && t.status === 'completed').length;
  if (taskTotal) {
    tasksEl.textContent = '任务 ' + taskDone + '/' + taskTotal;
    tasksEl.classList.toggle('done', taskDone === taskTotal);
    tasksEl.classList.remove('hidden');
  } else {
    tasksEl.classList.add('hidden');
  }
  renderTaskLedger(tasks);
  const todos = Array.isArray(S.todos) ? S.todos : [];
  const stepsEl = $('turnSummarySteps');
  const done = todos.filter((t) => t && t.status === 'completed').length;
  if (todos.length) {
    stepsEl.textContent = '步骤 ' + done + '/' + todos.length;
    stepsEl.classList.toggle('done', done === todos.length);
    stepsEl.classList.remove('hidden');
  } else {
    stepsEl.classList.add('hidden');
  }
  $('turnSummaryStepHead').classList.toggle('hidden', !todos.length);
  renderTurnSummarySteps(todos);
  $('turnSummaryFileHead').classList.toggle('hidden', !todos.length && !tasks.length);
  $('turnSummaryFileHead').textContent = '变更文件' + (stats.count ? ' · ' + stats.count : '');
  renderTurnSummaryFiles(stats.files);
  const steps = [...document.querySelectorAll('#stream .run-timeline'), ...S.stepList, ...S.turnTools];
  $('turnStepsToggle').textContent = steps.length && steps.every((step) => step.open) ? '收起全部明细' : '展开全部明细';
}
export function closeTurnSummary() {
  $('turnSummaryPopover').classList.add('hidden');
  $('turnSummaryToggle').setAttribute('aria-expanded', 'false');
}
export function toggleTurnSummary() {
  const open = $('turnSummaryPopover').classList.contains('hidden');
  $('turnSummaryPopover').classList.toggle('hidden', !open);
  $('turnSummaryToggle').setAttribute('aria-expanded', String(open));
  // 打开时校准一次快照：空闲会话可能自上次轮末后没再收到事件，起点停在上上轮
  if (open) refresh();
}
export function toggleAllSteps() {
  const steps = [...document.querySelectorAll('#stream .run-timeline'), ...S.stepList, ...S.turnTools];
  const open = steps.some((step) => !step.open);
  steps.forEach((step) => { step.open = open; });
  $('turnStepsToggle').textContent = open ? '收起全部明细' : '展开全部明细';
}

/* ── 待办步骤（结果栏与本轮概览） ───────────────────── */
export const STEP_ICONS = {
  completed: '<svg viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="6.6" fill="none" stroke="currentColor" stroke-width="1.6"/><path d="M4.6 8.3l2.2 2.2 4.6-4.7" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>',
  in_progress: '<svg viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="6.6" fill="none" stroke="currentColor" stroke-opacity=".28" stroke-width="1.6"/><path d="M8 1.4a6.6 6.6 0 0 1 6.6 6.6" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"/></svg>',
  pending: '<svg viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="6" fill="none" stroke="currentColor" stroke-width="1.5" stroke-dasharray="2.4 2.2"/></svg>'
};
export function stepIcon(status) {
  const icon = el('span', 'step-icon step-icon-' + status);
  icon.innerHTML = STEP_ICONS[status] || STEP_ICONS.pending;
  return icon;
}
export function applyTodos(todos) {
  S.todos = Array.isArray(todos) ? todos : [];
  updateTurnSummary();
}
export function applyTasks(tasks) {
  S.tasks = Array.isArray(tasks) ? tasks : [];
  updateTurnSummary();
}
