'use strict';

/* ?probe=1：首屏/回放性能探针（只在显式开启时生效，数据留在 window.__stats 供取证） */
const __PROBE = location.search.includes('probe');
window.__stats = { n: 0, parse: 0, handle: 0, byEvent: {}, cnt: {}, longtasks: [], firstEventAt: 0, lastReplayAt: 0, liveAfter: 0, cacheLoadMs: 0, cacheReplay: 0, cacheItems: 0 };
if (__PROBE && window.PerformanceObserver) {
  try {
    new PerformanceObserver((l) => {
      for (const e of l.getEntries()) window.__stats.longtasks.push([Math.round(e.startTime), Math.round(e.duration)]);
    }).observe({ entryTypes: ['longtask'] });
  } catch (e) { }
}

const $ = (id) => document.getElementById(id);
const stream = $('stream');
const input = $('input');
const suggest = $('suggest');

/* 轨迹回放模式：回放期间不做滚动/全量 DOM 扫描/摘要重算（这些是历史内容，
   每次都做会退化成 O(n²)，首开 42MB 会话实测 20s；结束后统一收尾一次）。 */
let replaying = false;
let replayIdleTimer = 0;
let summaryDirty = false;
/* SSE 自建重连：浏览器 EventSource 自动重连会沿用打开时的 URL（含旧 f<seq>），
   服务端优先 query 续传点，会从打开时重放已渲染事件。这里关掉自动重连，自己退避重连。 */
let sseRetryTimer = 0;
let sseAttempt = 0;
/* 非活跃会话的 /events 会一直 400：探测到就停止自动重连，挂常驻提示等用户点加载 */
let ssePausedToast = null;
let ssePausedSid = '';

function markReplay(p) {
  if (!p || !p.replayed) return;
  replaying = true;
  clearTimeout(replayIdleTimer);
  replayIdleTimer = setTimeout(finishReplay, 1200);
}

function finishReplay() {
  replayIdleTimer = 0;
  if (!replaying) return;
  replaying = false;
  closeCompletedSteps(true);
  if (summaryDirty) { summaryDirty = false; updateTurnSummary(); }
  /* 回放收尾只给「仍在贴底」的用户补一次贴底；回放/续传期间用户已上翻回看时保持原位，
     不能被这次强制滚动拽回底部（断线重连补发尾段时尤其明显）。 */
  if (followBottom) stream.scrollTop = stream.scrollHeight;
}

const S = {
  id: null,
  es: null,
  lastEventId: 0,
  lastFileSeq: 0,
  needsFlashUntil: 0,
  live: {},
  cards: {},
  subagents: {},
  changes: {},
  steps: {},
  stepList: [],
  activeStep: null,
  timeline: null,
  timelineTimer: 0,
  activeRound: null,
  turnTotal: null,
  turnStartedAt: null,
  turnElapsedMs: null,
  turnFinished: false,
  chg: { open: false, selected: null, follow: true, mode: 'full', timer: 0, unchecked: new Set(), busy: false, scope: 'current' },
  turnChanges: [],
  turnSeq: 0,
  turnSnapshotTaken: false,
  fileDiff: { path: null, record: null, mode: 'full' },
  todos: [],
  tasks: [],
  planCard: null,
  lastPlanHash: '',
  hasTools: false,
  turnTools: new Set(),
  approvals: {},
  pendingApprovals: new Set(),
  questions: {},
  pendingQuestions: new Set(),
  askToolIds: new Set(),
  renaming: null,
  think: null,
  commands: [],
  history: [],
  histIdx: -1,
  sugItems: [],
  sugIdx: 0,
  sugKind: null,
  paste: null,
  images: [],
  queue: [],
  queueDrafts: new Map(),
  queueEditing: null,
  busy: false,
  continueBtn: null,
  turnRounds: null,
  turnStartRound: null,
  replayClock: null,
  maxRounds: null,
  pendingModel: null,
  pendingMode: 'ASK',
  models: [],
  compactingCard: null,
  compactAgg: null,
  errAgg: null,
  lastAssistantRow: null,
  sessData: { live: [], persisted: [], archived: [] },
  workspace: null,
  monitorTimer: null,
  panelWidths: { tree: null, preview: null, expanded: null, monitor: null }
};

/* ── 时间线本地缓存（与原生端同思路：先上屏，再续发）──────────
   SSE 事件按会话存 IndexedDB；启动时先逐帧重放缓存（每帧过同一 handle()，
   行内 onclick 闭包随之重建），再带缓存的 last_event_id 让服务端只补尾段。
   hello 每次连接都有、replay_notice 是一次性通知，均不入缓存，避免启动累积噪音行。 */
const CACHE_MAX_EVENTS = 60000;
const cacheDb = (() => {
  let p = null;
  return () => {
    if (p) return p;
    p = new Promise((res, rej) => {
      if (!window.indexedDB) { rej(new Error('no indexeddb')); return; }
      const rq = indexedDB.open('codeagent-cache', 1);
      rq.onupgradeneeded = () => {
        if (!rq.result.objectStoreNames.contains('events')) {
          rq.result.createObjectStore('events', { keyPath: 'sid' });
        }
      };
      rq.onsuccess = () => res(rq.result);
      rq.onerror = () => rej(rq.error || new Error('idb open failed'));
    });
    return p;
  };
})();
async function cacheLoad(sid) {
  try {
    const db = await cacheDb();
    return await new Promise((res) => {
      const rq = db.transaction('events', 'readonly').objectStore('events').get(sid);
      rq.onsuccess = () => res(rq.result || null);
      rq.onerror = () => res(null);
    });
  } catch (e) { return null; }
}
async function cacheSave(rec) {
  try {
    const db = await cacheDb();
    await new Promise((res) => {
      const tx = db.transaction('events', 'readwrite');
      tx.objectStore('events').put(rec);
      tx.oncomplete = res; tx.onerror = res; tx.onabort = res;
    });
  } catch (e) { }
}
function cacheDrop(sid) {
  cacheDb().then((db) => db.transaction('events', 'readwrite').objectStore('events').delete(sid)).catch(() => { });
}
/* 缓存状态与 S 解耦：换会话时整体作废，避免串台 */
let cacheEpoch = 0;
let cacheState = { events: [], painted: false, overflow: false, timer: 0 };
function resetCacheState() {
  cacheEpoch++;
  clearTimeout(cacheState.timer);
  cacheState = { events: [], painted: false, overflow: false, timer: 0 };
}
function cacheRecord(name, p) {
  if (!S.id || cacheState.overflow) return;
  if (name === 'hello' || name === 'replay_notice') return;
  cacheState.events.push([name, p]);
  if (cacheState.events.length > CACHE_MAX_EVENTS) {
    // 超量会话不落盘：截断的事件流重建不出正确历史，宁可不缓存
    cacheState.overflow = true;
    cacheState.events = [];
    cacheDrop(S.id);
    return;
  }
  clearTimeout(cacheState.timer);
  cacheState.timer = setTimeout(flushCacheSave, 1500);
}
function flushCacheSave() {
  const c = cacheState;
  clearTimeout(c.timer);
  c.timer = 0;
  if (!S.id || c.overflow || !c.events.length) return;
  cacheSave({ sid: S.id, v: 1, last: S.lastEventId ? String(S.lastEventId) : '', saved_at: Date.now(), events: c.events });
}
document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'hidden') flushCacheSave(); });
window.addEventListener('pagehide', flushCacheSave);

/* 逐帧重放缓存：分块走 rAF，首屏几百毫秒内先出一批行，同时避免长任务 */
function cacheReplay(list, tok) {
  return new Promise((resolve) => {
    replaying = true;
    clearTimeout(replayIdleTimer);
    replayIdleTimer = 0;
    let i = 0;
    const step = () => {
      if (tok !== cacheEpoch) { resolve(); return; }
      const t0 = __PROBE ? performance.now() : 0;
      const end = Math.min(i + 600, list.length);
      for (; i < end; i++) {
        const n = list[i][0];
        const p = list[i][1];
        S.replayClock = p && p.ts ? Date.parse(p.ts) : null;
        handle(n, p);
      }
      if (__PROBE) {
        const st = window.__stats;
        st.cacheReplay += performance.now() - t0;
        st.cacheItems = list.length;
      }
      if (i < list.length) requestAnimationFrame(step); else resolve();
    };
    requestAnimationFrame(step);
  });
}

/* 打开会话事件流：有缓存先上屏，再让服务端只补尾段；无缓存走原整段回放。
   缓存重放期间 SSE 立刻连上，尾段帧先压进 cacheHold，重放完按序补渲——
   后台页签 rAF 被节流也不会拖慢连接，服务端环形缓冲更不会因此丢帧。 */
let cacheHold = null;
async function openSessionEvents() {
  const id = S.id;
  const tok = ++cacheEpoch;
  const t0 = performance.now();
  S.lastEventId = 0;
  S.lastFileSeq = 0;
  cacheHold = null;
  let rec = null;
  try { rec = await cacheLoad(id); } catch (e) { rec = null; }
  if (tok !== cacheEpoch || S.id !== id) return;
  if (rec && rec.v === 1 && Array.isArray(rec.events) && rec.events.length) {
    cacheState.events = rec.events;
    cacheState.painted = true;
    S.lastEventId = rec.last || 0;
    if (__PROBE) window.__stats.cacheLoadMs = Math.round(performance.now() - t0);
    const hold = [];
    cacheHold = hold;
    const rep = cacheReplay(rec.events, tok);
    connect();
    await rep;
    if (cacheHold === hold) cacheHold = null;
    if (tok !== cacheEpoch || S.id !== id) return;
    finishReplay();
    if (hold.length) {
      replaying = true;
      for (let j = 0; j < hold.length; j++) {
        const n = hold[j][0];
        const p = hold[j][1];
        S.replayClock = p && p.replayed && p.ts ? Date.parse(p.ts) : null;
        handle(n, p);
        cacheRecord(n, p);
      }
      finishReplay();
    }
  } else if (__PROBE) {
    window.__stats.cacheLoadMs = Math.round(performance.now() - t0);
  }
  if (!S.es) connect();
}

function el(tag, cls, text) {
  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text !== undefined) n.textContent = text;
  return n;
}

/* 自动跟随底部：贴底时内容增长立即贴底；用户上翻后暂停，滚回底部附近自动恢复。 */
const STICK_THRESHOLD = 60;
let followBottom = true;
function atBottom() {
  return stream.scrollHeight - stream.scrollTop - stream.clientHeight < STICK_THRESHOLD;
}
stream.addEventListener('scroll', () => { followBottom = atBottom(); }, { passive: true });
/* 流式 Markdown、图片、折叠卡片会异步撑高；高度变化时也补一次贴底。 */
const bottomObserver = new ResizeObserver(() => stickBottom());
function stickBottom(force) {
  if (force) followBottom = true;
  if (!followBottom) return;
  /* 回放期跳过同步布局（scrollHeight 读一次等于全文档重排），结束时统一滚到底 */
  if (replaying) return;
  stream.scrollTop = stream.scrollHeight;
}
function push(node) {
  stream.appendChild(node);
  bottomObserver.observe(node);
  stickBottom();
  return node;
}
function scrollStick() { stickBottom(); }

function stopTimeline() {
  if (S.timelineTimer) clearInterval(S.timelineTimer);
  S.timelineTimer = 0;
  S.timeline = null;
}
function ensureTimeline() {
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
    if (!S.timeline) return;
    S.timeline._meta.textContent = ' · ' + timelineSeconds(S.timeline) + '秒';
    const step = S.activeStep;
    if (step && step._roundEnd == null && step._secs) {
      step._secs.textContent = ' · ' + roundSeconds(step) + '秒';
    }
  }, 1000);
  return t;
}
/* 回放时事件是瞬间灌入的：计时一律走 uiNow，回放按事件 ts，实时按墙钟。 */
function uiNow() {
  return S.replayClock != null ? S.replayClock : Date.now();
}
function timelineSeconds(t) {
  return Math.max(0, Math.floor((uiNow() - t._start) / 1000));
}
function roundSeconds(step) {
  if (step._roundStart == null) return 0;
  return Math.max(0, Math.floor(((step._roundEnd == null ? uiNow() : step._roundEnd) - step._roundStart) / 1000));
}
function stampRoundSecs(step) {
  if (!step || step._roundEnd != null || step._roundStart == null) return;
  step._roundEnd = uiNow();
  if (step._secs) step._secs.textContent = ' · ' + roundSeconds(step) + '秒';
}
function refreshTimelineCount() {
  /* 头部不再展示动作计数，保留空实现供既有调用点使用 */
}
function timelineAppend(node) {
  const t = ensureTimeline();
  t.open = true;
  t._body.appendChild(node);
  scrollStick();
  return node;
}
function finishTimeline(status = 'ok') {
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
function thinkSnippet(text) {
  const flat = String(text || '').replace(/\s+/g, ' ').trim();
  if (!flat) return '';
  return flat.length > 72 ? flat.slice(0, 72) + '…' : flat;
}
function closeThinking() {
  if (!S.think) return;
  const t = S.think;
  flushThink(t);
  t.el.dataset.status = 'ok';
  t.el.open = false;
  const secs = Math.max(0, Math.round((uiNow() - t.startedAt) / 1000));
  t.sum.textContent = '已思考' + (t.snippet ? ' · ' + t.snippet : '') + ' · ' + secs + '秒';
  S.think = null;
}

function resetStepTracking() {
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
function closeCompletedSteps(force) {
  /* 回放期每次事件都全量 querySelector 会退化成 O(n²)，收尾时统一做一次 */
  if (replaying && !force) return;
  S.stepList.forEach((step) => {
    if (step.dataset.status !== 'running') step.open = false;
  });
  document.querySelectorAll('#stream .tool-card:not(.running)').forEach((card) => { card.open = false; });
}
function summarizeFileChanges(items) {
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
function updateAgentStep(step) {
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
function ensureAgentStep(round) {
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
function currentFileStats() {
  const items = S.stepList.flatMap((step) => [...step._list.querySelectorAll('.change-item')]);
  return summarizeFileChanges(items);
}
function renderTaskLedger(tasks) {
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
function renderTurnSummarySteps(todos) {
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
function renderTurnSummaryFiles(files) {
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
function turnScopedTasks() {
  const all = Array.isArray(S.tasks) ? S.tasks : [];
  // 本轮起点未知时不能把整本台账当本轮：那是历史任务，等 budget/tasks/快照给出起点后再展示
  if (S.turnStartRound == null) return [];
  return all.filter((t) => t && (Number(t.created_round || 0) > S.turnStartRound
    || (Number(t.updated_round || 0) > S.turnStartRound && t.status !== 'pending')));
}
function updateTurnSummary() {
  if (replaying) { summaryDirty = true; return; }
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
function closeTurnSummary() {
  $('turnSummaryPopover').classList.add('hidden');
  $('turnSummaryToggle').setAttribute('aria-expanded', 'false');
}
function toggleTurnSummary() {
  const open = $('turnSummaryPopover').classList.contains('hidden');
  $('turnSummaryPopover').classList.toggle('hidden', !open);
  $('turnSummaryToggle').setAttribute('aria-expanded', String(open));
  // 打开时校准一次快照：空闲会话可能自上次轮末后没再收到事件，起点停在上上轮
  if (open) refresh();
}
function toggleAllSteps() {
  const steps = [...document.querySelectorAll('#stream .run-timeline'), ...S.stepList, ...S.turnTools];
  const open = steps.some((step) => !step.open);
  steps.forEach((step) => { step.open = open; });
  $('turnStepsToggle').textContent = open ? '收起全部明细' : '展开全部明细';
}

/* ── 执行与变更窗口 ───────────────────────────────── */
const CHG_LINE_CAP = 6000;
const CHG_CONTEXT = 3;

function turnElapsedMs() {
  if (S.turnFinished && S.turnElapsedMs != null) return S.turnElapsedMs;
  if (!S.turnStartedAt) return 0;
  return uiNow() - S.turnStartedAt;
}
function fmtElapsed(ms) {
  const s = Math.max(0, Math.round(ms / 1000));
  if (s < 60) return s + '秒';
  return Math.floor(s / 60) + '分' + String(s % 60).padStart(2, '0') + '秒';
}
function collectTurnChanges() {
  const net = new Map();
  const failed = [];
  const failedAt = new Map();
  const running = [];
  S.stepList.forEach((step) => {
    [...step._list.querySelectorAll('.change-item')].forEach((item) => {
      if (item.classList.contains('running')) {
        if (!running.some((r) => r.path === item._path)) running.push({ path: item._path, round: step._round });
        return;
      }
      if (item.classList.contains('fail')) {
        failedAt.set(item._path, (failedAt.get(item._path) || 0) + 1);
        if (!failed.some((f) => f.path === item._path)) failed.push({ path: item._path, round: step._round });
        return;
      }
      const ch = item._change;
      if (!ch) return;
      const prev = net.get(item._path);
      if (prev) {
        prev.change.after = ch.after;
        prev.change.after_truncated = ch.after_truncated;
      } else {
        net.set(item._path, { path: item._path, round: step._round, change: Object.assign({}, ch) });
      }
    });
  });
  /* 失败尝试不能盖掉同路径的成功变更：文件状态看最终是否有成功写入。 */
  const failedOnly = failed.filter((f) => !net.has(f.path));
  const files = [...net.values()].map((f) => {
    const attempts = failedAt.get(f.path) || 0;
    const hasStat = f.change.before != null && f.change.after != null;
    return Object.assign(f, changeStats(f.change.before, f.change.after), { hasStat: hasStat },
      attempts ? { failedAttempts: attempts } : {});
  });
  const added = files.reduce((n, f) => n + f.added, 0);
  const removed = files.reduce((n, f) => n + f.removed, 0);
  return { files, failed: failedOnly, running, added, removed };
}
function turnStatus() {
  const changes = collectTurnChanges();
  const toolFail = [...S.turnTools].filter((card) => card.classList.contains('fail')).length;
  const failed = changes.failed.length + toolFail;
  if (!S.hasTools && !S.turnFinished) return { key: 'idle', text: '待开始', failed };
  if (S.turnFinished) return { key: failed ? 'fail' : 'ok', text: failed ? '失败' : '已完成', failed };
  return { key: 'running', text: '运行中', failed };
}
/* 完结轮次快照：新一轮开始前调用，保留文件变更供抽屉回看（提交仍只针对本轮）。 */
function snapshotCompletedTurn() {
  if (!S.turnFinished || S.turnSnapshotTaken) return;
  S.turnSnapshotTaken = true;
  const changes = collectTurnChanges();
  if (!changes.files.length) return;
  const status = turnStatus();
  const rounds = S.stepList.map((step) => step._round).filter(Boolean);
  const from = rounds.length ? Math.min(...rounds) : 1;
  const to = S.turnTotal || Math.max(from, ...rounds, 1);
  const started = S.turnStartedAt ? new Date(S.turnStartedAt) : new Date();
  S.turnSeq += 1;
  S.turnChanges.push({
    id: 'turn-' + S.turnSeq,
    time: started.toLocaleTimeString('zh-CN', { hour12: false, hour: '2-digit', minute: '2-digit' }),
    rounds: from === to ? String(from) : from + '–' + to,
    files: changes.files,
    added: changes.added, removed: changes.removed,
    toolCount: S.turnTools.size + S.stepList.reduce((n, step) => n + step._list.querySelectorAll('.change-item').length, 0),
    failed: status.failed, status: status.key, statusText: status.text,
    elapsed: turnElapsedMs()
  });
  if (S.turnChanges.length > 20) S.turnChanges.splice(0, S.turnChanges.length - 20);
}
function activeChangeSet() {
  const hit = S.turnChanges.find((t) => t.id === S.chg.scope);
  return hit || collectTurnChanges();
}
function isHistoryScope() {
  return S.chg.scope !== 'current' && S.turnChanges.some((t) => t.id === S.chg.scope);
}
function renderScopeOptions() {
  const sel = $('chgScope');
  if (!sel) return;
  sel.textContent = '';
  const currentFiles = collectTurnChanges().files.length;
  const cur = document.createElement('option');
  cur.value = 'current';
  cur.textContent = '本轮' + (currentFiles ? ' · ' + currentFiles + ' 文件' : '');
  sel.appendChild(cur);
  [...S.turnChanges].reverse().forEach((t) => {
    const opt = document.createElement('option');
    opt.value = t.id;
    opt.textContent = t.time + ' · 轮次 ' + t.rounds + ' · ' + t.files.length + ' 文件';
    sel.appendChild(opt);
  });
  if (S.chg.scope !== 'current' && !S.turnChanges.some((t) => t.id === S.chg.scope)) S.chg.scope = 'current';
  sel.value = S.chg.scope;
  sel.classList.toggle('hidden', !S.turnChanges.length);
}
function renderChangesPanel() {
  if (!S.chg.open) return;
  const historical = isHistoryScope();
  const snap = historical ? S.turnChanges.find((t) => t.id === S.chg.scope) : null;
  const changes = historical ? { files: snap.files, running: [], failed: [], added: snap.added, removed: snap.removed }
    : collectTurnChanges();
  const status = historical ? { key: snap.status, text: snap.statusText, failed: snap.failed } : turnStatus();
  const stateEl = $('chgState');
  stateEl.textContent = historical ? '历史轮次 · ' + snap.statusText : status.text;
  stateEl.dataset.state = status.key;
  $('chgElapsed').textContent = historical
    ? fmtElapsed(snap.elapsed)
    : status.key === 'idle' ? '0秒' : fmtElapsed(turnElapsedMs());

  renderScopeOptions();

  const head = $('chgHeadStats');
  head.textContent = '';
  const chip = (label, value) => {
    const c = el('span', 'chg-chip', label);
    if (value !== undefined) c.appendChild(el('b', null, String(value)));
    head.appendChild(c);
  };
  /* 文件工具也计入工具数：change-item 与工具调用一一对应。 */
  const fileToolCalls = S.stepList.reduce((n, step) => n + step._list.querySelectorAll('.change-item').length, 0);
  chip('工具', historical ? snap.toolCount : S.turnTools.size + fileToolCalls);
  chip('文件', changes.files.length);
  if (changes.files.some((f) => f.hasStat)) {
    const diffChip = el('span', 'chg-chip');
    diffChip.appendChild(el('span', 'change-stat add', '+' + changes.added));
    diffChip.appendChild(el('span', 'change-stat del', '−' + changes.removed));
    head.appendChild(diffChip);
  }
  if (status.failed) chip('失败', status.failed);

  const rows = [];
  changes.files.forEach((f) => rows.push({
    path: f.path, kind: f.change.kind === 'created' ? 'created' : 'modified',
    label: f.change.kind === 'created' ? '新增' : '修改',
    add: f.added, del: f.removed, hasStat: f.hasStat !== false,
    selectable: true, attempts: f.failedAttempts || 0
  }));
  changes.running.forEach((r) => {
    if (!rows.some((x) => x.path === r.path)) rows.push({ path: r.path, kind: 'running', label: '进行中', selectable: false });
  });

  const filesBox = $('chgFiles');
  filesBox.textContent = '';
  filesBox.classList.toggle('history', historical);
  /* 失败尝试没有产生文件变更，不列入变更文件；失败明细仍在时间线，失败计数见头部。 */
  $('chgFileMeta').textContent = changes.files.length
    + (changes.running.length ? ' · ' + changes.running.length + ' 进行中' : '');
  if (!rows.length) {
    filesBox.appendChild(el('div', 'chg-empty', historical
      ? '该轮次没有文件变更。'
      : S.turnChanges.length ? '本轮暂无文件变更；可切换上方历史轮次查看。' : '本轮暂无文件变更。'));
  }
  rows.forEach((r) => {
    const rowEl = el('div', 'chg-file');
    rowEl.setAttribute('role', 'button');
    rowEl.tabIndex = r.selectable ? 0 : -1;
    if (!r.selectable) rowEl.dataset.disabled = 'true';
    const check = el('input', 'chg-check');
    check.type = 'checkbox';
    check.checked = !historical && r.selectable && !S.chg.unchecked.has(r.path);
    check.disabled = !r.selectable || historical;
    check.setAttribute('aria-label', '勾选提交 ' + r.path);
    check.onclick = (ev) => ev.stopPropagation();
    check.onchange = () => {
      if (check.checked) S.chg.unchecked.delete(r.path);
      else S.chg.unchecked.add(r.path);
      renderCommitMeta();
    };
    rowEl.appendChild(check);
    rowEl.appendChild(el('span', 'chg-file-kind ' + r.kind, r.label));
    const main = el('span', 'chg-file-main');
    const pathEl = el('span', 'chg-file-path', r.path);
    pathEl.title = r.path;
    main.appendChild(pathEl);
    main.appendChild(el('span', 'chg-file-sub',
      r.kind === 'running' ? '写入中…'
        : '点击查看完整对比' + (r.attempts ? ' · 含 ' + r.attempts + ' 次失败尝试' : '')));
    rowEl.appendChild(main);
    if (r.add != null && r.hasStat) {
      const statsEl = el('span', 'chg-file-stats');
      statsEl.appendChild(el('span', 'change-stat add', '+' + r.add));
      statsEl.appendChild(el('span', 'change-stat del', '−' + r.del));
      rowEl.appendChild(statsEl);
    }
    rowEl.setAttribute('aria-current', String(S.chg.selected === r.path));
    if (r.selectable) {
      const pick = () => { S.chg.selected = r.path; S.chg.follow = false; renderChangesPanel(); };
      rowEl.onclick = (ev) => { if (ev.target === check) return; pick(); };
      rowEl.onkeydown = (ev) => { if (ev.key === 'Enter' || ev.key === ' ') { ev.preventDefault(); pick(); } };
    }
    filesBox.appendChild(rowEl);
  });

  if (S.chg.follow) {
    const last = [...rows].reverse().find((r) => r.selectable);
    if (last) S.chg.selected = last.path;
  }
  if (!rows.some((r) => r.path === S.chg.selected && r.selectable)) {
    const last = [...rows].reverse().find((r) => r.selectable);
    S.chg.selected = last ? last.path : null;
  }
  renderChangesDiff(changes);
  renderCommitMeta();
}

/* ── 变更闭环：勾选提交 ───────────────────────────── */
function selectedCommitFiles() {
  return collectTurnChanges().files.map((f) => f.path).filter((p) => !S.chg.unchecked.has(p));
}
function renderCommitMeta() {
  const historical = isHistoryScope();
  const all = historical ? 0 : collectTurnChanges().files.length;
  const picked = historical ? 0 : selectedCommitFiles().length;
  $('chgSelMeta').textContent = historical ? '历史轮次 · 仅供查看'
    : all ? picked + ' / ' + all + ' 已勾选' : '暂无文件';
  $('chgMsg').disabled = historical;
  [['chgCommit', false], ['chgCommitPush', true]].forEach(([id]) => {
    const btn = $(id);
    if (btn) btn.disabled = S.chg.busy || historical || picked === 0;
  });
}
function showCommitOut(text) {
  const out = $('chgCommitOut');
  out.textContent = text;
  out.classList.toggle('hidden', !text);
}
async function commitChanges(push) {
  if (S.chg.busy) return;
  if (isHistoryScope()) { showCommitOut('历史轮次仅供查看，提交只针对本轮。'); return; }
  const files = selectedCommitFiles();
  const message = ($('chgMsg').value || '').trim();
  if (!files.length) { showCommitOut('请先勾选要提交的文件。'); return; }
  if (!message) { showCommitOut('请填写提交说明。'); $('chgMsg').focus(); return; }
  S.chg.busy = true;
  renderCommitMeta();
  showCommitOut('正在' + (push ? '提交并推送' : '提交') + '…');
  try {
    const r = await api('/sessions/' + S.id + '/git/commit', {
      method: 'POST', body: JSON.stringify({ files, message, push })
    });
    const lines = [r.message || (r.ok ? '已提交' : '提交失败')];
    (r.steps || []).forEach((s) => lines.push('$ ' + s.cmd + ' → exit ' + s.exit
      + (s.output ? '\n' + s.output : '')));
    showCommitOut(lines.join('\n'));
    if (r.committed) {
      row(r.ok ? 'system' : 'warn', '提交', (r.message || '已提交 ' + r.commit)
        + (r.commit ? '（' + r.commit + '）' : ''));
      files.forEach((f) => S.chg.unchecked.add(f));
      $('chgMsg').value = '';
    } else {
      row('error', '提交失败', r.message || '未产生提交');
    }
  } catch (e) {
    showCommitOut('提交失败：' + e.message);
    row('error', '提交失败', e.message);
  } finally {
    S.chg.busy = false;
    if (S.chg.open) renderChangesPanel();
  }
}

/* ── 待办步骤（结果栏与本轮概览） ───────────────────── */
const STEP_ICONS = {
  completed: '<svg viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="6.6" fill="none" stroke="currentColor" stroke-width="1.6"/><path d="M4.6 8.3l2.2 2.2 4.6-4.7" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>',
  in_progress: '<svg viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="6.6" fill="none" stroke="currentColor" stroke-opacity=".28" stroke-width="1.6"/><path d="M8 1.4a6.6 6.6 0 0 1 6.6 6.6" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"/></svg>',
  pending: '<svg viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="6" fill="none" stroke="currentColor" stroke-width="1.5" stroke-dasharray="2.4 2.2"/></svg>'
};
function stepIcon(status) {
  const icon = el('span', 'step-icon step-icon-' + status);
  icon.innerHTML = STEP_ICONS[status] || STEP_ICONS.pending;
  return icon;
}
function applyTodos(todos) {
  S.todos = Array.isArray(todos) ? todos : [];
  updateTurnSummary();
}
function applyTasks(tasks) {
  S.tasks = Array.isArray(tasks) ? tasks : [];
  updateTurnSummary();
}

/* ── 计划确认卡 ───────────────────────────────────── */
const READONLY_INTENTS = new Set(['QUESTION', 'ANALYZE', 'LOCATE', 'REPORT']);
/* 只在「真的是计划」时弹卡：只读意图、缺三件套、与上次计划同文都不打扰用户。 */
function shouldRenderPlanCard(p) {
  const text = String(p.final_text || '').trim();
  if (!text) return false;
  if (READONLY_INTENTS.has(String(p.intent || ''))) return false;
  if (!(text.includes('验收标准') && text.includes('影响文件')
        && (text.includes('风险') || text.includes('回滚')))) return false;
  let hash = 0;
  for (let i = 0; i < text.length; i++) hash = (hash * 31 + text.charCodeAt(i)) | 0;
  const key = String(hash);
  if (key === S.lastPlanHash) return false;
  S.lastPlanHash = key;
  return true;
}
function renderPlanCard(text) {
  if (S.planCard) S.planCard.remove();
  const card = el('div', 'card plan-card');
  card.appendChild(el('div', 'plan-kicker', 'PLAN 模式 · 待确认'));
  card.appendChild(el('div', 'plan-title', '执行计划'));
  const det = el('details', 'plan-details');
  det.appendChild(el('summary', null, '查看计划全文'));
  const body = el('div', 'md plan-body');
  mdBody(body, text);
  det.appendChild(body);
  card.appendChild(det);
  const acts = el('div', 'plan-acts');
  const go = el('button', 'plan-go', '按计划执行');
  const tweak = el('button', 'ghost mini', '先修改计划');
  go.onclick = () => approvePlan(card, go);
  tweak.onclick = () => { input.focus(); input.placeholder = '说明要调整的计划要点…'; };
  acts.append(go, tweak);
  card.appendChild(acts);
  push(card);
  S.planCard = card;
  return card;
}
async function approvePlan(card, btn) {
  if (btn.disabled) return;
  btn.disabled = true;
  btn.textContent = '确认中…';
  try {
    const r = await api('/sessions/' + S.id + '/plan/approve', { method: 'POST', body: JSON.stringify({}) });
    $('modeLabel').textContent = r.mode;
    S.pendingMode = r.mode;
    card.dataset.state = 'approved';
    const kicker = card.querySelector('.plan-kicker');
    if (kicker) kicker.textContent = 'PLAN 已确认 · 执行中';
    btn.textContent = '已确认，执行中…';
    const tweak = card.querySelector('.plan-acts .ghost');
    if (tweak) tweak.remove();
    input.placeholder = '给 code-agent 发消息…';
  } catch (e) {
    btn.disabled = false;
    btn.textContent = '按计划执行';
    row('error', '计划确认失败', e.message);
  }
}
function renderChangesDiff(changes) {
  const pathEl = $('chgPath');
  const meta = $('chgMeta');
  const body = $('chgDiff');
  const previewBtn = $('chgPreview');
  meta.textContent = '';
  body.textContent = '';
  const rec = changes.files.find((f) => f.path === S.chg.selected);
  if (!rec) {
    pathEl.textContent = '选择左侧文件查看差异';
    previewBtn.classList.add('hidden');
    body.appendChild(el('div', 'chg-empty', '本轮暂无文件变更；执行中的写入完成后会实时出现在这里。'));
    return;
  }
  pathEl.textContent = rec.path;
  pathEl.title = rec.path;
  previewBtn.classList.remove('hidden');
  previewBtn.onclick = () => { closeChangesPanel(); jumpToPreview(rec.path); };
  const change = rec.change;
  if (!paintDiff(meta, body, change, S.chg.mode, '，全文请用文件预览')) {
    body.appendChild(el('div', 'chg-empty', '可点击「打开文件预览」查看当前内容。'));
  }
}
function syncChgMode() {
  [['chgModeFull', 'full'], ['chgModeDiff', 'diff']].forEach(([id, mode]) => {
    const on = S.chg.mode === mode;
    $(id).classList.toggle('on', on);
    $(id).setAttribute('aria-pressed', String(on));
  });
}
function openChangesPanel(path) {
  if (path) { S.chg.scope = 'current'; S.chg.selected = path; S.chg.follow = false; }
  S.chg.open = true;
  $('changesModal').classList.remove('hidden');
  syncChgMode();
  renderChangesPanel();
  if (!S.chg.timer) {
    S.chg.timer = setInterval(() => {
      if (S.chg.open && !S.turnFinished && (S.hasTools || S.turnStartedAt)) {
        $('chgElapsed').textContent = fmtElapsed(turnElapsedMs());
      }
    }, 1000);
  }
}
function closeChangesPanel() {
  S.chg.open = false;
  $('changesModal').classList.add('hidden');
  if (S.chg.timer) { clearInterval(S.chg.timer); S.chg.timer = 0; }
}
function resultChangesBlock(files) {
  const box = el('div', 'result-changes');
  box.appendChild(el('div', 'result-changes-head', '变更文件 · ' + files.length + ' 个'));
  const list = el('div', 'result-changes-list');
  files.forEach((file) => {
    const row = el('button', 'result-change');
    row.type = 'button';
    row.appendChild(el('span', 'chg-file-kind ' + (file.change.kind === 'created' ? 'created' : 'modified'),
      file.change.kind === 'created' ? '新增' : '修改'));
    const path = el('span', 'result-change-path', file.path);
    path.title = '在变更窗口中查看完整对比：' + file.path;
    row.appendChild(path);
    if (file.hasStat !== false) {
      row.appendChild(el('span', 'change-stat add', '+' + file.added));
      row.appendChild(el('span', 'change-stat del', '−' + file.removed));
    }
    row.onclick = () => openChangesPanel(file.path);
    list.appendChild(row);
  });
  box.appendChild(list);
  return box;
}

/* ── 消息行 ───────────────────────────────────────── */
function row(kind, who, text, target = null) {
  const r = el('div', 'row ' + kind);
  r.appendChild(el('div', 'who', who));
  const b = el('div', 'body', text === undefined ? '' : text);
  r.appendChild(b);
  if (kind === 'user' || kind === 'assistant') addMsgActs(r, b, kind);
  if (target) target.appendChild(r);
  else push(r);
  return b;
}
function mdBody(b, text) { b.innerHTML = MD.render(text); MD.bindCopy(b); }

/* 用户附图：新版事件带落盘附件 URL；旧轨迹只有 message 记录里的 dataURL，也一并回显 */
function rowWithImages(kind, who, text, images) {
  const b = row(kind, who, text);
  attachUserImages(b, images);
  return b;
}

function attachUserImages(body, images) {
  if (!body || !Array.isArray(images) || !images.length) return;
  if (body.querySelector('.user-images')) return;
  const strip = el('div', 'user-images');
  images.forEach((img) => {
    const url = typeof img === 'string' ? img : (img && img.url);
    if (!url) return;
    const name = typeof img === 'string' ? '附图' : (img.name || '附图');
    const link = el('a', 'user-image');
    link.href = url;
    link.title = '点击放大：' + name;
    link.addEventListener('click', (e) => { e.preventDefault(); openImageViewer(url, name); });
    const im = el('img');
    im.src = url;
    im.alt = name;
    im.loading = 'lazy';
    link.appendChild(im);
    strip.appendChild(link);
  });
  if (strip.childElementCount) body.appendChild(strip);
}

/* 图片灯箱：放大在页内查看，不新开浏览器窗口；Esc / 空白处 / × 关闭 */
function openImageViewer(url, name) {
  let ov = $('imgViewer');
  if (!ov) {
    ov = el('div', 'img-viewer hidden');
    ov.id = 'imgViewer';
    ov.setAttribute('role', 'dialog');
    ov.setAttribute('aria-modal', 'true');
    const x = el('button', 'img-viewer-close', '×');
    x.id = 'imgViewerClose';
    x.type = 'button';
    x.title = '关闭（Esc）';
    const im = el('img', 'img-viewer-img');
    im.id = 'imgViewerImg';
    im.alt = '原图';
    const cap = el('div', 'img-viewer-cap');
    cap.id = 'imgViewerCap';
    ov.append(x, im, cap);
    document.body.appendChild(ov);
    ov.addEventListener('click', (e) => {
      if (e.target === ov || e.target === x) closeImageViewer();
    });
    /* 捕获阶段拦 Esc：会话的「Esc 中断」在冒泡阶段，灯箱打开时只关灯箱 */
    document.addEventListener('keydown', (e) => {
      if (e.key !== 'Escape') return;
      const v = $('imgViewer');
      if (!v || v.classList.contains('hidden')) return;
      e.preventDefault();
      e.stopPropagation();
      closeImageViewer();
    }, true);
  }
  const im = $('imgViewerImg');
  im.src = url;
  im.alt = name || '原图';
  $('imgViewerCap').textContent = (name || '原图') + ' · 点击空白处或 Esc 关闭';
  ov.classList.remove('hidden');
}
function closeImageViewer() {
  const ov = $('imgViewer');
  if (!ov) return;
  ov.classList.add('hidden');
  const im = $('imgViewerImg');
  if (im) im.removeAttribute('src');
}

/* 子代理回执正文是结构化 JSON：时间线只留标题行与终态，细节以子任务卡为准 */
function clipReceipt(text) {
  const raw = String(text || '');
  const first = raw.split('\n')[0];
  const at = raw.indexOf('{');
  if (at >= 0) {
    try {
      const status = JSON.parse(raw.slice(at)).status;
      if (status) return first + ' · ' + status;
    } catch (_) {
      /* 非 JSON 回执只显示标题行 */
    }
  }
  return first;
}
function addMsgActs(r, b, kind) {
  const acts = el('div', 'msgacts');
  const copy = el('button', 'ghost mini', '复制');
  copy.onclick = () => MD.copyText(msgCopyText(r, b)).then(() => {
    copy.textContent = '已复制'; setTimeout(() => { copy.textContent = '复制'; }, 1200);
  });
  acts.appendChild(copy);
  if (kind === 'user') {
    const edit = el('button', 'ghost mini', '编辑');
    edit.onclick = () => { input.value = b.innerText; autoGrow(); input.focus(); };
    acts.appendChild(edit);
  }
  r.appendChild(acts);
}

/* 复制时现读 DOM：回放时最终答复可能在 result 事件之后才补齐，快照文本会漏内容。 */
function msgCopyText(r, b) {
  const body = b || r.querySelector('.body');
  if (!body) return r.dataset.copyText || '';
  const hasLedger = Array.from(body.children).some((n) => n.classList.contains('ledger-summary'));
  if (!hasLedger) return r.dataset.copyText || body.innerText;
  const parts = [];
  Array.from(body.children).forEach((node) => {
    if (node.classList.contains('ledger-summary')) {
      parts.push(node.dataset.copyText || node.innerText);
    } else {
      const text = node.innerText.trim();
      if (text) parts.push(text);
    }
  });
  return parts.join('\n\n');
}

/* 结果汇总里的「台账核对」是多段信息用分号拼成的一行，直接读很费劲。
 * 这里只改展示：计数拆成统计条，未完成/已放弃任务逐条列出；复制仍拿到可读文本。 */
function shapeResultSummary(row, ledger) {
  const body = row.querySelector('.body');
  if (!body) return;
  const copyParts = [];
  let replaced = false;
  Array.from(body.children).forEach((node) => {
    const text = String(node.textContent || '').trim();
    const model = node.tagName === 'P' && /^台账核对[：:]/.test(text)
      ? ledgerModel(text, ledger) : null;
    if (model) {
      copyParts.push(ledgerCopyText(model));
      node.replaceWith(renderLedgerBlock(model));
      replaced = true;
      return;
    }
    if (node.innerText.trim()) copyParts.push(node.innerText.trim());
  });
  if (!replaced) {
    // 正文没写台账行时，用 result 事件里的结构化台账兜底，保证汇总里能看到完成度。
    const model = ledgerModel('', ledger);
    if (model && model.total) {
      body.appendChild(renderLedgerBlock(model));
      copyParts.push(ledgerCopyText(model));
      replaced = true;
    }
  }
  if (replaced) row.dataset.copyText = copyParts.join('\n\n');
}

function ledgerModel(text, ledger) {
  const tasks = ledger && Array.isArray(ledger.tasks) ? ledger.tasks : null;
  const totalMatch = text.match(/共\s*(\d+)\s*项/);
  if (tasks && tasks.length && (!totalMatch || Number(totalMatch[1]) === tasks.length)) {
    const open = [];
    const dropped = [];
    let completed = 0;
    tasks.forEach((t) => {
      const status = String(t.status || 'pending');
      const content = String(t.content || '').trim();
      if (status === 'completed') completed++;
      else if (status === 'dropped') dropped.push({ text: content, note: String(t.drop_reason || '').trim() });
      else open.push({ text: content, id: String(t.id || '').trim(), status });
    });
    return { total: tasks.length, completed, open, dropped };
  }
  return parseLedgerText(text);
}

function parseLedgerText(text) {
  const head = text.match(/^台账核对[：:]\s*共\s*(\d+)\s*项[，,]\s*完成\s*(\d+)\s*项?/);
  if (!head) return null;
  let rest = text.slice(head[0].length);
  let dropped = [];
  const drop = rest.match(/[，,]\s*放弃\s*(\d+)\s*项(?:[：:]\s*([\s\S]*))?$/);
  if (drop) {
    dropped = splitLedgerItems(drop[2] || '').map((s) => {
      const p = splitLedgerNote(s);
      return { text: p.text, note: p.note };
    });
    rest = rest.slice(0, drop.index);
  }
  let open = [];
  const openMatch = rest.match(/^[，,]\s*未完成\s*(\d+)\s*项(?:[：:]\s*([\s\S]*))?$/);
  if (openMatch) {
    open = splitOpenLedgerItems(openMatch[2] || '').map((s) => {
      const p = splitLedgerNote(s);
      return /^t_[A-Za-z0-9]+$/.test(p.note)
        ? { text: p.text, id: p.note, status: 'pending' }
        : { text: s, id: '', status: 'pending' };
    });
  }
  return { total: Number(head[1]), completed: Number(head[2]), open, dropped };
}

/* 台账行用「；」拼接，但任务描述自身也可能带「；」。
 * 每个未完成项都以「（t_xxx）」结尾，因此按这个标记收口，而不是见分号就切。 */
function splitOpenLedgerItems(s) {
  const parts = splitLedgerItems(s);
  if (!parts.some((p) => /[（(]t_[A-Za-z0-9]+[)）]\s*$/.test(p))) return parts;
  const out = [];
  let buf = '';
  parts.forEach((part) => {
    buf = buf ? buf + '；' + part : part;
    if (/[（(]t_[A-Za-z0-9]+[)）]\s*$/.test(buf)) {
      out.push(buf);
      buf = '';
    }
  });
  if (buf) out.push(buf);
  return out;
}

function splitLedgerItems(s) {
  return String(s || '').split(/[；;]\s*/).map((x) => x.trim()).filter(Boolean);
}

function splitLedgerNote(s) {
  const m = String(s).match(/^(.*?)\s*[（(]([^（）()]*)[)）]\s*$/);
  return m ? { text: m[1].trim(), note: m[2].trim() } : { text: String(s).trim(), note: '' };
}

function renderLedgerBlock(model) {
  const box = el('div', 'ledger-summary');
  box.dataset.copyText = ledgerCopyText(model);
  const stats = el('div', 'ledger-stats');
  stats.appendChild(ledgerChip('total', model.total, '任务'));
  stats.appendChild(ledgerChip('ok', model.completed, '完成'));
  stats.appendChild(ledgerChip('open', model.open.length, '未完成'));
  if (model.dropped.length) stats.appendChild(ledgerChip('dropped', model.dropped.length, '放弃'));
  box.appendChild(stats);
  if (model.open.length) box.appendChild(ledgerGroup('未完成', model.open, 'open'));
  if (model.dropped.length) box.appendChild(ledgerGroup('已放弃', model.dropped, 'dropped'));
  if (!model.open.length && !model.dropped.length) {
    box.appendChild(el('div', 'ledger-empty-ok', '全部任务已完成'));
  }
  return box;
}

function ledgerChip(kind, num, label) {
  const chip = el('span', 'ledger-chip ' + kind);
  chip.appendChild(el('b', '', String(num)));
  chip.appendChild(el('span', 'ledger-chip-label', label));
  return chip;
}

function ledgerGroup(title, items, kind) {
  const group = el('div', 'ledger-group ' + kind);
  const head = el('div', 'ledger-group-head');
  head.appendChild(el('span', 'ledger-group-title', title));
  head.appendChild(el('span', 'ledger-group-count', String(items.length)));
  group.appendChild(head);
  const list = el('ul', 'ledger-list');
  items.forEach((item) => {
    const li = el('li', 'ledger-item');
    li.dataset.status = item.status || 'pending';
    li.appendChild(el('span', 'ledger-dot'));
    li.appendChild(el('span', 'ledger-item-text', item.text || '（无描述）'));
    if (item.id) li.appendChild(el('span', 'ledger-item-id', item.id));
    if (item.note) li.appendChild(el('span', 'ledger-item-note', item.note));
    list.appendChild(li);
  });
  group.appendChild(list);
  return group;
}

function ledgerCopyText(model) {
  const lines = ['台账核对：共 ' + model.total + ' 项，完成 ' + model.completed
    + ' 项，未完成 ' + model.open.length + ' 项'];
  model.open.forEach((item) => {
    lines.push('- ' + (item.id ? '[' + item.id + '] ' : '') + item.text);
  });
  if (model.dropped.length) {
    lines.push('已放弃 ' + model.dropped.length + ' 项：');
    model.dropped.forEach((item) => {
      lines.push('- ' + item.text + (item.note ? '（' + item.note + '）' : ''));
    });
  }
  return lines.join('\n');
}

/* ── 工具卡片 ─────────────────────────────────────── */
function argSummary(name, args) {
  if (!args) return '';
  if (args.command) return String(args.command).slice(0, 80);
  if (args.pattern) return String(args.pattern);
  if (args.file_path || args.path) return String(args.file_path || args.path);
  if (args.url) return String(args.url);
  if (Array.isArray(args.todos)) return args.todos.length + ' 项';
  if (Array.isArray(args.operations)) {
    const first = args.operations[0];
    const hint = first && typeof first === 'object' ? (first.content || first.op) : first;
    return args.operations.length + ' 项' + (hint ? ' · ' + String(hint).slice(0, 40) : '');
  }
  if (args.action) return String(args.action);
  const k = Object.keys(args);
  if (!k.length) return '';
  const v = args[k[0]];
  /* 对象/数组直接 String() 会显示 [object Object]，按结构给出可读摘要。 */
  const text = Array.isArray(v) ? v.length + ' 项'
    : v && typeof v === 'object' ? Object.keys(v).length + ' 个字段' : String(v);
  return k[0] + '=' + text.slice(0, 60);
}
const FILE_TOOLS = new Set(['WriteFile', 'EditFile']);
const TOOL_LABELS = {
  WriteFile: '写入文件', EditFile: '编辑文件', Write: '写入文件', Edit: '编辑文件',
  ReadFile: '读取文件', Read: '读取文件', Bash: '终端命令', Shell: '终端命令',
  Glob: '搜索文件', Grep: '搜索内容', WebFetch: '抓取网页', WebSearch: '联网搜索',
  Task: '子任务', Browser: '浏览器', TodoWrite: '更新待办', TodoList: '更新待办'
};
function toolLabel(name) { return TOOL_LABELS[name] || name; }
function finalizeTurnSteps(turnRounds, status = 'ok') {
  const rounds = S.stepList.map((step) => step._round).filter(Boolean);
  const total = Math.max(1, Number(turnRounds) || 1, ...rounds);
  S.stepList.forEach((step) => {
    stampRoundSecs(step);
    step._step.textContent = '轮次 ' + step._round + '/' + total;
    updateAgentStep(step);
    step.open = false;
  });
  document.querySelectorAll('#stream .tool-card').forEach((card) => { card.open = false; });
  S.activeStep = null;
  S.activeRound = total;
  S.turnTotal = total;
  S.turnElapsedMs = S.turnStartedAt ? uiNow() - S.turnStartedAt : null;
  S.turnFinished = true;
  closeThinking();
  finishTimeline(status);
  updateTurnSummary();
  if (S.chg.open) renderChangesPanel();
}
function fileToolCard(p) {
  const step = ensureAgentStep(p.round);
  const path = String((p.args && (p.args.file_path || p.args.path)) || '(未知路径)');
  const item = el('div', 'change-item running');
  item.dataset.kind = 'file';
  const top = el('div', 'change-top');
  const link = el('button', 'file-path', path);
  link.title = '跳到文件预览：' + path;
  link.onclick = (ev) => { ev.stopPropagation(); jumpToPreview(path); };
  top.appendChild(link);
  const toolEl = el('span', 'change-tool', toolLabel(p.name));
  toolEl.title = p.name;
  top.appendChild(toolEl);
  const stat = el('span', 'change-file-stat hidden');
  stat.appendChild(el('span', 'add', '+0'));
  stat.appendChild(el('span', 'del', '−0'));
  top.appendChild(stat);
  const badge = el('span', 'badge', '运行中');
  top.appendChild(badge);
  const compare = el('button', 'ghost mini compare-btn', '对比');
  compare.disabled = true;
  compare.title = '工具完成后可查看修改前后内容';
  compare.onclick = (ev) => { ev.stopPropagation(); openFileDiff(path, item._change); };
  top.appendChild(compare);
  item.appendChild(top);
  const detail = el('div', 'change-detail hidden');
  item.appendChild(detail);
  item._step = step; item._badge = badge; item._compare = compare; item._stat = stat;
  item._detail = detail; item._path = path; item._args = p.args || {}; item._tool = p.name;
  step._list.appendChild(item);
  updateAgentStep(step);
  S.cards[p.tool_use_id] = item;
  return item;
}
function updateFileToolResult(item, p) {
  item.className = 'change-item ' + (p.ok ? 'ok' : 'fail');
  item._badge.textContent = (p.ok ? '成功' : '失败') + ' · ' + p.duration_ms + 'ms';
  item._badge.className = 'badge ' + (p.ok ? 'ok' : 'fail');
  let change = p.change || null;
  if (!change && p.ok && item._tool === 'EditFile' && item._args.old_string !== undefined) {
    change = { path: item._path, kind: 'modified', before: String(item._args.old_string),
      after: String(item._args.new_string || ''), snippet: true };
  }
  if (!change && p.ok && item._tool === 'WriteFile' && item._args.content !== undefined) {
    change = { path: item._path, kind: 'created', before: '', after: String(item._args.content) };
  }
  if (change) {
    item._change = Object.assign({}, change, { tool: item._tool, ok: p.ok });
    S.changes[item._path] = item._change;
    item._compare.disabled = false;
    item._compare.title = change.before == null ? '查看文件内容' : '查看修改前后对比';
    if (change.before != null && change.after != null) {
      const stat = changeStats(change.before, change.after);
      item._stat.classList.remove('hidden');
      item._stat.querySelector('.add').textContent = '+' + stat.added;
      item._stat.querySelector('.del').textContent = '−' + stat.removed;
    }
    if (p.ok) {
      const preview = inlineChangePreview(change);
      if (preview) item._detail.appendChild(preview);
    }
  }
  if (p.text) item._detail.appendChild(el('pre', 'result', p.text));
  const raw = el('details', 'raw-details');
  raw.appendChild(el('summary', null, '调用参数'));
  raw.appendChild(el('pre', null, JSON.stringify(item._args, null, 2)));
  item._detail.appendChild(raw);
  updateAgentStep(item._step);
  if (S.chg.open) renderChangesPanel();
}
function toolCard(p) {
  if (FILE_TOOLS.has(p.name)) return fileToolCard(p);
  closeThinking();
  closeCompletedSteps();
  const number = Math.max(1, Number(p.round) || 1);
  S.activeRound = number;
  S.hasTools = true;
  const c = el('details', 'card tool-card running');
  c.open = true;
  c._round = number;
  c.dataset.tool = p.name;
  const head = el('summary', 'head');
  const nameEl = el('span', 'name', toolLabel(p.name));
  nameEl.title = p.name;
  head.appendChild(nameEl);
  const sum = argSummary(p.name, p.args);
  const filePath = p.args && !p.args.command && (p.args.file_path || p.args.path);
  if (filePath) {
    const link = el('span', 'argsum link', sum);
    link.title = '跳到文件预览：' + filePath;
    link.tabIndex = 0;
    link.setAttribute('role', 'button');
    const jump = (ev) => { ev.stopPropagation(); ev.preventDefault(); jumpToPreview(String(filePath)); };
    link.onclick = jump;
    link.onkeydown = (ev) => { if (ev.key === 'Enter' || ev.key === ' ') jump(ev); };
    head.appendChild(link);
  } else {
    head.appendChild(el('span', 'argsum', sum));
  }
  head.appendChild(el('span', 'badge', '运行中'));
  c.appendChild(head);
  const bodyWrap = el('div', 'cardbody');
  if ((p.name === 'Edit' || p.name === 'Write') && p.args &&
      (p.args.old_string !== undefined || p.args.new_string !== undefined)) {
    const d = el('div', 'diffwrap');
    d.innerHTML = MD.diff(p.args.old_string, p.args.new_string !== undefined ? p.args.new_string : p.args.content);
    bodyWrap.appendChild(d);
  }
  bodyWrap.appendChild(el('pre', 'args', JSON.stringify(p.args, null, 2)));
  c.appendChild(bodyWrap);
  timelineAppend(c);
  S.cards[p.tool_use_id] = c;
  S.turnTools.add(c);
  updateTurnSummary();
  return c;
}
function eventCard(kind, tone, title, glyph, badge, target = null) {
  const c = el('div', 'card event-card event-' + kind + ' tone-' + tone);
  const head = el('div', 'event-head');
  const mark = el('span', 'event-glyph', glyph);
  mark.setAttribute('aria-hidden', 'true');
  head.append(mark, el('span', 'event-title', title));
  const badgeEl = badge ? el('span', 'event-badge', badge) : null;
  if (badgeEl) head.appendChild(badgeEl);
  c.appendChild(head);
  const body = el('div', 'event-body');
  c.appendChild(body);
  if (target) {
    target.appendChild(c);
    refreshTimelineCount();
    scrollStick();
  } else {
    push(c);
  }
  return { card: c, head, body, badge: badgeEl };
}
function eventMeta(head, text) {
  head.insertBefore(el('span', 'event-meta', text), head.querySelector('.event-badge'));
}
function eventMetric(label, value) {
  const stat = el('span', 'event-stat');
  stat.appendChild(el('span', 'event-stat-label', label));
  stat.appendChild(el('strong', null, value));
  return stat;
}
function eventMetrics(items) {
  const row = el('div', 'event-metrics');
  items.forEach(([label, value]) => row.appendChild(eventMetric(label, value)));
  return row;
}
function eventDetails(label, text, open = false) {
  const d = el('details', 'event-details');
  if (open) d.open = true;
  d.appendChild(el('summary', null, label));
  d.appendChild(el('pre', null, text));
  return d;
}
function fmtEventNumber(value) {
  return Number(value || 0).toLocaleString('en-US');
}
/* 压缩事件只占一行：token 数字用 k/M 短格式，摘要与告警按需展开。 */
function fmtTok(value) {
  const n = Number(value || 0);
  if (n >= 1000000) return (Math.round(n / 100000) / 10) + 'M';
  if (n >= 1000) return (Math.round(n / 100) / 10) + 'k';
  return String(n);
}
function compactLine(tone, glyph, text) {
  const box = el('div', 'compact-line tone-' + tone);
  const main = el('div', 'compact-main');
  main.appendChild(el('span', 'compact-glyph', glyph));
  main.appendChild(el('span', 'compact-text', text));
  box.appendChild(main);
  push(box);
  return box;
}
function compactDetails(label, text) {
  const d = el('details', 'compact-details');
  d.appendChild(el('summary', null, label));
  d.appendChild(el('pre', null, text));
  return d;
}
/* compressed 事件与 /compact 命令的 data 结构一致，共用同一行文案。
 * 连续压缩（回放或长任务常见一口气十几次）合并为一行，避免把消息流冲散。 */
function compactOutcomeLine(p) {
  const before = Number(p.before_tokens || 0), after = Number(p.after_tokens || 0);
  const warningOnly = !p.kind;
  const kind = ({ evict: '降级', summary: '摘要' })[p.kind] || p.kind || '告警';
  const warn = warningOnly || after > before;
  const last = stream.lastElementChild;
  let a = S.compactAgg;
  if (!a || a.el !== last || !a.el.isConnected) {
    const box = compactLine('info', '↓', '');
    a = S.compactAgg = {
      el: box,
      glyph: box.querySelector('.compact-glyph'),
      text: box.querySelector('.compact-text'),
      count: 0, saved: 0, kinds: new Set(), warn: false, details: null,
    };
  }
  a.count += 1;
  a.saved += Math.max(0, before - after);
  a.warn = a.warn || warn;
  if (!warningOnly) a.kinds.add(kind);
  a.glyph.textContent = a.warn ? '!' : '↓';
  a.el.className = 'compact-line tone-' + (a.warn ? 'warn' : 'info');
  if (a.count === 1) {
    a.text.textContent = warningOnly
      ? '上下文压缩告警 · ' + fmtTok(before) + ' → ' + fmtTok(after) + ' tokens'
      : '上下文压缩 · ' + kind + ' · ' + fmtTok(before) + ' → ' + fmtTok(after) + ' tokens（'
        + (after <= before ? '节省 ' + fmtTok(before - after) : '增加 ' + fmtTok(after - before)) + '）'
        + (p.merged_previous_summary ? ' · 已合并历史摘要' : '');
  } else {
    const kinds = [...a.kinds].join('/');
    a.text.textContent = '上下文压缩 ×' + a.count + (kinds ? ' · ' + kinds : '') + ' · 累计节省 '
      + fmtTok(a.saved) + ' tokens · 最新 ' + fmtTok(before) + ' → ' + fmtTok(after);
  }
  if (p.summary) {
    if (a.details) a.details.remove();
    a.details = compactDetails('查看压缩摘要', p.summary);
    a.el.appendChild(a.details);
  }
  if (p.warnings && p.warnings.length) a.el.appendChild(el('div', 'event-warning', p.warnings.join('\n')));
  return a.el;
}
/* ── 行级 diff：唯一口径 ───────────────────────────
   清单行数、详情头部计数、变更高亮都从 diffRows 出，与原生 DiffViewer 同算法：
   先剥公共前后缀，再对中段做 LCS（跨多 hunk 的前后缀跨度会把未改动的整段算成增删）。 */
const DIFF_CACHE_MAX = 24;
const diffCache = new Map();
function diffTextLines(value) {
  const text = String(value == null ? '' : value).replace(/\r\n/g, '\n');
  if (!text) return [];
  const lines = text.split('\n');
  if (lines.length && lines[lines.length - 1] === '') lines.pop();
  return lines;
}
function hashText(s) {
  let h = 2166136261 >>> 0;
  for (let i = 0; i < s.length; i++) { h ^= s.charCodeAt(i); h = Math.imul(h, 16777619) >>> 0; }
  return h.toString(36);
}
function diffRows(before, after) {
  const sa = String(before == null ? '' : before).replace(/\r\n/g, '\n');
  const sb = String(after == null ? '' : after).replace(/\r\n/g, '\n');
  const key = sa.length + ':' + hashText(sa) + ':' + sb.length + ':' + hashText(sb);
  const hit = diffCache.get(key);
  if (hit) return hit;
  // 空正文是 0 行：split 会得到 ['']，新建/删除文件就会被算出一条幻觉增删
  const xs = sa === '' ? [] : sa.split('\n');
  const ys = sb === '' ? [] : sb.split('\n');
  const rows = diffRowList(xs, ys);
  if (diffCache.size >= DIFF_CACHE_MAX) diffCache.delete(diffCache.keys().next().value);
  diffCache.set(key, rows);
  return rows;
}
function diffRowList(xs, ys) {
  let head = 0;
  while (head < xs.length && head < ys.length && xs[head] === ys[head]) head++;
  let tail = 0;
  while (tail < xs.length - head && tail < ys.length - head &&
         xs[xs.length - 1 - tail] === ys[ys.length - 1 - tail]) tail++;
  const out = [];
  for (let i = 0; i < head; i++) out.push({ m: ' ', t: xs[i] });
  out.push(...diffLcs(xs.slice(head, xs.length - tail), ys.slice(head, ys.length - tail)));
  for (let i = xs.length - tail; i < xs.length; i++) out.push({ m: ' ', t: xs[i] });
  return out;
}
function diffLcs(xs, ys) {
  if (!xs.length) return ys.map((t) => ({ m: '+', t: t }));
  if (!ys.length) return xs.map((t) => ({ m: '-', t: t }));
  if (xs.length * ys.length > 1000000) {
    // 与原生一致：超过 1M 格不再逐行对齐，整块对照避免卡 UI
    return [{ m: '-', t: '（改动过大，显示原文）' }].concat(xs.map((t) => ({ m: '-', t: t })),
      [{ m: '+', t: '（新内容）' }], ys.map((t) => ({ m: '+', t: t })));
  }
  const w = ys.length + 1;
  const dp = new Int32Array((xs.length + 1) * w);
  for (let i = xs.length - 1; i >= 0; i--) {
    for (let j = ys.length - 1; j >= 0; j--) {
      dp[i * w + j] = xs[i] === ys[j]
        ? dp[(i + 1) * w + j + 1] + 1
        : Math.max(dp[(i + 1) * w + j], dp[i * w + j + 1]);
    }
  }
  const out = [];
  let i = 0, j = 0;
  while (i < xs.length && j < ys.length) {
    if (xs[i] === ys[j]) { out.push({ m: ' ', t: xs[i] }); i++; j++; }
    else if (dp[(i + 1) * w + j] >= dp[i * w + j + 1]) { out.push({ m: '-', t: xs[i] }); i++; }
    else { out.push({ m: '+', t: ys[j] }); j++; }
  }
  while (i < xs.length) out.push({ m: '-', t: xs[i++] });
  while (j < ys.length) out.push({ m: '+', t: ys[j++] });
  return out;
}
function statsOfRows(rows) {
  let added = 0, removed = 0;
  for (const r of rows) {
    if (r.m === '+') added++;
    else if (r.m === '-') removed++;
  }
  return { added: added, removed: removed };
}
function changeStats(before, after) {
  if (before == null || after == null) return { added: 0, removed: 0 };
  return statsOfRows(diffRows(before, after));
}
/* diff 行补左右行号，并按上下文窗口切出 hunk 区间（多段改动分别展示） */
function numberRows(rows, ctx) {
  let ln = 0, rn = 0;
  const num = rows.map((r) => {
    if (r.m === '-') { ln++; return { m: r.m, t: r.t, ln: ln, rn: 0 }; }
    if (r.m === '+') { rn++; return { m: r.m, t: r.t, ln: 0, rn: rn }; }
    ln++; rn++;
    return { m: r.m, t: r.t, ln: ln, rn: rn };
  });
  const hunks = [];
  for (let i = 0; i < num.length; i++) {
    if (num[i].m === ' ') continue;
    const s = Math.max(0, i - ctx), e = Math.min(num.length - 1, i + ctx);
    const last = hunks[hunks.length - 1];
    if (last && s <= last.e + 1) last.e = Math.max(last.e, e);
    else hunks.push({ s: s, e: e });
  }
  return { num: num, hunks: hunks };
}
function hunkSegments(num, hunks, side) {
  const segs = [];
  hunks.forEach((h) => {
    const seg = [];
    for (let i = h.s; i <= h.e; i++) {
      const r = num[i];
      if (side === 'left' && r.m === '+') continue;
      if (side === 'right' && r.m === '-') continue;
      seg.push({ no: side === 'left' ? r.ln : r.rn, text: r.t,
        changed: side === 'left' ? r.m === '-' : r.m === '+' });
    }
    if (seg.length) segs.push(seg);
  });
  return segs;
}
function fullSegments(num, side, cap) {
  const seg = [];
  for (const r of num) {
    if (side === 'left' && r.m === '+') continue;
    if (side === 'right' && r.m === '-') continue;
    seg.push({ no: side === 'left' ? r.ln : r.rn, text: r.t,
      changed: side === 'left' ? r.m === '-' : r.m === '+' });
    if (seg.length >= cap) break;
  }
  return segsNonEmpty([seg]);
}
function segsNonEmpty(segs) { return segs.filter((s) => s.length); }
function inlineChangePreview(change) {
  if (change.before == null || change.after == null) return null;
  const rows = diffRows(change.before, change.after);
  const { num } = numberRows(rows, 0);
  const changed = num.filter((r) => r.m !== ' ');
  if (!changed.length) return null;
  const box = el('div', 'change-preview');
  const limit = 80;
  changed.slice(0, limit).forEach((r) => {
    const row = el('div', 'inline-diff ' + (r.m === '+' ? 'add' : 'del'));
    row.appendChild(el('span', 'inline-diff-no', r.m === '-' ? r.ln : r.rn));
    row.appendChild(el('code', null, (r.m === '+' ? '+ ' : '− ') + (r.t || ' ')));
    box.appendChild(row);
  });
  if (changed.length > limit) {
    box.appendChild(el('div', 'change-preview-more', '仅展示前 ' + limit + ' 行，点击「对比」查看完整修改。'));
  }
  return box;
}
/* 双栏 diff：整份模式全量高亮真实改动行；仅变更模式按 hunk 分段，段间用 ⋯ 断点 */
function diffPaneSegs(title, segs, mode) {
  const pane = el('section', 'diff-pane ' + mode);
  const head = el('div', 'diff-pane-head');
  head.appendChild(el('span', null, title));
  head.appendChild(el('span', 'diff-lang', segs.reduce((n, s) => n + s.length, 0) + ' 行'));
  pane.appendChild(head);
  const body = el('div', 'diff-lines');
  segs.forEach((seg, i) => {
    if (i > 0) body.appendChild(el('div', 'diff-gap', '⋯'));
    seg.forEach((line) => {
      const row = el('div', 'diff-line' + (line.changed ? ' changed ' + mode : ''));
      row.appendChild(el('span', 'diff-no', line.no));
      row.appendChild(el('span', 'diff-code', line.text || ' '));
      body.appendChild(row);
    });
  });
  pane.appendChild(body);
  return pane;
}
/* 对比渲染的唯一入口：弹窗与改动面板共用，计数与高亮出自同一份 diffRows */
function paintDiff(meta, body, change, mode, fullHint) {
  const before = change.before;
  const after = change.after;
  if (before == null || after == null) {
    meta.appendChild(el('span', 'diff-warning', change.before_truncated || change.after_truncated
      ? '文件超过 1MB，无法展示完整对比。' : '缺少修改前内容，仅能查看当前文件。'));
    return false;
  }
  const rows = diffRows(before, after);
  const stat = statsOfRows(rows);
  meta.appendChild(el('span', 'diff-stat del', '−' + stat.removed));
  meta.appendChild(el('span', 'diff-stat add', '+' + stat.added));
  meta.appendChild(el('span', 'diff-note', change.snippet ? '编辑片段对比'
    : change.kind === 'created' ? '新建文件' : '修改前后对比'));
  const { num, hunks } = numberRows(rows, CHG_CONTEXT);
  if (mode === 'full') {
    const leftTotal = num.filter((r) => r.m !== '+').length;
    const rightTotal = num.filter((r) => r.m !== '-').length;
    if (leftTotal > CHG_LINE_CAP || rightTotal > CHG_LINE_CAP) {
      meta.appendChild(el('span', 'diff-warning', '已显示前 ' + CHG_LINE_CAP + ' 行（修改前 '
        + leftTotal + ' / 修改后 ' + rightTotal + ' 行）' + (fullHint || '')));
    }
    body.appendChild(diffPaneSegs('修改前', fullSegments(num, 'left', CHG_LINE_CAP), 'del'));
    body.appendChild(diffPaneSegs('修改后', fullSegments(num, 'right', CHG_LINE_CAP), 'add'));
  } else {
    meta.appendChild(el('span', 'diff-note', '仅变更附近 ' + CHG_CONTEXT + ' 行上下文'));
    body.appendChild(diffPaneSegs('修改前', hunkSegments(num, hunks, 'left'), 'del'));
    body.appendChild(diffPaneSegs('修改后', hunkSegments(num, hunks, 'right'), 'add'));
  }
  return true;
}
function syncDiffMode() {
  [['diffModeFull', 'full'], ['diffModeDiff', 'diff']].forEach(([id, mode]) => {
    const on = S.fileDiff.mode === mode;
    $(id).classList.toggle('on', on);
    $(id).setAttribute('aria-pressed', String(on));
  });
}
function openFileDiff(path, record) {
  const rec = record || S.changes[path];
  if (!rec) return;
  S.fileDiff.path = path;
  S.fileDiff.record = rec;
  renderFileDiff();
  $('diffModal').classList.remove('hidden');
  $('diffClose').focus();
}
function renderFileDiff() {
  const { path, record: rec, mode } = S.fileDiff;
  if (!rec) return;
  const change = rec.change || rec;
  $('diffPath').textContent = path;
  $('diffPath').title = path;
  syncDiffMode();
  const meta = $('diffMeta'); meta.textContent = '';
  const body = $('diffBody'); body.textContent = '';
  if (!paintDiff(meta, body, change, mode, '')) {
    const preview = el('button', 'ghost mini', '打开当前文件预览');
    preview.onclick = () => { closeFileDiff(); jumpToPreview(path); };
    meta.appendChild(preview);
  }
}
function closeFileDiff() { $('diffModal').classList.add('hidden'); }
/* /compact、/model 预压缩走 command_result 收尾；轮次结束/出错也要清掉未收尾的压缩中卡片。 */
function clearCompacting() {
  if (S.compactingCard) { S.compactingCard.remove(); S.compactingCard = null; }
}

/* ── API / 顶栏 ───────────────────────────────────── */
async function api(path, opts) {
  const res = await fetch('/api' + path, Object.assign({ headers: { 'Content-Type': 'application/json' } }, opts));
  const txt = await res.text();
  let data = null;
  try { data = txt ? JSON.parse(txt) : null; } catch (e) { data = { message: txt }; }
  if (!res.ok) {
    const err = new Error((data && (data.code ? data.code + ': ' : '') + (data.message || res.statusText)) || res.statusText);
    err.data = data;
    throw err;
  }
  return data;
}
function setChip(id, text) { $(id).textContent = text; }
/* 内置 local-stub 仅作内部兜底，界面不展示系统默认模型名。 */
function modelDisplay(name) {
  if (!name || name === 'local-stub') return '未配置模型';
  const mo = (S.models || []).find((x) => x.name === name);
  return mo && mo.key_configured === false ? name + ' · 未配 Key' : name;
}
function fmtCompact(n) {
  const v = Number(n) || 0;
  if (v >= 1000000) return (v / 1000000).toFixed(1).replace(/\.0$/, '') + 'm';
  if (v >= 1000) return (v / 1000).toFixed(1).replace(/\.0$/, '') + 'k';
  return String(Math.round(v));
}

function paintBudget(b) {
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

function paintSnapshot(s) {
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

function paintSubAgent(p, doneSummary) {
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

function syncApprovals(ids) {
  S.pendingApprovals = new Set(ids || []);
  Object.keys(S.approvals).forEach((id) => {
    if (!S.pendingApprovals.has(id)) removeApproval(id);
  });
}

function renderQueue(items) {
  S.queue = items;
  const ids = new Set(items.map((item) => item.id));
  S.queueDrafts.forEach((_, id) => { if (!ids.has(id)) S.queueDrafts.delete(id); });
  if (!ids.has(S.queueEditing)) S.queueEditing = null;
  const box = $('messageQueue');
  box.replaceChildren();
  if (!items.length) {
    box.classList.add('hidden');
    $('queueHint').textContent = '';
    return;
  }
  const head = el('div', 'queue-head', '待发送');
  const count = el('span', 'queue-count', items.length + ' 条');
  head.appendChild(count);
  box.appendChild(head);
  items.forEach((item) => {
    const row = el('div', 'queue-item');
    row.dataset.id = item.id;
    const order = el('span', 'queue-order', String(item.position).padStart(2, '0'));
    if (item.internal) {
      // 子代理回执由宿主自动送达，正文是结构化 JSON，不提供编辑/插队
      const text = el('span', 'queue-text', clipReceipt(item.text));
      text.title = item.text;
      const status = el('span', 'queue-status high', '轮次边界自动送达');
      const actions = el('div', 'queue-actions');
      const remove = el('button', 'queue-remove', '移除');
      remove.type = 'button';
      remove.onclick = () => removeQueued(item.id, remove);
      actions.append(remove);
      row.append(order, text, status, actions);
      box.appendChild(row);
      return;
    }
    const text = el('span', 'queue-text', item.text);
    text.title = item.text;
    const status = el('span', 'queue-status' + (item.priority === 'HIGH' ? ' high' : ''),
      item.priority === 'HIGH' ? '轮次边界插入' : '当前轮结束后');
    const actions = el('div', 'queue-actions');
    const edit = el('button', 'queue-edit', '编辑');
    edit.type = 'button';
    edit.title = '编辑待发送消息';
    edit.setAttribute('aria-label', '编辑待发送消息：' + item.text);
    edit.onclick = () => beginQueueEdit(item, row);
    const remove = el('button', 'queue-remove', '移除');
    remove.type = 'button';
    remove.title = '从待发送队列移除';
    remove.setAttribute('aria-label', '移除待发送消息：' + item.text);
    remove.onclick = () => removeQueued(item.id, remove);
    if (item.priority === 'HIGH') {
      actions.append(edit, remove);
    } else {
      const promote = el('button', 'queue-promote', '插队');
      promote.type = 'button';
      promote.title = '在下一轮次边界提前执行';
      promote.setAttribute('aria-label', '插队提前执行：' + item.text);
      promote.onclick = () => promoteQueued(item.id, promote);
      actions.append(promote, edit, remove);
    }
    row.append(order, text, status, actions);
    box.appendChild(row);
    if (S.queueEditing === item.id) beginQueueEdit(item, row);
  });
  box.classList.remove('hidden');
  $('queueHint').textContent = items.length + ' 条待发送';
}

function beginQueueEdit(item, row) {
  if (S.queueEditing && S.queueEditing !== item.id) S.queueDrafts.delete(S.queueEditing);
  if (!S.queueDrafts.has(item.id)) S.queueDrafts.set(item.id, item.text);
  S.queueEditing = item.id;
  row.classList.add('editing');
  const editor = el('textarea', 'queue-editor');
  editor.value = S.queueDrafts.get(item.id);
  editor.rows = 2;
  editor.setAttribute('aria-label', '编辑待发送消息');
  row.querySelector('.queue-text').replaceWith(editor);
  const actions = row.querySelector('.queue-actions');
  const save = el('button', 'queue-save', '保存');
  save.type = 'button';
  const cancel = el('button', 'queue-cancel', '取消');
  cancel.type = 'button';
  actions.replaceChildren(save, cancel);
  editor.oninput = () => {
    S.queueDrafts.set(item.id, editor.value);
    save.disabled = !editor.value.trim();
  };
  editor.onkeydown = (event) => {
    if (event.key === 'Enter' && !event.shiftKey) {
      event.preventDefault();
      event.stopPropagation();
      save.click();
    } else if (event.key === 'Escape') {
      event.preventDefault();
      event.stopPropagation();
      cancel.click();
    }
  };
  save.onclick = () => saveQueueEdit(item.id, save);
  cancel.onclick = () => {
    S.queueDrafts.delete(item.id);
    S.queueEditing = null;
    renderQueue(S.queue);
  };
  requestAnimationFrame(() => {
    editor.focus();
    editor.setSelectionRange(editor.value.length, editor.value.length);
  });
}

async function saveQueueEdit(queueId, button) {
  if (!S.id || !queueId) return;
  const text = S.queueDrafts.get(queueId);
  if (!text || !text.trim()) return;
  button.disabled = true;
  try {
    const result = await api('/sessions/' + S.id + '/queue/' + encodeURIComponent(queueId),
      { method: 'PATCH', body: JSON.stringify({ text }) });
    S.queueDrafts.delete(queueId);
    S.queueEditing = null;
    if (!result.updated) row('warn', '消息已出队', '该消息已开始执行或已被移除，编辑未生效。');
    renderQueue(result.queued_messages || S.queue);
  } catch (e) {
    button.disabled = false;
    row('error', '编辑失败', e.message);
  }
}

async function promoteQueued(queueId, button) {
  if (!S.id || !queueId) return;
  button.disabled = true;
  try {
    const result = await api('/sessions/' + S.id + '/queue/' + encodeURIComponent(queueId) + '/promote',
      { method: 'POST' });
    if (!result.promoted) row('warn', '消息已出队', '该消息已开始执行或已被移除，插队未生效。');
    renderQueue(result.queued_messages || S.queue);
  } catch (e) {
    button.disabled = false;
    row('error', '插队失败', e.message);
  }
}

async function removeQueued(queueId, button) {
  if (!S.id || !queueId) return;
  button.disabled = true;
  try {
    await api('/sessions/' + S.id + '/queue/' + encodeURIComponent(queueId), { method: 'DELETE' });
  } catch (e) {
    button.disabled = false;
    row('error', '移除失败', e.message);
  }
}

/* 后台会话完成/待审批的页面内提醒：轮询到状态跃迁才提示，点击跳到该会话。 */
function notifySession(title, text, sessId) {
  let wrap = document.getElementById('toasts');
  if (!wrap) {
    wrap = el('div');
    wrap.id = 'toasts';
    wrap.className = 'toast-wrap';
    document.body.appendChild(wrap);
  }
  const t = el('div', 'toast');
  t.appendChild(el('div', 't-title', title));
  t.appendChild(el('div', 't-body', text));
  t.onclick = () => {
    t.remove();
    if (sessId && S.sessData.live.some((s) => s.session_id === sessId)) switchLive(sessId);
    else if (sessId) openPersisted(sessId);
  };
  wrap.appendChild(t);
  setTimeout(() => t.remove(), 8000);
}

function paintState(state) {
  const n = $('state');
  const waiting = state === 'WAITING_LOCK';
  n.textContent = waiting ? '等待写锁' : state;
  n.className = 'chip ' + (state === 'RUNNING' ? 'state-running'
    : state === 'AWAITING_APPROVAL' || waiting ? 'state-awaiting' : 'state-idle');
  S.busy = state === 'RUNNING' || state === 'AWAITING_APPROVAL' || waiting;
  $('btnSend').textContent = S.busy ? '排队' : '发送';
  if (!S.busy && S.think) closeThinking();
}

async function refresh() {
  if (!S.id) return;
  try { paintSnapshot(await api('/sessions/' + S.id)); } catch (e) { /* 快照失败不影响事件流 */ }
}

function connect() {
  if (sseRetryTimer) { clearTimeout(sseRetryTimer); sseRetryTimer = 0; }
  if (S.es) S.es.close();
  const url = '/api/sessions/' + S.id + '/events' + (S.lastEventId ? '?last_event_id=' + S.lastEventId : '');
  const es = new EventSource(url);
  S.es = es;
  es.onopen = () => { sseAttempt = 0; clearSsePaused(); };
  es.onerror = () => {
    if (S.es !== es) return;
    // 关掉 EventSource 的自动重连（它不更新 URL），按最新 S.lastEventId 自己连：
    // 服务端只补发真缺口，不会把本次打开以来的事件再发一遍造成时间线重复。
    es.close();
    S.es = null;
    const sid = S.id;
    if (!sid) return;
    // EventSource 拿不到 HTTP 状态码：主动探测会话是否还在后端内存。
    // 后端重启/归档后 /events 恒 400，盲重试只是空转；此时停下并提示点击加载。
    fetch('/api/sessions/' + encodeURIComponent(sid), { cache: 'no-store' })
      .then((r) => {
        if (S.id !== sid || S.es) return;
        if (r.status === 400 || r.status === 404) { showSsePaused(sid); return; }
        scheduleSseReconnect(sid);
      })
      .catch(() => { if (S.id === sid && !S.es) scheduleSseReconnect(sid); });
  };
  // 后端明确回 session_gone（会话已不在内存）时立即提示，不等连接错误
  es.addEventListener('session_gone', () => showSsePaused(S.id));
  const names = ['hello', 'replay_notice', 'session_start', 'phase', 'queue_changed', 'user_message', 'token', 'thinking',
    'message', 'budget', 'compacting', 'compressed', 'workspace_lock', 'tool_call', 'tool_result', 'permission_ask', 'permission_result',
    'question_ask', 'question_result',
    'error', 'result', 'command_result', 'subagent_start', 'subagent_progress', 'subagent_done',
    'failure_hint', 'spec_card', 'verify_run', 'verify_nudge', 'pollution', 'citation_warning',
    'todos', 'tasks', 'plan_approved', 'checkpoint_reverted', 'worktree'];
  names.forEach((n) => es.addEventListener(n, (ev) => {
    // 只记"f<轨迹序号>"型 id：跨后端重启稳定；实时帧的环形序号交给 EventSource 自己重连用，
    // 不拿来当续传点（后端重启后序号失效，会造成整段回放闪屏）
    if (ev.lastEventId && ev.lastEventId[0] === 'f') S.lastEventId = ev.lastEventId;
    let p = {};
    const tParse = __PROBE ? performance.now() : 0;
    try { p = JSON.parse(ev.data); } catch (e) { p = { raw: ev.data }; }
    // 实时帧带轨迹序号 _seq：把续传点钉成 f<seq>（缓存下次打开只补尾段）。渲染用不到，取完剔掉
    if (p && p._seq) { S.lastFileSeq = p._seq; S.lastEventId = 'f' + p._seq; delete p._seq; }
    // 缓存重放中：尾段帧先压住，重放结束后按序补渲，避免与历史行交错
    if (cacheHold) { cacheHold.push([n, p]); return; }
    if (__PROBE) {
      const st = window.__stats;
      const t1 = performance.now();
      st.parse += t1 - tParse;
      st.byEvent.__parse = (st.byEvent.__parse || 0) + (t1 - tParse);
      if (!st.firstEventAt) st.firstEventAt = Math.round(t1);
      /* 轨迹补发的事件带落盘 ts：耗时按事件时间还原；实时事件无 ts，用墙钟。 */
      S.replayClock = p && p.replayed && p.ts ? Date.parse(p.ts) : null;
      markReplay(p);
      const t2 = performance.now();
      try { handle(n, p); cacheRecord(n, p); } finally {
        const t3 = performance.now();
        st.handle += t3 - t2;
        st.byEvent[n] = (st.byEvent[n] || 0) + (t3 - t2);
        st.cnt[n] = (st.cnt[n] || 0) + 1;
        st.n++;
        if (p.replayed) st.lastReplayAt = Math.round(t3);
        else if (st.lastReplayAt) st.liveAfter++;
      }
      return;
    }
    /* 轨迹补发的事件带落盘 ts：耗时按事件时间还原；实时事件无 ts，用墙钟。 */
    S.replayClock = p && p.replayed && p.ts ? Date.parse(p.ts) : null;
    markReplay(p);
    handle(n, p);
    cacheRecord(n, p);
  }));
}

function scheduleSseReconnect(sid) {
  sseAttempt += 1;
  const delay = Math.min(20000, 1000 * Math.pow(2, Math.min(sseAttempt - 1, 4)));
  sseRetryTimer = setTimeout(() => {
    sseRetryTimer = 0;
    if (S.id === sid) connect();
  }, delay);
}

/* 会话已不在后端内存（重启/归档）：常驻提示，点击重新加载；加载成功后 onopen 自动撤掉 */
function showSsePaused(sid) {
  if (ssePausedToast && document.body.contains(ssePausedToast) && ssePausedSid === sid) return;
  if (ssePausedToast) ssePausedToast.remove();
  let wrap = document.getElementById('toasts');
  if (!wrap) {
    wrap = el('div');
    wrap.id = 'toasts';
    wrap.className = 'toast-wrap';
    document.body.appendChild(wrap);
  }
  const t = el('div', 'toast');
  t.appendChild(el('div', 't-title', '事件流已断开'));
  t.appendChild(el('div', 't-body', '会话已暂停（后端可能重启过），点击此提示重新加载。'));
  t.onclick = () => {
    t.remove();
    ssePausedToast = null;
    ssePausedSid = '';
    if (S.sessData.live.some((s) => s.session_id === sid)) switchLive(sid);
    else openPersisted(sid);
  };
  wrap.appendChild(t);
  ssePausedToast = t;
  ssePausedSid = sid;
  sseAttempt = 0;
}

function clearSsePaused() {
  if (ssePausedToast) ssePausedToast.remove();
  ssePausedToast = null;
  ssePausedSid = '';
}

function scheduleRender(live) {
  if (live.raf) return;
  live.raf = requestAnimationFrame(() => {
    live.raf = 0;
    mdBody(live.body, live.raw);
    scrollStick();
  });
}

function scheduleThinkRender(t) {
  if (t.raf) return;
  t.raf = requestAnimationFrame(() => {
    t.raf = 0;
    t.pre.textContent = t.raw;
    t.snippet = thinkSnippet(t.raw);
    scrollStick();
  });
}

function flushThink(t) {
  if (t.raf) { cancelAnimationFrame(t.raf); t.raf = 0; }
  t.pre.textContent = t.raw;
  t.snippet = thinkSnippet(t.raw);
}

function continueCurrentTurn(go) {
  if (S.busy || go.disabled) return;
  go.disabled = true;
  input.value = '继续当前会话，保留已有上下文，从上次收敛交代的遗留项接着做';
  send();
}
function ensureContinueAction() {
  if (S.busy || S.continueBtn) return;
  const body = row('warn', '本轮已达上限', '可在当前会话继续；历史、工作区和任务进度都会保留，工具将自动恢复。');
  const go = el('button', 'ghost mini loop-continue', '继续当前会话（恢复工具）');
  go.title = '开启新一轮并恢复工具，不新建会话';
  go.onclick = () => continueCurrentTurn(go);
  S.continueBtn = go;
  body.parentElement.appendChild(go);
  input.placeholder = '本轮已达上限，点「继续当前会话」或直接发送消息；无需新建会话';
}

function handle(name, p) {
  switch (name) {
    case 'hello':
      syncApprovals(p.pending_approvals || []);
      syncQuestions(p.pending_questions || []);
      break;
    case 'replay_notice':
      if (p.tail) break; // 按本地快照续发的尾段：静默衔接，不插提示行
      if (cacheState.painted) {
        // 服务端整段重放（缓存事件 id 已失效）：作废本地缓存，清屏按服务端重建
        cacheDrop(S.id);
        resetCacheState(); // 先丢内存态，避免 resetStream 的 flush 把失效缓存写回去
        resetStream();
      } else if (S.lastEventId) row('warn', '重连补发', p.note);
      break;
    case 'session_start':
      setChip('sid', p.session_id);
      S.workspace = p.workspace;
      paintExplorerRoot();
      relocateExplorer();
      row('system', '会话', p.session_id + ' · ' + p.workspace + ' · ' + p.mode + ' · ' + modelDisplay(p.model));
      refresh();
      break;
    case 'phase': paintState(p.state); break;
    case 'queue_changed': renderQueue(p.queued_messages || []); break;
    case 'user_message':
      // steered = 同一轮内的高优先级插话，不开启新轮，不能重置「本轮任务」窗口
      if (p.queued || p.steered) break;
      hideWelcome();
      resetStepTracking();
      /* 新一轮开始：上一轮的任务不再算「本轮任务」，等本轮 TaskUpdate 事件重新带回。 */
      S.tasks = [];
      S.turnStartRound = null;
      S.turnStartedAt = uiNow();
      if (p.internal) {
        // 子代理回执是系统注入的续跑输入，不伪装成用户发言
        row('system', '子代理回执', clipReceipt(p.text));
        break;
      }
      const userBody = rowWithImages('user', '你', p.text, p.images);
      S.lastUserBody = userBody;
      S.lastUserText = p.text;
      break;
    case 'token': {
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
      break;
    }
    case 'thinking': {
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
      break;
    }
    case 'message':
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
      break;
    case 'model_switch': {
      const to = String(p.to || p.next || '');
      const failed = p.failed ? String(p.failed) : '';
      const from = failed || (p.from && p.from !== 'null' ? String(p.from) : '');
      const why = String(p.note || p.reason || '');
      compactLine(failed ? 'warn' : 'info', failed ? '⚠' : '⇄',
        (failed ? failed + ' 调用失败 → ' : (from ? from + ' → ' : '本轮起用 ')) + to
        + (why ? '：' + why : ''));
      if (S.pendingModel === 'auto' && to) $('modelLabel').textContent = 'auto · ' + modelDisplay(to);
      break;
    }
    case 'budget': paintBudget(p); break;
    case 'compacting': {
      clearCompacting();
      const trigger = ({ evict: '降级', summary: '摘要', manual: '手动' })[p.trigger] || p.trigger || '自动';
      S.compactingCard = compactLine('running', '↔',
        '上下文压缩中 · ' + trigger + ' · 压缩前 ' + fmtTok(p.before_tokens) + ' tokens');
      break;
    }
    case 'compressed': {
      clearCompacting();
      compactOutcomeLine(p);
      if (p.breakdown) paintBudget(p.breakdown);
      break;
    }
    case 'workspace_lock': {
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
      break;
    }
    case 'tool_call':
      /* 提问本身已有对话内选择卡，不再另起一张工具卡 */
      if (p.name === 'AskUserQuestion') { S.askToolIds.add(p.tool_use_id); break; }
      toolCard(p); if (S.chg.open) renderChangesPanel(); break;
    case 'tool_result': {
      if (p.tool_use_id && S.askToolIds.has(p.tool_use_id)) { S.askToolIds.delete(p.tool_use_id); break; }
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
      break;
    }
    case 'permission_ask':
      if (!p.replayed || S.pendingApprovals.has(p.request_id)) addApproval(p);
      break;
    case 'permission_result': {
      removeApproval(p.request_id);
      S.pendingApprovals.delete(p.request_id);
      const allowed = p.decision === 'allow';
      const ev = eventCard('permission', allowed ? 'ok' : 'warn', '权限判定', allowed ? '✓' : '×', allowed ? '允许' : '拒绝', S.timeline && S.timeline._body);
      eventMeta(ev.head, p.tool || '未知工具');
      eventMeta(ev.head, [p.by, p.scope, p.layer && '层 ' + p.layer].filter(Boolean).join(' · '));
      if (p.reason) ev.body.appendChild(el('div', 'event-message', p.reason));
      refresh();
      break;
    }
    case 'question_ask':
      /* 历史里的提问也渲染成卡（关闭态）；仍在挂起的由 hello/snapshot 的 pending_questions 重新打开 */
      addQuestion(p);
      break;
    case 'question_result':
      applyQuestionResult(p);
      break;
    case 'cost_notice': compactLine('warn', '¥', String(p.message || '')); break;
    case 'cost_estimate': S.costEstimate = p; break;
    case 'failure_hint':
      compactLine('warn', '!', '同一错误连续出现 · ' + String(p.tool || '工具')
        + (p.round ? ' · 第 ' + p.round + ' 轮' : ''));
      break;
    case 'verify_nudge':
      compactLine('info', '✓', '改动后待验证 · 已给出验证建议'
        + (p.round ? '（第 ' + p.round + ' 轮）' : ''));
      break;
    case 'verify_run': {
      const vOk = p.ok !== false;
      compactLine(vOk ? 'ok' : 'warn', vOk ? '✓' : '✗',
        '宿主自动验收' + (vOk ? '通过' : '失败') + ' · ' + String(p.command || '')
        + (p.duration_ms != null ? ' · ' + Math.round(Number(p.duration_ms) / 1000) + 's' : ''));
      break;
    }
    case 'spec_card':
      compactLine('info', '⌘', '编辑规格已确认 · 范围：' + String(p.scope || '默认')
        + ' · 验收：' + String(p.verify || '默认'));
      break;
    case 'error': {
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
        break;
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
      break;
    }
    case 'result': {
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
      break;
    }
    case 'command_result': {
      clearCompacting();
      /* /compact 直接调用压缩器，没有 compressed 事件；用命令返回的同一组数字渲染单行。 */
      if (p.command === 'compact' && p.data && p.data.before_tokens != null) {
        compactOutcomeLine(p.data);
        if (p.data.breakdown) paintBudget(p.data.breakdown);
        if (!p.ok && p.text) compactLine('warn', '!', String(p.text));
        refresh();
        break;
      }
      const ev = eventCard('command', p.ok ? 'ok' : 'error', '命令结果', p.ok ? '›' : '×', p.ok ? '成功' : '失败');
      eventMeta(ev.head, '/' + p.command + (p.kind ? ' · ' + p.kind : ''));
      if (p.audited) eventMeta(ev.head, '已审计');
      if (p.text) ev.body.appendChild(eventDetails('查看输出（' + fmtEventNumber(String(p.text).length) + ' 字符）', String(p.text), !p.ok));
      if (p.data && Object.keys(p.data).length) ev.body.appendChild(eventDetails('结构化数据', JSON.stringify(p.data, null, 2)));
      (p.warnings || []).forEach((w) => ev.body.appendChild(el('div', 'event-warning', w)));
      if (p.data && p.data.needs_confirm) pendingConfirm = p.command;
      refresh();
      break;
    }
    case 'subagent_start':
    case 'subagent_progress': {
      paintSubAgent(p);
      break;
    }
    case 'subagent_done': {
      paintSubAgent(p, p.summary || {});
      break;
    }
    case 'todos':
      applyTodos(p.todos || []);
      break;
    case 'tasks':
      if (p.turn_start_round != null) S.turnStartRound = p.turn_start_round;
      applyTasks(p.tasks || []);
      break;
    case 'plan_approved': {
      if (p.mode) { $('modeLabel').textContent = p.mode; S.pendingMode = p.mode; }
      const card = S.planCard;
      if (card && !card.dataset.state) {
        card.dataset.state = 'approved';
        const kicker = card.querySelector('.plan-kicker');
        if (kicker) kicker.textContent = 'PLAN 已确认 · 执行中';
        const go = card.querySelector('.plan-go');
        if (go) { go.disabled = true; go.textContent = '已确认，执行中…'; }
      }
      break;
    }
    case 'checkpoint_reverted': {
      const rows = p.restored || [];
      const restored = rows.filter((x) => x.action === 'restored').length;
      const removed = rows.filter((x) => x.action === 'removed').length;
      row('system', '回退', '已回到轮次 ' + p.from_round + ' 之前：恢复 ' + restored + ' 个文件'
        + (removed ? '，删除 ' + removed + ' 个新建文件' : '')
        + ((p.skipped || []).length ? '，跳过 ' + p.skipped.length + ' 个（超大或越界）' : '')
        + ((p.errors || []).length ? '，失败 ' + p.errors.length + ' 个' : ''));
      refresh();
      break;
    }
    case 'worktree': {
      if (p.removed === true && p.enabled !== true) {
        $('wtBtn').classList.add('hidden');
        S.isolated = false;
      }
      if (p.message) {
        const extra = p.conflicts && p.conflicts.length ? ' 冲突文件：' + p.conflicts.join(', ') : '';
        row(p.ok === false ? 'warn' : 'ok', '隔离工作树', p.message + extra);
      }
      break;
    }
    default: break;
  }
}

/* ── 审批 ─────────────────────────────────────────── */
let pendingConfirm = null;

function addApproval(p) {
  if (S.approvals[p.request_id]) return;
  S.pendingApprovals.add(p.request_id);
  const box = el('div', 'approval');
  box.appendChild(el('div', 'title', '需要审批：' + p.tool));
  box.appendChild(el('div', 'detail', (p.reason || '') + (p.detail ? '\n' + p.detail : '')));
  box.appendChild(el('pre', null, JSON.stringify(p.args, null, 2)));
  const acts = el('div', 'acts');
  const y = el('button', 'y', '允许 (y)');
  const n = el('button', 'n', '拒绝 (n)');
  const scope = el('select');
  const scopes = [['once', '仅本次'], ['session', '本会话内']];
  if (p.allow_directory) scopes.push(['session_dir', '会话期间允许此目录']);
  scopes.push(['always', '永久允许（写入项目配置）']);
  scopes.forEach(([v, t]) => {
    const o = el('option', null, t); o.value = v; scope.appendChild(o);
  });
  if (p.allow_directory) scope.title = '本会话允许此目录：' + p.allow_directory;
  const reason = el('input');
  reason.placeholder = '拒绝理由（可选）';
  y.onclick = () => resolve(p.request_id, 'allow', scope.value, null);
  n.onclick = () => resolve(p.request_id, 'deny', 'once', reason.value || null);
  acts.append(y, n, scope, reason);
  box.appendChild(acts);
  const total = p.timeout_ms || 0;
  const cd = el('div', 'countdown');
  const bar = el('div', 'cdbar');
  const fill = el('div', 'cdfill');
  bar.appendChild(fill);
  const label = el('span', 'cdlabel');
  cd.append(bar, label);
  box.appendChild(cd);
  const deadline = p.expires_at ? Number(p.expires_at) : Date.now() + total;
  const tick = () => {
    const left = Math.max(0, deadline - Date.now());
    const pct = total ? (left / total) * 100 : 0;
    fill.style.width = pct.toFixed(1) + '%';
    fill.className = 'cdfill' + (pct < 20 ? ' err' : pct < 50 ? ' warn' : '');
    label.textContent = '超时 ' + Math.ceil(left / 1000) + 's 自动拒绝';
    if (left <= 0) clearInterval(timer);
  };
  const timer = setInterval(tick, 500);
  tick();
  $('approvals').appendChild(box);
  S.approvals[p.request_id] = { box: box, timer: timer };
  y.focus();
}
function removeApproval(id) {
  const a = S.approvals[id];
  if (a) { clearInterval(a.timer); a.box.remove(); delete S.approvals[id]; }
}
async function resolve(id, decision, scope, reason) {
  try {
    await api('/sessions/' + S.id + '/approvals/' + id, { method: 'POST', body: JSON.stringify({ decision, scope, reason }) });
    removeApproval(id);
  } catch (e) { row('error', '审批失败', e.message); }
}
function firstApproval() {
  const keys = Object.keys(S.approvals);
  return keys.length ? keys[0] : null;
}

/* ── 提问卡（AskUserQuestion）──────────────────────
   对话内选择卡，不走底部审批托盘：单题单选点一下就提交，
   多题或多选需要点「提交」；作答结果原地回显。 */
function syncQuestions(ids) {
  S.pendingQuestions = new Set(ids || []);
  Object.keys(S.questions).forEach((id) => {
    const rec = S.questions[id];
    if (!rec) return;
    if (S.pendingQuestions.has(id)) {
      if (rec.state === 'closed') setQuestionState(rec, 'pending');
    } else if (rec.state === 'pending') {
      setQuestionState(rec, 'closed', '已结束，等待结果…');
    }
  });
}

function addQuestion(p) {
  if (S.questions[p.request_id]) return;
  const qs = Array.isArray(p.questions) ? p.questions : [];
  if (!qs.length) return;
  S.pendingQuestions.add(p.request_id);
  const card = el('div', 'card ask-card');
  card.dataset.qid = p.request_id;
  const head = el('div', 'ask-head');
  head.append(el('span', 'ask-kicker', '需要你拍板'), el('span', 'ask-badge', qs.length + ' 个问题'));
  card.appendChild(head);
  const rec = {
    card, payload: p, state: 'pending', submitted: false,
    picks: qs.map(() => new Set()),
    other: qs.map(() => ''),
    optEls: qs.map(() => []),
    qEls: [], submit: null, note: null
  };
  qs.forEach((q, i) => {
    const block = el('div', 'ask-q');
    const title = el('div', 'ask-q-title');
    title.appendChild(el('span', 'ask-q-no', String(i + 1)));
    title.appendChild(el('span', 'ask-q-text', q.question || ''));
    if (q.multi_select) title.appendChild(el('span', 'ask-q-mode', '可多选'));
    block.appendChild(title);
    const opts = el('div', 'ask-opts');
    (q.options || []).forEach((o) => {
      const btn = el('button', 'ask-opt');
      btn.type = 'button';
      btn.dataset.label = o.label;
      btn.appendChild(el('span', 'ask-opt-label', o.label));
      if (o.description) btn.appendChild(el('span', 'ask-opt-desc', o.description));
      btn.onclick = () => toggleQuestionOption(rec, i, o.label);
      opts.appendChild(btn);
      rec.optEls[i].push(btn);
    });
    block.appendChild(opts);
    const other = el('input', 'ask-other');
    other.type = 'text';
    other.placeholder = '其他（可选，填了就按自定义答案提交）';
    other.oninput = () => { rec.other[i] = other.value; updateQuestionCard(rec); };
    other.onkeydown = (ev) => {
      if (ev.key === 'Enter' && !ev.isComposing) {
        ev.preventDefault();
        submitQuestion(rec);
      }
    };
    block.appendChild(other);
    rec.qEls.push({ block, other });
    card.appendChild(block);
  });
  const foot = el('div', 'ask-actions');
  const submit = el('button', 'ask-submit', '提交选择');
  submit.type = 'button';
  submit.onclick = () => submitQuestion(rec);
  const note = el('span', 'ask-note');
  foot.append(submit, note);
  card.appendChild(foot);
  rec.submit = submit;
  rec.note = note;
  S.questions[p.request_id] = rec;
  push(card);
  if (p.replayed && !S.pendingQuestions.has(p.request_id)) setQuestionState(rec, 'closed', '已结束，等待结果…');
  else updateQuestionCard(rec);
  scrollStick();
}

function toggleQuestionOption(rec, i, label) {
  if (rec.state !== 'pending' || rec.submitted) return;
  const q = rec.payload.questions[i];
  const set = rec.picks[i];
  if (q.multi_select) {
    if (set.has(label)) set.delete(label); else set.add(label);
  } else {
    set.clear();
    set.add(label);
    rec.qEls[i].other.value = '';
    rec.other[i] = '';
  }
  rec.optEls[i].forEach((b) => b.classList.toggle('picked', set.has(b.dataset.label)));
  updateQuestionCard(rec);
  if (rec.payload.questions.length === 1 && !q.multi_select) submitQuestion(rec);
}

function questionAnswers(rec) {
  const out = [];
  for (let i = 0; i < rec.payload.questions.length; i++) {
    const selected = [...rec.picks[i]];
    const other = (rec.other[i] || '').trim();
    if (!selected.length && !other) return null;
    const a = { question: rec.payload.questions[i].question, selected };
    if (other) a.other = other;
    out.push(a);
  }
  return out;
}

function updateQuestionCard(rec) {
  if (!rec.submit) return;
  if (rec.state !== 'pending' || rec.submitted) {
    rec.submit.disabled = true;
    return;
  }
  const answers = questionAnswers(rec);
  const missing = [];
  rec.payload.questions.forEach((_, i) => {
    if (!rec.picks[i].size && !(rec.other[i] || '').trim()) missing.push(i + 1);
  });
  rec.submit.disabled = !answers;
  const single = rec.payload.questions.length === 1 && !rec.payload.questions[0].multi_select;
  const waitSec = Math.max(1, Math.round((rec.payload.timeout_ms || 90000) / 1000));
  rec.note.textContent = missing.length
    ? '请作答第 ' + missing.join('、') + ' 题'
    : (single ? '选中即提交，也可以填「其他」' : '答案会直接回传给 Agent 继续执行')
      + ' · ' + waitSec + 's 未答按首选项继续';
}

async function submitQuestion(rec) {
  if (rec.state !== 'pending' || rec.submitted) return;
  const answers = questionAnswers(rec);
  if (!answers) return;
  rec.submitted = true;
  setQuestionState(rec, 'submitting', '已提交，等待 Agent 继续…');
  try {
    await api('/sessions/' + S.id + '/questions/' + rec.payload.request_id, {
      method: 'POST', body: JSON.stringify({ answers })
    });
    S.pendingQuestions.delete(rec.payload.request_id);
    setQuestionState(rec, 'submitted', '已提交，等待 Agent 继续…');
  } catch (e) {
    rec.submitted = false;
    setQuestionState(rec, 'pending', '');
    row('error', '提问提交失败', e.message);
  }
}

function setQuestionState(rec, state, note) {
  rec.state = state;
  rec.card.dataset.state = state;
  const controls = rec.card.querySelectorAll('button, input');
  for (const n of controls) {
    n.disabled = state !== 'pending';
  }
  if (note !== undefined && rec.note) rec.note.textContent = note;
  if (state === 'pending') {
    rec.submitted = false;
    updateQuestionCard(rec);
  } else if (rec.submit) {
    rec.submit.disabled = true;
  }
}

function applyQuestionResult(p) {
  S.pendingQuestions.delete(p.request_id);
  const rec = S.questions[p.request_id];
  const answers = Array.isArray(p.answers) ? p.answers : [];
  const status = p.status || 'answered';
  const labels = { answered: '已作答', timeout: '超时·按首选项继续', interrupted: '已中断', error: '提问失败' };
  const label = labels[status] || status;
  if (!rec) {
    if (answers.length) {
      const text = answers.map((a) => {
        const parts = [...(a.selected || [])];
        if (a.other) parts.push('其他：' + a.other);
        return a.question + ' → ' + (parts.join('、') || '（未选择）');
      }).join('\n');
      row(status === 'answered' ? 'system' : 'warn', '用户选择', text);
    }
    return;
  }
  rec.submitted = true;
  setQuestionState(rec, status, '');
  answers.forEach((a, i) => {
    const selected = new Set(a.selected || []);
    (rec.optEls[i] || []).forEach((b) => b.classList.toggle('picked', selected.has(b.dataset.label)));
  });
  const badge = rec.card.querySelector('.ask-badge');
  if (badge) {
    badge.textContent = label;
    badge.dataset.state = status === 'answered' ? 'ok' : 'warn';
  }
  const res = el('div', 'ask-result');
  if (answers.length) {
    res.appendChild(el('div', 'ask-result-head', label));
    answers.forEach((a) => {
      const line = el('div', 'ask-result-line');
      line.appendChild(el('span', 'ask-result-q', a.question || ''));
      const parts = [...(a.selected || [])];
      if (a.other) parts.push('其他：' + a.other);
      line.appendChild(el('span', 'ask-result-a', parts.join('、') || '（未选择）'));
      res.appendChild(line);
    });
  } else {
    res.textContent = label + (p.note ? '：' + p.note : '');
  }
  rec.card.appendChild(res);
  scrollStick();
}


/* ── 命令派发（选择器复用） ───────────────────────── */
async function runCommand(text) {
  if (!S.id) await newSession();
  try {
    await api('/sessions/' + S.id + '/commands', { method: 'POST', body: JSON.stringify({ input: text }) });
  } catch (e) {
    row('error', '命令失败', e.message);
  }
  await refresh();
}

/* ── 发送 / 附件 ────────────────────────────────── */
async function send() {
  if (S.continueBtn) { S.continueBtn.remove(); S.continueBtn = null; }
  S.turnRounds = 0;
  input.placeholder = '给 code-agent 发消息…';
  const raw = input.value;
  const text = S.paste ? raw.replace(PASTE_TOKEN, S.paste) : raw;
  if (!text.trim() && !S.images.length) return;
  S.history.push(text);
  S.histIdx = S.history.length;
  const imgs = S.images.map((i) => i.dataUrl);
  input.value = '';
  clearPaste();
  clearImages();
  autoGrow();
  hideSuggest();
  hideWelcome();
  stickBottom(true);
  if (!S.id) await newSession();
  try {
    if (text.startsWith('/')) {
      const body = { input: text };
      if (pendingConfirm && text.trim() === '/' + pendingConfirm) { body.confirm = true; pendingConfirm = null; }
      await api('/sessions/' + S.id + '/commands', { method: 'POST', body: JSON.stringify(body) });
      loadCommands();
    } else {
      await api('/sessions/' + S.id + '/message', {
        method: 'POST',
        body: JSON.stringify({ text: text || '（见附图）', priority: $('steer').checked ? 'HIGH' : 'NORMAL', images: imgs })
      });
    }
  } catch (e) { row('error', '提交失败', e.message); }
}

const PASTE_TOKEN = '[[PASTED]]';
function clearPaste() {
  S.paste = null;
  $('pendingPaste').className = 'paste hidden';
  $('pendingPaste').textContent = '';
}
function clearImages() {
  S.images = [];
  $('pendingImages').className = 'images hidden';
  $('pendingImages').textContent = '';
}
function addImage(name, dataUrl) {
  S.images.push({ name: name, dataUrl: dataUrl });
  const box = $('pendingImages');
  box.className = 'images';
  const chip = el('div', 'imgchip');
  const img = el('img'); img.src = dataUrl; img.alt = name;
  chip.appendChild(img);
  chip.appendChild(el('span', null, name));
  const x = el('button', 'ghost mini', '移除');
  x.onclick = () => {
    S.images = S.images.filter((i) => i.dataUrl !== dataUrl);
    chip.remove();
    if (!S.images.length) box.className = 'images hidden';
  };
  chip.appendChild(x);
  box.appendChild(chip);
}
function readImageFile(file) {
  const reader = new FileReader();
  reader.onload = () => addImage(file.name, String(reader.result));
  reader.readAsDataURL(file);
}
function autoGrow() {
  input.style.height = 'auto';
  input.style.height = Math.min(220, input.scrollHeight) + 'px';
}

/* ── 会话 ───────────────────────────────────────── */
async function newSession() {
  const body = {};
  if (S.pendingModel) body.model = S.pendingModel;
  if (S.pendingMode) body.mode = S.pendingMode;
  if ($('iso') && $('iso').checked) body.isolation = 'worktree';
  let s;
  try {
    s = await api('/sessions', { method: 'POST', body: JSON.stringify(body) });
  } catch (e) {
    row('error', '新建隔离会话失败', e.message);
    return;
  }
  adoptSession(s);
}
function adoptSession(s) {
  if (S.continueBtn) { S.continueBtn.remove(); S.continueBtn = null; }
  S.turnChanges = []; S.turnSeq = 0;
  S.turnRounds = null; S.maxRounds = null;
  input.placeholder = '给 code-agent 发消息…';
  S.id = s.session_id;
  S.lastEventId = 0;
  S.live = {}; S.cards = {}; S.subagents = {}; S.think = null;
  S.lockBody = null;
  Object.keys(S.approvals).forEach(removeApproval);
  S.questions = {};
  S.pendingQuestions = new Set();
  S.askToolIds = new Set();
  paintSnapshot(s);
  openSessionEvents();
  stickBottom(true);
  loadCommands();
  relocateExplorer();
}
function resetStream() {
  flushCacheSave();
  clearSsePaused();
  resetCacheState();
  cacheHold = null;
  [...stream.children].forEach((c) => { if (c.id !== 'welcome') c.remove(); });
  bottomObserver.disconnect();
  followBottom = true;
  S.compactAgg = null;
  S.errAgg = null;
  S.lastAssistantRow = null;
  S.continueBtn = null; S.turnRounds = null; S.maxRounds = null;
  resetStepTracking();
  S.turnChanges = []; S.turnSeq = 0; S.turnSnapshotTaken = false;
  S.tasks = [];
  S.changes = {};
  closeChangesPanel();
  S.chg.selected = null;
  S.chg.follow = true;
  S.pendingApprovals = new Set();
  S.questions = {};
  S.pendingQuestions = new Set();
  S.askToolIds = new Set();
  input.placeholder = '给 code-agent 发消息…';
  S.live = {}; S.cards = {}; S.subagents = {}; S.think = null;
  S.lockBody = null;
  Object.keys(S.approvals).forEach(removeApproval);
}
async function startFresh() {
  resetStream();
  showWelcome();
  await newSession();
  input.focus();
}
function clearCurrentSession() {
  if (sseRetryTimer) { clearTimeout(sseRetryTimer); sseRetryTimer = 0; }
  if (S.es) { S.es.close(); S.es = null; }
  S.id = null; S.lastEventId = 0; S.workspace = null; S.busy = false; S.continueBtn = null;
  S.turnRounds = null; S.maxRounds = null;
  input.placeholder = '给 code-agent 发消息…';
  resetStream();
  S.commands = [];
  setChip('sid', '未连接');
  $('title').textContent = '新会话'; $('title').removeAttribute('title');
  paintState('IDLE');
  $('fill').style.width = '0%'; $('fill').className = 'fill';
  $('budgetText').textContent = '窗口 0 / 0（0.0%）'; $('budgetText').removeAttribute('title');
  $('costText').textContent = '¥0.0000'; $('costText').removeAttribute('title');
  $('cacheText').textContent = ''; $('timeText').textContent = '活跃 0s';
  $('roundText').textContent = '轮 0'; $('roundText').classList.remove('warn'); $('roundText').removeAttribute('title');
  $('queueHint').textContent = '';
  renderQueue([]);
  if (S.monitorTimer) { clearInterval(S.monitorTimer); S.monitorTimer = null; }
  closeMonitor();
  relocateExplorer();
  showWelcome();
  input.focus();
}
async function switchLive(id) {
  closeMonitor();
  if (id === S.id) { closeDrawerIfOverlay(); focusApprovals(); return; }
  resetStream();
  S.id = id;
  S.lastEventId = 0;
  openSessionEvents();
  await refresh();
  loadCommands();
  hideWelcome();
  stickBottom(true);
  closeDrawerIfOverlay();
  clearUnread(id);
  relocateExplorer();
  loadSessions();
}
/* 历史会话就地加载：原 id 续写同一轨迹（POST /reload），不再 /resume 复制新会话。 */
async function openPersisted(id) {
  try {
    const s = await api('/sessions/' + id + '/reload', { method: 'POST' });
    resetStream();
    adoptSession(s);
    (s.reload_warnings || []).forEach((w) => row('warn', '加载告警', w));
    if (s.reload_incomplete) row('warn', '加载告警', '轨迹 seq 不连续，已尽力恢复');
    hideWelcome();
    stickBottom(true);
    closeDrawerIfOverlay();
    clearUnread(id);
    loadSessions();
  } catch (e) { row('error', '加载失败', e.message); }
}
function findSess(id) {
  const d = S.sessData;
  return d.live.find((s) => s.session_id === id)
    || d.persisted.find((s) => s.session_id === id)
    || d.archived.find((s) => s.session_id === id);
}
function clearUnread(id) {
  const s = findSess(id);
  if (s && s.meta && s.meta.unread) {
    api('/sessions/' + id + '/meta', { method: 'POST', body: JSON.stringify({ unread: false }) })
      .then(loadSessions).catch(() => { });
  }
}
async function setMeta(id, patch) {
  try {
    await api('/sessions/' + id + '/meta', { method: 'POST', body: JSON.stringify(patch) });
    loadSessions();
  } catch (e) { row('error', '标记失败', e.message); }
}
async function loadCommands() {
  if (!S.id) return;
  try {
    const r = await api('/commands?session_id=' + S.id);
    S.commands = r.commands || [];
    (r.warnings || []).forEach((w) => row('warn', '命令加载告警', w));
  } catch (e) { /* 目录失败不阻断输入 */ }
}

/* ── 会话侧栏 ───────────────────────────────────── */
const PANEL_DEFAULT_WIDTH = { tree: 440, preview: 600, monitor: 360 };
function panelDefaultWidth(mode) {
  return mode === 'expanded' ? Math.max(280, Math.round(innerWidth / 3)) : PANEL_DEFAULT_WIDTH[mode];
}
function panelMode() {
  if (document.body.classList.contains('monitor-open')) return 'monitor';
  if (!document.body.classList.contains('files-open')) return null;
  if ($('explorer').classList.contains('preview-expanded')) return 'expanded';
  if ($('explorer').classList.contains('preview-open')) return 'preview';
  return 'tree';
}
function panelWidthLimit(mode) {
  const left = document.body.classList.contains('docked') ? 320 : 0;
  const available = Math.max(280, innerWidth - left - 320);
  return mode === 'expanded' ? available : Math.min(panelDefaultWidth(mode), available);
}
function setPanelWidth(mode, width) {
  if (!mode || innerWidth <= 720) return;
  const next = Math.round(Math.max(280, Math.min(panelWidthLimit(mode), width)));
  S.panelWidths[mode] = next;
  syncPanelWidth(mode);
}
function syncPanelWidth(mode = panelMode()) {
  if (!mode || innerWidth <= 720) {
    document.body.style.removeProperty('--right-rail');
    return;
  }
  const width = Math.min(S.panelWidths[mode] || panelDefaultWidth(mode), panelWidthLimit(mode));
  S.panelWidths[mode] = width;
  document.body.style.setProperty('--right-rail', width + 'px');
  const handle = mode === 'monitor' ? $('monitorResize') : $('explorerResize');
  if (handle) {
    handle.setAttribute('aria-valuemin', '280');
    handle.setAttribute('aria-valuemax', String(panelWidthLimit(mode)));
    handle.setAttribute('aria-valuenow', String(width));
  }
}
function setupPanelResizer(id, modeForHandle) {
  const handle = $(id);
  if (!handle) return;
  let drag = null;
  handle.addEventListener('pointerdown', (event) => {
    if (innerWidth <= 720 || event.button !== 0) return;
    const mode = modeForHandle();
    if (!mode) return;
    drag = { mode, x: event.clientX, width: S.panelWidths[mode] || panelDefaultWidth(mode) };
    handle.setPointerCapture(event.pointerId);
    document.body.classList.add('panel-resizing');
    event.preventDefault();
  });
  handle.addEventListener('pointermove', (event) => {
    if (!drag) return;
    setPanelWidth(drag.mode, drag.width - (event.clientX - drag.x));
  });
  const endDrag = (event) => {
    if (!drag) return;
    drag = null;
    document.body.classList.remove('panel-resizing');
    if (handle.hasPointerCapture(event.pointerId)) handle.releasePointerCapture(event.pointerId);
  };
  handle.addEventListener('pointerup', endDrag);
  handle.addEventListener('pointercancel', endDrag);
  handle.addEventListener('keydown', (event) => {
    const mode = modeForHandle();
    if (!mode || innerWidth <= 720) return;
    const current = S.panelWidths[mode] || panelDefaultWidth(mode);
    const limit = panelWidthLimit(mode);
    if (event.key === 'ArrowRight') setPanelWidth(mode, current - 16);
    else if (event.key === 'ArrowLeft') setPanelWidth(mode, current + 16);
    else if (event.key === 'Home') setPanelWidth(mode, 280);
    else if (event.key === 'End') setPanelWidth(mode, limit);
    else return;
    event.preventDefault();
  });
}

/* 宽屏停靠默认展开（主内容左移），窄屏保持浮层+遮罩 */
const wideScreen = () => window.matchMedia('(min-width: 1000px)').matches;
function setDrawer(open) {
  const dock = open && wideScreen();
  $('drawer').classList.toggle('hidden', !open);
  document.body.classList.toggle('docked', dock);
  $('scrim').classList.toggle('hidden', !open || dock);
  const settled = open ? loadSessions() : null;
  syncPanelWidth();
  return settled;
}
function openDrawer() { setDrawer(true); }
function closeDrawer() { setDrawer(false); }
function closeDrawerIfOverlay() { if (!document.body.classList.contains('docked')) closeDrawer(); }
function flashNode(node) {
  if (!node) return;
  node.classList.remove('flash');
  void node.offsetWidth;
  node.classList.add('flash');
  setTimeout(() => node.classList.remove('flash'), 1400);
}
async function openNeedsInbox() {
  S.needsFlashUntil = Date.now() + 1400;
  if ($('drawer').classList.contains('hidden')) await setDrawer(true);
  else await loadSessions();
  const group = $('sessionList').querySelector('.sess-group.needs');
  if (!group) return;
  group.scrollIntoView({ block: 'nearest' });
  flashNode(group);
}
/* 已停留在该会话时再点行：把待审批卡片滚进视野并高亮，避免「点了没反应」。 */
function focusApprovals() {
  const box = $('approvals').querySelector('.approval');
  if (!box) return;
  if (box.scrollIntoView) box.scrollIntoView({ block: 'nearest' });
  flashNode(box);
}
async function loadSessions() {
  try {
    const r = await api('/sessions');
    S.sessData = { live: r.live || [], persisted: r.persisted || [], archived: r.archived || [] };
  } catch (e) {
    S.sessData = { live: [], persisted: [], archived: [] };
  }
  watchBackgroundSessions();
  paintMonitorBadge();
  paintNeedsBadge();
  if (!$('drawer').classList.contains('hidden') && !S.renaming) renderSessionList();
}
/* 后台会话（非当前）状态跃迁才提醒：轮询发现忙→闲/轮数增长/新增审批，标未读并弹提示。 */
function watchBackgroundSessions() {
  const prev = S.sessPrev || {};
  const next = {};
  S.sessData.live.forEach((s) => {
    const id = s.session_id;
    const p = prev[id];
    const now = { state: s.state, approvals: s.pending_approvals || 0, rounds: s.rounds || 0 };
    next[id] = now;
    if (!p || id === S.id) return;
    const wasBusy = p.state === 'RUNNING' || p.state === 'AWAITING_APPROVAL';
    const nowDone = ['IDLE', 'FAILED', 'INTERRUPTED'].includes(s.state);
    const progressed = (s.rounds || 0) > (p.rounds || 0) && s.state === 'IDLE';
    if ((wasBusy && nowDone) || progressed) notifyDone(s);
    else if ((p.approvals || 0) === 0 && now.approvals > 0) notifyNeedsMe(s);
  });
  S.sessPrev = next;
}
function markUnread(s) {
  if (!s.meta) s.meta = {};
  if (s.meta.unread) return;
  s.meta.unread = true;
  api('/sessions/' + s.session_id + '/meta', {
    method: 'POST', body: JSON.stringify({ unread: true }),
  }).catch(() => { });
}
function notifyDone(s) {
  markUnread(s);
  const ok = s.state === 'IDLE';
  notifySession(ok ? '会话已完成' : '会话异常结束',
    '《' + (s.title || s.session_id) + '》' + (ok ? ' 本轮已完成' : ' 状态 ' + s.state), s.session_id);
}
function notifyNeedsMe(s) {
  markUnread(s);
  notifySession('会话等待审批',
    '《' + (s.title || s.session_id) + '》有 ' + s.pending_approvals + ' 个待审批请求', s.session_id);
}
function paintNeedsBadge() {
  const n = S.sessData.live.reduce((a, s) => a + (s.pending_approvals || 0), 0);
  const b = $('btnNeeds');
  b.textContent = n ? 'Needs Me · ' + n : 'Needs Me';
  b.classList.toggle('hidden', n === 0);
  b.classList.toggle('hot', n > 0);
}
function renderSessionList() {
  const list = $('sessionList');
  list.textContent = '';
  const q = ($('sessSearch').value || '').trim().toLowerCase();
  const match = (s) => !String(s.session_id || '').startsWith('task_')
    && (!q || [s.title, s.session_id, s.model, s.mode].join(' ').toLowerCase().includes(q));
  const meta = (s) => s.meta || {};
  const live = S.sessData.live.filter(match);
  const liveIds = new Set(live.map((s) => s.session_id));
  const persisted = (S.sessData.persisted || []).filter((s) => !liveIds.has(s.session_id) && match(s));
  const archived = S.sessData.archived.filter(match);
  const all = live.map((s) => [s, 'live'])
    .concat(persisted.map((s) => [s, 'persisted']))
    .concat(archived.map((s) => [s, 'archived']));

  const needs = live.filter((s) => s.pending_approvals > 0);
  if (needs.length) {
    const head = el('div', 'sess-group needs', 'Needs Me · 待审批 ' + needs.length);
    /* 轮询重渲染会清掉一次性高亮，点击后的短暂窗口里重新带上。 */
    if (Date.now() < S.needsFlashUntil) head.classList.add('flash');
    list.appendChild(head);
    needs.forEach((s) => list.appendChild(sessionItem(s, 'live')));
  }
  const pinned = all.filter(([s]) => meta(s).pinned);
  if (pinned.length) {
    list.appendChild(el('div', 'sess-group', '置顶 · ' + pinned.length));
    pinned.forEach(([s, k]) => list.appendChild(sessionItem(s, k)));
  }
  const groups = {};
  all.forEach(([s, k]) => {
    const g = meta(s).group;
    if (!meta(s).pinned && g) (groups[g] = groups[g] || []).push([s, k]);
  });
  Object.keys(groups).sort().forEach((g) => {
    list.appendChild(el('div', 'sess-group', '分组 · ' + g));
    groups[g].forEach(([s, k]) => list.appendChild(sessionItem(s, k)));
  });
  const rest = all.filter(([s]) => !meta(s).pinned && !meta(s).group);
  const restLive = rest.filter(([, k]) => k === 'live');
  const restPersisted = rest.filter(([, k]) => k === 'persisted');
  const restArchived = rest.filter(([, k]) => k === 'archived');
  if (restLive.length) {
    list.appendChild(el('div', 'sess-group', '进行中 · ' + restLive.length));
    restLive.forEach(([s]) => list.appendChild(sessionItem(s, 'live')));
  }
  if (restPersisted.length) {
    list.appendChild(el('div', 'sess-group', '已暂停 · ' + restPersisted.length));
    restPersisted.slice(0, 80).forEach(([s]) => list.appendChild(sessionItem(s, 'persisted')));
  }
  if (restArchived.length) {
    list.appendChild(el('div', 'sess-group', '已归档 · ' + restArchived.length));
    restArchived.slice(0, 80).forEach(([s]) => list.appendChild(sessionItem(s, 'archived')));
  }
  if (!all.length) {
    list.appendChild(el('div', 'sess-empty', q ? '无匹配会话' : '暂无会话'));
  }
}
function sessionItem(s, kind) {
  const id = s.session_id;
  const isLive = kind === 'live';
  const isArchived = kind === 'archived';
  const meta = s.meta || {};
  const b = el('div', 'sess-item' + (id === S.id ? ' active' : ''));
  const main = el('div', 'sess-main');
  const title = el('div', 'sess-title');
  if (meta.unread) title.appendChild(el('span', 'unread-dot'));
  if (meta.pinned) title.appendChild(el('span', 'pin-mark', '📌'));
  title.appendChild(document.createTextNode(s.title || id));
  main.appendChild(title);
  const sub = el('div', 'sess-sub');
  const bits = [];
  if (meta.group) bits.push('[' + meta.group + ']');
  if (s.model) bits.push(modelDisplay(s.model));
  if (s.mode) bits.push(s.mode);
  if (s.rounds != null) bits.push('轮 ' + s.rounds);
  if (s.modified) bits.push(String(s.modified).slice(0, 16).replace('T', ' '));
  sub.textContent = bits.join(' · ');
  main.appendChild(sub);
  main.onclick = () => { isLive ? switchLive(id) : openPersisted(id); };
  b.appendChild(main);

  const acts = el('div', 'sess-acts');
  const waiting = isLive && s.waiting_workspace_lock;
  const running = isLive && (waiting || s.state === 'RUNNING' || s.state === 'AWAITING_APPROVAL');
  const stateText = isLive ? (waiting ? '等待写锁' : s.state) : isArchived ? '已归档' : '已暂停';
  const state = el('span', 'sess-state' + (running ? ' running' : isLive ? ' live' : ''), stateText);
  acts.appendChild(state);
  if (isLive && s.pending_approvals > 0) {
    acts.appendChild(el('span', 'badge fail', '待审批 ' + s.pending_approvals));
  }
  if (!isLive) {
    const load = el('button', 'ghost mini', '加载');
    load.title = '原会话就地加载并继续（不复制新会话）';
    load.onclick = (ev) => { ev.stopPropagation(); openPersisted(id); };
    acts.appendChild(load);
  }
  if (isLive) {
    const ren = el('button', 'ghost mini', '改名');
    ren.onclick = (ev) => { ev.stopPropagation(); beginRename(b, title, id); };
    acts.appendChild(ren);
    const del = el('button', 'ghost mini danger', '删除');
    del.title = '结束会话并移入归档（可从已归档恢复）';
    del.onclick = async (ev) => {
      ev.stopPropagation();
      try {
        await api('/sessions/' + id, { method: 'DELETE' });
        if (id === S.id) { clearCurrentSession(); }
        loadSessions();
      } catch (e) { row('error', '删除失败', e.message); }
    };
    acts.appendChild(del);
  } else if (isArchived) {
    const del = el('button', 'ghost mini danger', '删除');
    del.onclick = async (ev) => {
      ev.stopPropagation();
      if (!confirm('永久删除归档会话 ' + (s.title || id) + '？不可恢复。')) return;
      try {
        await api('/archive/' + id, { method: 'DELETE' });
        loadSessions();
      } catch (e) { row('error', '删除归档失败', e.message); }
    };
    acts.appendChild(del);
  } else {
    const archive = el('button', 'ghost mini', '归档');
    archive.title = '仅手动归档；加载即可继续';
    archive.onclick = async (ev) => {
      ev.stopPropagation();
      try {
        await api('/sessions/' + id + '/archive', { method: 'POST' });
        loadSessions();
      } catch (e) { row('error', '归档失败', e.message); }
    };
    acts.appendChild(archive);
  }
  const more = el('button', 'ghost mini', '⋯');
  more.title = '置顶 / 分组 / 未读';
  const menu = el('div', 'sess-menu hidden');
  const mi = (label, fn) => {
    const it = el('button', 'ghost mini', label);
    it.onclick = (ev) => { ev.stopPropagation(); menu.classList.add('hidden'); fn(); };
    menu.appendChild(it);
  };
  mi(meta.pinned ? '取消置顶' : '置顶', () => setMeta(id, { pinned: !meta.pinned }));
  mi('设分组…', () => {
    const g = prompt('分组名（≤40 字符，留空清除）：', meta.group || '');
    if (g !== null) setMeta(id, { group: g.trim() });
  });
  mi(meta.unread ? '标已读' : '标未读', () => setMeta(id, { unread: !meta.unread }));
  more.onclick = (ev) => { ev.stopPropagation(); menu.classList.toggle('hidden'); };
  acts.appendChild(more);
  b.appendChild(acts);
  b.appendChild(menu);
  return b;
}
function beginRename(item, titleEl, id) {
  if (S.renaming) return;
  S.renaming = id;
  const wrap = el('div', 'rename-wrap');
  const inp = el('input', 'rename-input');
  inp.value = titleEl.textContent;
  let done = false;
  const end = () => { if (done) return true; done = true; S.renaming = null; return false; };
  const restore = () => { wrap.replaceWith(titleEl); loadSessions(); };
  const save = async () => {
    if (end()) return;
    const t = inp.value.trim();
    if (!t) { restore(); return; }
    try {
      await api('/sessions/' + id + '/title', { method: 'POST', body: JSON.stringify({ title: t }) });
      titleEl.textContent = t;
      if (id === S.id) refresh();
    } catch (e) { row('error', '重命名失败', e.message); }
    restore();
  };
  inp.onkeydown = (ev) => {
    if (ev.key === 'Enter') { ev.preventDefault(); save(); }
    if (ev.key === 'Escape') { ev.preventDefault(); if (!end()) restore(); }
  };
  inp.onblur = save;
  wrap.appendChild(inp);
  titleEl.replaceWith(wrap);
  inp.focus();
  inp.select();
}

/* ── 模型 / 模式 内联下拉 ───────────────────────── */
/* ── 任务监控面板（参考 Qoder task-monitor） ─────── */
function paintMonitorBadge() {
  const hot = S.sessData.live.filter((s) => s.state === 'RUNNING' || s.state === 'AWAITING_APPROVAL').length;
  $('btnMonitor').textContent = hot ? '监控 · ' + hot : '监控';
  $('btnMonitor').classList.toggle('hot', hot > 0);
}
function closeExplorer() {
  hidePreview();
  $('explorer').classList.add('hidden');
  document.body.classList.remove('files-open');
  syncPanelWidth();
}
function closeMonitor() {
  $('monitor').classList.add('hidden');
  document.body.classList.remove('monitor-open');
  clearInterval(S.monitorTimer);
  S.monitorTimer = null;
  syncPanelWidth();
}
function toggleMonitor() {
  const m = $('monitor');
  const willOpen = m.classList.contains('hidden');
  closeMenus();
  if (willOpen) {
    closeExplorer();
    closeUsage();
    m.classList.remove('hidden');
    document.body.classList.add('monitor-open');
    syncPanelWidth();
    refreshMonitor();
    S.monitorTimer = setInterval(refreshMonitor, 3000);
  } else {
    closeMonitor();
  }
}
/* ── 用量面板：跨会话聚合，数据来自 /api/usage ── */
function estimateNote() {
  const p = S.costEstimate;
  if (!p || p.priced === false) return '';
  const amt = Number(p.amount || 0);
  const cur = String(p.currency || 'CNY');
  const shown = cur.startsWith('CNY') ? '≈¥' + amt.toFixed(4)
    : cur.startsWith('USD') ? '$' + amt.toFixed(4) : amt.toFixed(4) + ' ' + cur;
  return '本轮预计 ' + shown + '（缓存命中 ' + Math.round(Number(p.hit_rate || 0) * 100)
    + '%，输出按 ' + Number(p.assumed_output_tokens || 0) + ' tokens 估）';
}
function closeUsage() {
  const p = $('usage');
  if (!p) return;
  p.classList.add('hidden');
  document.body.classList.remove('monitor-open');
  syncPanelWidth();
}
function toggleUsage() {
  const p = $('usage');
  const willOpen = p.classList.contains('hidden');
  closeMenus();
  if (willOpen) {
    closeMonitor();
    closeExplorer();
    p.classList.remove('hidden');
    document.body.classList.add('monitor-open');
    syncPanelWidth();
    loadUsage();
  } else {
    closeUsage();
  }
}
async function loadUsage() {
  const body = $('usageBody');
  body.textContent = '加载中…';
  let u;
  try { u = await api('/usage?days=30'); }
  catch (e) { body.textContent = '加载失败：' + e.message; return; }
  body.textContent = '';
  const t = u.totals || {};
  const fmtM = (n) => (Number(n || 0) / 1e6).toFixed(2) + 'M';
  const row = (label, value) => {
    const r = el('div', 'mon-row');
    const head = el('div', 'mon-head');
    head.appendChild(el('div', 'mon-title', label));
    head.appendChild(el('div', 'mon-sub', value));
    r.appendChild(head);
    return r;
  };
  const sec = (label) => {
    const s = el('div', 'mon-sec');
    s.appendChild(el('div', 'mon-label', label));
    body.appendChild(s);
    return s;
  };

  const sum = sec('总计 · ' + (u.days || 30) + ' 天 · ' + (t.sessions || 0) + ' 个会话');
  sum.appendChild(row('轮次 / 对话', (t.rounds || 0) + ' 轮 · ' + (t.turns || 0) + ' 次提交'));
  sum.appendChild(row('输入 / 输出', fmtM(t.prompt_tokens) + ' / ' + fmtM(t.completion_tokens)
    + (t.in_out_ratio ? ' · 比 ' + t.in_out_ratio + ':1' : '')));
  sum.appendChild(row('缓存命中', t.cache_hit_rate == null ? '-' : (Number(t.cache_hit_rate) * 100).toFixed(1) + '%'));
  sum.appendChild(row('金额', '¥' + Number(t.cost || 0).toFixed(4) + '（各会话累计值之和'
    + (t.fx_usd_cny ? '，USD 按 ' + t.fx_usd_cny + ' 折算' : '') + '）'));
  if (Number(t.cost_unconverted || 0) > 0) {
    sum.appendChild(row('未折算金额', Number(t.cost_unconverted).toFixed(4)
      + '（缺分币种明细，未计入上方总额）'));
  }
  sum.appendChild(row('工具调用 / 结果字符', (t.tool_calls || 0) + ' 次 · '
    + fmtM(t.tool_result_chars) + ' 字符'));
  if (t.cost_basis) sum.appendChild(el('div', 'mon-sub', t.cost_basis));

  const top = sec('工具用量 TOP');
  (u.top_tools || []).forEach((x) => top.appendChild(row(x.name, x.calls + ' 次')));
  const reads = sec('重复读取 TOP（读得越多越值得做摘要/台账）');
  (u.top_read_files || []).forEach((x) => reads.appendChild(row(x.path, x.reads + ' 次')));

  const list = sec('会话明细（按金额降序）');
  (u.sessions || []).forEach((s) => {
    const r = el('div', 'mon-row');
    const head = el('div', 'mon-head');
    head.appendChild(el('div', 'mon-title', s.id));
    head.appendChild(el('div', 'mon-sub', '¥' + Number(s.cost || 0).toFixed(4)));
    r.appendChild(head);
    r.appendChild(el('div', 'mon-sub', [
      s.rounds + ' 轮', s.turns + ' 提交',
      'in ' + fmtM(s.prompt_tokens), 'out ' + fmtM(s.completion_tokens),
      s.cache_hit_rate == null ? null : '缓存 ' + (Number(s.cache_hit_rate) * 100).toFixed(1) + '%',
      s.tool_calls + ' 工具', s.compressions + ' 压缩',
      s.subagents ? s.subagents + ' 子代理' : null
    ].filter(Boolean).join(' · ')));
    if (s.last_active) r.appendChild(el('div', 'mon-sub', String(s.last_active)));
    list.appendChild(r);
  });
}

async function refreshMonitor() {
  const body = $('monitorBody');  let data;
  try { data = await api('/sessions'); }
  catch (e) { body.textContent = '加载失败：' + e.message; return; }
  S.sessData = { live: data.live || [], persisted: data.persisted || [], archived: data.archived || [] };
  paintMonitorBadge();
  paintNeedsBadge();
  body.textContent = '';

  const sec = (label) => { const s = el('div', 'mon-sec'); s.appendChild(el('div', 'mon-label', label)); body.appendChild(s); return s; };

  const sessions = sec('会话 · ' + S.sessData.live.length + ' 在册');
  if (!S.sessData.live.length) sessions.appendChild(el('div', 'mon-empty', '无在册会话'));
  S.sessData.live.forEach((s) => {
    const r = el('div', 'mon-row' + (s.session_id === S.id ? ' active' : ''));
    const head = el('div', 'mon-head');
    const running = s.state === 'RUNNING' || s.state === 'AWAITING_APPROVAL';
    if (running) head.appendChild(el('span', 'spinner'));
    head.appendChild(el('span', 'mon-title', s.title || s.session_id));
    head.appendChild(el('span', 'sess-state' + (running ? ' running' : ' live'), s.state));
    r.appendChild(head);
    const rowCur = s.cost_currency || 'CNY';
    const rowCost = s.cost_display != null ? s.cost_display : s.cost;
    const rowMoney = rowCur === 'MIXED' || rowCost == null
      ? '混合币种'
      : (s.cost_converted ? '≈' : '') + (rowCur === 'USD' ? '$' : '¥') + Number(rowCost || 0).toFixed(4);
    const bits = ['轮 ' + (s.rounds || 0), rowMoney];
    if (s.team_id) bits.push('团队 ' + s.team_id);
    if (s.pending_approvals > 0) bits.push('待审批 ' + s.pending_approvals);
    const sub = el('div', 'mon-sub', bits.join(' · '));
    r.appendChild(sub);
    const acts = el('div', 'mon-acts');
    const current = s.session_id === S.id;
    const view = el('button', 'ghost mini', current ? '当前' : '查看');
    view.disabled = current;
    if (!current) view.onclick = () => switchLive(s.session_id);
    acts.appendChild(view);
    if (running) {
      const stop = el('button', 'ghost mini danger', '中断');
      stop.onclick = async () => {
        try { await api('/sessions/' + s.session_id + '/interrupt', { method: 'POST' }); refreshMonitor(); }
        catch (e) { sub.textContent = '中断失败：' + e.message; }
      };
      acts.appendChild(stop);
    }
    r.appendChild(acts);
    sessions.appendChild(r);
  });

  const processes = sec('后台进程' + (S.id ? ' · 当前会话' : ''));
  const subagents = sec('SubAgent 任务' + (S.id ? ' · 当前会话' : ''));
  if (!S.id) {
    processes.appendChild(el('div', 'mon-empty', '进入会话后展示其后台进程'));
    subagents.appendChild(el('div', 'mon-empty', '进入会话后展示其 SubAgent 任务'));
  } else {
    try {
      const ts = await api('/sessions/' + S.id + '/tasks');
      const bashTasks = ts.filter((t) => t.kind !== 'subagent');
      const agentTasks = ts.filter((t) => t.kind === 'subagent');
      if (!bashTasks.length) processes.appendChild(el('div', 'mon-empty', '无后台进程'));
      if (!agentTasks.length) subagents.appendChild(el('div', 'mon-empty', '无 SubAgent 任务'));
      bashTasks.forEach((t) => {
        const r = el('div', 'mon-row');
        const head = el('div', 'mon-head');
        if (t.status === 'running') head.appendChild(el('span', 'spinner'));
        head.appendChild(el('span', 'mon-title', t.command));
        head.appendChild(el('span', 'sess-state' + (t.status === 'running' ? ' running' : ''),
          t.status + (t.exit_code != null ? ' · exit ' + t.exit_code : '')));
        r.appendChild(head);
        r.appendChild(el('div', 'mon-sub', '已运行 ' + Math.round((t.elapsed_ms || 0) / 1000) + 's'
          + (t.lost ? ' · 进程句柄丢失' : '')));
        processes.appendChild(r);
      });
      agentTasks.forEach((t) => {
        const r = el('div', 'mon-row');
        r.dataset.taskId = t.task_id || '';
        const head = el('div', 'mon-head');
        if (['queued', 'running'].includes(t.status)) head.appendChild(el('span', 'spinner'));
        head.appendChild(el('span', 'mon-title', t.description || t.task_id || 'SubAgent 任务'));
        head.appendChild(el('span', 'sess-state' + (['queued', 'running'].includes(t.status) ? ' running' : ''), t.status));
        r.appendChild(head);
        const labels = { queued: '排队中', running: '运行中', completed: '已完成', failed: '失败', timeout: '超时', cancelled: '已取消' };
        const bits = [t.task_id, t.type, labels[t.status] || t.status,
          '轮 ' + (t.round || 0) + '/' + (t.max_rounds || 30),
          '工具 ' + (t.completed_tools || 0) + (t.failed_tools ? '/' + t.failed_tools + ' 失败' : ''),
          'Token ' + fmtEventNumber(Number(t.prompt_tokens || 0) + Number(t.completion_tokens || 0)),
          ((t.elapsed_ms || 0) / 1000).toFixed(1) + 's'];
        if (t.current_tool) bits.push('当前 ' + t.current_tool);
        r.appendChild(el('div', 'mon-sub', bits.join(' · ')));
        if (t.activity || t.error || t.conclusion) r.appendChild(el('div', 'mon-sub', t.error || t.conclusion || t.activity));
        subagents.appendChild(r);
      });
    } catch (e) {
      processes.appendChild(el('div', 'mon-empty', '加载失败：' + e.message));
      subagents.appendChild(el('div', 'mon-empty', '加载失败：' + e.message));
    }
  }

  try {
    const teams = await api('/teams');
    if (teams.length) {
      const tsec = sec('团队 · ' + teams.length);
      teams.forEach((t) => {
        const r = el('div', 'mon-row');
        const head = el('div', 'mon-head');
        head.appendChild(el('span', 'mon-title', t.name || t.team_id));
        head.appendChild(el('span', 'sess-state' + (t.terminated ? '' : ' running'),
          t.terminated ? '已终止' : '运行中'));
        r.appendChild(head);
        r.appendChild(el('div', 'mon-sub', 'lead ' + (t.lead || '?') + ' · 成员 ' + ((t.members || []).length)));
        tsec.appendChild(r);
      });
    }
  } catch (e) { /* 团队目录失败不阻断面板 */ }
}

/* ── 文件浏览面板（目录树 / 文件名搜索 / 预览） ───── */
/* 根标签展示当前会话 workspace；切换会话时面板重定位到新 workspace 根 */
function paintExplorerRoot() {
  const w = S.workspace || '';
  const n = $('exRoot');
  n.textContent = w ? w.split('/').filter(Boolean).slice(-2).join('/') : '';
  n.title = w;
}
function relocateExplorer() {
  paintExplorerRoot();
  if ($('explorer').classList.contains('hidden')) return;
  $('fileSearch').value = '';
  hidePreview();
  loadTree('');
}
function toggleExplorer() {
  closeMenus();
  const ex = $('explorer');
  const willOpen = ex.classList.contains('hidden');
  ex.classList.toggle('hidden', !willOpen);
  document.body.classList.toggle('files-open', willOpen);
  if (willOpen) {
    closeMonitor();
    $('fileSearch').value = '';
    hidePreview();
    paintExplorerRoot();
    syncPanelWidth();
    loadTree('');
  }
}
function setTreeCollapsed(collapsed) {
  $('explorer').classList.toggle('tree-collapsed', collapsed);
  $('btnTreeToggle').setAttribute('aria-expanded', String(!collapsed));
  $('btnTreeToggle').textContent = collapsed ? '展开目录' : '收起目录';
}
let treeRevision = 0;
let treeExpandBusy = false;
function setTreeExpandBusy(busy, status = '') {
  treeExpandBusy = busy;
  $('btnTreeExpandAll').disabled = busy;
  $('btnTreeCollapseAll').disabled = busy;
  $('treeExpandStatus').textContent = status;
}
async function loadTree(path, refresh) {
  const revision = ++treeRevision;
  setTreeExpandBusy(false);
  const box = $('fileTree');
  if (!S.id) { box.textContent = '先进入会话再浏览文件'; return; }
  box.textContent = '加载中…';
  try {
    const r = await api('/files/tree?session_id=' + S.id + '&depth=2&path=' + encodeURIComponent(path)
      + (refresh ? '&refresh=true' : ''));
    if (revision !== treeRevision) return;
    box.textContent = '';
    renderNodes(r.children || [], box, 0);
    if (r.truncated) box.appendChild(el('div', 'gear-mini', '超大仓库：索引已截断'));
    if (!(r.children || []).length) box.appendChild(el('div', 'mon-empty', '空目录'));
  } catch (e) { if (revision === treeRevision) box.textContent = '加载失败：' + e.message; }
}
function renderNodes(nodes, container, level) {
  nodes.forEach((n) => {
    const row = el('div', 'ft-node');
    row.dataset.path = n.path;
    row.style.paddingLeft = (6 + level * 14) + 'px';
    if (n.dir) {
      const caret = el('span', 'ft-caret', '▸');
      row.appendChild(caret);
      row.appendChild(el('span', 'ft-name dir', n.name));
      let kids = null;
      let loading = null;
      let loaded = false;
      let version = 0;
      row.__expand = (open) => {
        if (!open) {
          version++;
          if (kids) { kids.remove(); kids = null; }
          loaded = false;
          caret.textContent = '▸';
          return Promise.resolve(true);
        }
        if (loaded) return Promise.resolve(true);
        if (loading) return loading;
        if (kids) { kids.remove(); kids = null; }
        const revision = treeRevision;
        const requestVersion = ++version;
        caret.textContent = '▾';
        kids = el('div', 'ft-kids');
        const children = kids;
        row.after(children);
        children.appendChild(el('div', 'gear-mini', '加载中…'));
        loading = api('/files/tree?session_id=' + S.id + '&depth=1&path=' + encodeURIComponent(n.path))
          .then((r) => {
            if (revision !== treeRevision || requestVersion !== version || !row.isConnected) return false;
            children.textContent = '';
            renderNodes(r.children || [], children, level + 1);
            if (!(r.children || []).length) children.appendChild(el('div', 'gear-mini', '空目录'));
            loaded = true;
            return true;
          })
          .catch(() => {
            if (revision !== treeRevision || requestVersion !== version || !row.isConnected) return false;
            children.textContent = '加载失败，点击重试';
            caret.textContent = '▸';
            return false;
          })
          .finally(() => { loading = null; });
        return loading;
      };
      row.onclick = () => row.__expand(!loaded);
    } else {
      row.appendChild(el('span', 'ft-caret', ' '));
      row.appendChild(el('span', 'ft-name', n.name));
      row.appendChild(el('span', 'ft-size', fmtBytes(n.size || 0)));
      row.onclick = () => previewFile(n.path);
    }
    container.appendChild(row);
  });
}
async function expandWholeTree() {
  if (treeExpandBusy) return;
  setTreeCollapsed(false);
  const revision = treeRevision;
  const queue = Array.from($('fileTree').querySelectorAll('.ft-node'))
    .filter((row) => typeof row.__expand === 'function');
  let cursor = 0;
  let expanded = 0;
  let failed = 0;
  setTreeExpandBusy(true, '正在展开…');
  const worker = async () => {
    while (revision === treeRevision && cursor < queue.length) {
      const row = queue[cursor++];
      if (!(await row.__expand(true))) { if (revision === treeRevision) failed++; continue; }
      expanded++;
      const children = row.nextElementSibling;
      if (children?.classList.contains('ft-kids')) {
        children.querySelectorAll('.ft-node').forEach((child) => {
          if (typeof child.__expand === 'function') queue.push(child);
        });
      }
      if (revision === treeRevision) setTreeExpandBusy(true, '已展开 ' + expanded + ' 个目录');
    }
  };
  await Promise.all(Array.from({ length: 4 }, worker));
  if (revision !== treeRevision) return;
  setTreeExpandBusy(false, failed ? '已展开 ' + expanded + ' 个目录，' + failed + ' 个失败' : '已展开 ' + expanded + ' 个目录');
}
function collapseWholeTree() {
  treeRevision++;
  $('fileTree').querySelectorAll('.ft-node').forEach((row) => {
    if (typeof row.__expand === 'function') row.__expand(false);
  });
  setTreeExpandBusy(false, '已全部收起');
}
function fileTreeRow(path) {
  return Array.from($('fileTree').querySelectorAll('.ft-node')).find((row) => row.dataset.path === path) || null;
}
function selectFileTreeRow(path) {
  $('fileTree').querySelectorAll('.ft-node.selected').forEach((row) => row.classList.remove('selected'));
  const row = fileTreeRow(path);
  if (row) {
    row.classList.add('selected');
    row.scrollIntoView({ block: 'nearest' });
  }
}
function fmtBytes(n) {
  if (n < 1024) return n + 'B';
  if (n < 1048576) return (n / 1024).toFixed(1) + 'K';
  return (n / 1048576).toFixed(1) + 'M';
}
/* 工具卡路径 → 文件面板：展开祖先目录、定位高亮并打开预览（workspace 外路径由服务端拒绝并明示） */
async function jumpToPreview(path) {
  if (!S.id) { row('warn', '无法跳转', '先进入会话再浏览文件'); return; }
  let rel = path;
  const w = S.workspace || '';
  if (w && rel.startsWith(w + '/')) rel = rel.slice(w.length + 1);
  const ex = $('explorer');
  if (ex.classList.contains('hidden')) {
    closeMonitor();
    ex.classList.remove('hidden');
    document.body.classList.add('files-open');
    paintExplorerRoot();
  }
  $('fileSearch').value = '';
  collapsePreview();
  setTreeCollapsed(false);
  await loadTree('');
  const parts = rel.split('/');
  for (let i = 1; i < parts.length; i++) {
    const directory = fileTreeRow(parts.slice(0, i).join('/'));
    if (!directory) break;
    await directory.__expand(true);
  }
  selectFileTreeRow(rel);
  previewFile(rel);
}
const FP_IMG_EXTS = ['png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp', 'ico', 'svg'];
const FP_CODE_EXTS = new Set(['js', 'mjs', 'cjs', 'jsx', 'ts', 'mts', 'cts', 'tsx', 'java', 'py', 'pyw',
  'go', 'rs', 'c', 'h', 'cc', 'cpp', 'cxx', 'hpp', 'hh', 'cs', 'kt', 'kts', 'swift', 'rb', 'php', 'sh',
  'bash', 'zsh', 'fish', 'ps1', 'bat', 'cmd', 'sql', 'css', 'scss', 'sass', 'less', 'vue', 'svelte',
  'dart', 'scala', 'clj', 'cljs', 'ex', 'exs', 'erl', 'hrl', 'hs', 'lhs', 'lua', 'r', 'pl', 'pm',
  'groovy', 'gradle', 'dockerfile', 'makefile', 'gemfile', 'rake', 'graphql', 'gql', 'proto']);
const FP_DATA_EXTS = new Set(['json', 'jsonc', 'yaml', 'yml', 'toml', 'xml', 'xsd', 'xsl', 'xslt', 'ini',
  'cfg', 'conf', 'config', 'properties', 'env', 'editorconfig', 'gitignore', 'gitattributes', 'npmrc']);
const FP_TEXT_EXTS = new Set(['txt', 'text', 'log', 'out', 'err', 'md', 'markdown', 'rst', 'adoc', 'asciidoc',
  'html', 'htm', 'csv', 'tsv', 'sql', 'tex']);
const FP_KEYWORDS = new Set(('as async await break case catch class const continue debugger declare default delete do else enum export extends false finally for from function if implements import in instanceof interface let new null package private protected public readonly return static super switch this throw true try type typeof undefined var void while with yield abstract asserts boolean byte char double final float implements int long native short strictfp synchronized throws transient volatile record sealed permits non-sealed').split(' '));
let fpState = null;
function fpExt(path) { const i = path.lastIndexOf('.'); return i < 0 ? '' : path.slice(i + 1).toLowerCase(); }
function fpBase(path) { return path.split('/').pop().toLowerCase(); }
function collapsePreview() {
  $('explorer').classList.remove('preview-expanded');
  document.body.classList.remove('preview-expanded');
  $('fpExpand').textContent = '展开';
  $('fpExpand').title = '展开预览';
  $('fpExpand').setAttribute('aria-expanded', 'false');
  syncPanelWidth();
}
function hidePreview() {
  $('filePreview').classList.add('hidden');
  $('fpRich').textContent = '';
  $('explorer').classList.remove('preview-open');
  document.body.classList.remove('preview-open');
  collapsePreview();
}
function fpHighlight(code, ext) {
  const markup = ['html', 'htm', 'xml', 'xsd', 'xsl', 'xslt', 'vue', 'svelte'].includes(ext);
  const hashComment = ['sh', 'bash', 'zsh', 'fish', 'ps1', 'bat', 'cmd', 'py', 'pyw', 'rb', 'php',
    'yaml', 'yml', 'toml', 'ini', 'cfg', 'conf', 'config', 'properties', 'env', 'makefile',
    'dockerfile', 'r', 'pl', 'pm'].includes(ext);
  const comments = '\\/\\*[\\s\\S]*?\\*\\/|\\/\\/[^\\n]*|--[^\\n]*|' + (hashComment ? '#[^\\n]*|' : '');
  const re = markup ? /<!--[\s\S]*?-->|<\/?[A-Za-z][^>]*>/g
    : new RegExp(comments + '"(?:\\\\.|[^"\\\\])*"|\'(?:\\\\.|[^\'\\\\])*\'|`(?:\\\\.|[^`\\\\])*`|\\b\\d+(?:\\.\\d+)?\\b|\\b[A-Za-z_$][\\w$]*\\b', 'g');
  let out = '', last = 0, m;
  while ((m = re.exec(code)) !== null) {
    out += MD.esc(code.slice(last, m.index));
    const t = m[0], rest = code.slice(re.lastIndex);
    let cls = '';
    if (markup) cls = t.startsWith('<!--') ? 'tok-comment' : 'tok-tag';
    else if (t.startsWith('/*') || t.startsWith('//') || t.startsWith('--') || t.startsWith('#')) cls = 'tok-comment';
    else if (/^["'`]/.test(t)) cls = /^\s*:/.test(rest) ? 'tok-key' : 'tok-string';
    else if (/^\d/.test(t)) cls = 'tok-number';
    else if (t === 'true' || t === 'false' || t === 'null' || t === 'undefined') cls = 'tok-literal';
    else if (FP_KEYWORDS.has(t)) cls = 'tok-keyword';
    else if (/^\s*:/.test(rest)) cls = 'tok-key';
    out += '<span class="' + cls + '">' + MD.esc(t) + '</span>';
    last = re.lastIndex;
  }
  return out + MD.esc(code.slice(last));
}
function fpParseRows(text, delimiter) {
  const rows = []; let row = [], cell = '', quoted = false;
  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (quoted) {
      if (ch === '"' && text[i + 1] === '"') { cell += '"'; i++; }
      else if (ch === '"') quoted = false;
      else cell += ch;
    } else if (ch === '"' && cell === '') quoted = true;
    else if (ch === delimiter) { row.push(cell); cell = ''; }
    else if (ch === '\n') { row.push(cell.replace(/\r$/, '')); rows.push(row); row = []; cell = ''; }
    else cell += ch;
  }
  if (cell || row.length) { row.push(cell.replace(/\r$/, '')); rows.push(row); }
  return rows;
}
function fpRenderTable(text, delimiter) {
  const rows = fpParseRows(text, delimiter);
  if (!rows.length) return el('div', 'fp-empty', '空表格');
  const wrap = el('div', 'fp-table-wrap');
  const table = el('table', 'fp-table');
  const thead = el('thead'), tr = el('tr');
  rows[0].forEach((v) => tr.appendChild(el('th', null, v)));
  thead.appendChild(tr); table.appendChild(thead);
  const tbody = el('tbody');
  rows.slice(1, 501).forEach((r) => {
    const line = el('tr');
    r.forEach((v) => line.appendChild(el('td', null, v)));
    tbody.appendChild(line);
  });
  table.appendChild(tbody); wrap.appendChild(table);
  if (rows.length > 501) {
    fpState.note += ' · 表格仅显示前 500 行（共 ' + (rows.length - 1) + '）';
    wrap.appendChild(el('div', 'fp-table-note', '表格仅显示前 500 行（共 ' + (rows.length - 1) + '）'));
  }
  return wrap;
}
function fpFormatLabel(ext) {
  if (FP_CODE_EXTS.has(ext)) return ext.toUpperCase();
  if (FP_DATA_EXTS.has(ext)) return ext.toUpperCase();
  if (ext === 'csv' || ext === 'tsv') return ext.toUpperCase() + ' 表格';
  return ext ? ext.toUpperCase() : '文本';
}
async function previewFile(path) {
  collapsePreview();
  const pv = $('filePreview');
  pv.classList.remove('hidden');
  $('explorer').classList.add('preview-open');
  document.body.classList.add('preview-open');
  syncPanelWidth();
  selectFileTreeRow(path);
  $('fpPath').textContent = path;
  $('fpPath').title = path;
  $('fpNote').textContent = '';
  const pre = $('fpBody'), rich = $('fpRich'), tog = $('fpToggle');
  pre.textContent = '加载中…'; pre.classList.remove('hidden'); pre.scrollTop = 0;
  rich.classList.add('hidden'); rich.textContent = ''; rich.scrollTop = 0;
  tog.classList.add('hidden');
  fpState = { path, kind: 'text', content: null, note: '', showSource: false };
  const ext = fpExt(path);
  const base = fpBase(path);
  const namedFormat = ['dockerfile', 'makefile', 'gemfile', 'rake', 'gitignore', 'gitattributes',
    'npmrc', 'editorconfig'].includes(base) ? base : ext;
  const textCap = 1000000;
  const rawUrl = '/api/files/raw?session_id=' + S.id + '&path=' + encodeURIComponent(path);
  if (FP_IMG_EXTS.includes(ext)) {
    fpState.kind = 'image';
    pre.classList.add('hidden'); rich.classList.remove('hidden');
    const img = el('img', 'fp-img');
    img.alt = path;
    img.onload = () => { if (fpState && fpState.path === path) $('fpNote').textContent = ext.toUpperCase() + ' · ' + img.naturalWidth + '×' + img.naturalHeight; };
    img.onerror = () => { rich.textContent = ''; $('fpNote').textContent = '预览失败：图片无法加载（不存在/越界/超过 10MB）'; };
    img.src = rawUrl;
    rich.appendChild(img);
    return;
  }
  if (ext === 'pdf') {
    fpState.kind = 'pdf';
    pre.classList.add('hidden'); rich.classList.remove('hidden');
    const fr = el('iframe', 'fp-frame');
    fr.src = rawUrl; fr.title = path;
    rich.appendChild(fr);
    $('fpNote').textContent = 'PDF · 浏览器内置阅读器渲染（≤10MB）';
    return;
  }
  try {
    const r = await api('/files/content?session_id=' + S.id + '&path=' + encodeURIComponent(path) + '&cap=1000000');
    if (!fpState || fpState.path !== path) return;
    fpState.content = r.content;
    fpState.note = (r.truncated
      ? '已截断：仅前 ' + fmtBytes(textCap) + '（共 ' + fmtBytes(r.bytes) + '）'
      : fmtBytes(r.bytes)) + ' · ' + fpFormatLabel(namedFormat);
    if (namedFormat === 'md' || namedFormat === 'markdown') { fpState.kind = 'md'; fpRenderRich(false); }
    else if (namedFormat === 'html' || namedFormat === 'htm') { fpState.kind = 'html'; fpRenderRich(false); }
    else if (namedFormat === 'csv' || namedFormat === 'tsv') {
      fpState.kind = 'table'; fpState.delimiter = namedFormat === 'csv' ? ',' : '\t'; fpRenderRich(false);
    } else if (namedFormat === 'json' || namedFormat === 'jsonc') {
      fpState.kind = 'code'; fpState.ext = 'json';
      if (namedFormat === 'json') {
        try { fpState.content = JSON.stringify(JSON.parse(r.content), null, 2); }
        catch (e) { fpState.note += ' · JSON 格式错误，按原文高亮'; }
      }
      fpRenderRich(false);
    } else if (FP_CODE_EXTS.has(namedFormat) || FP_DATA_EXTS.has(namedFormat)) {
      fpState.kind = 'code'; fpState.ext = namedFormat; fpRenderRich(false);
    } else {
      fpSetPlainPre(pre, r.content);
      pre.classList.remove('hidden'); rich.classList.add('hidden');
      $('fpNote').textContent = fpState.note + ' · ' + r.content.split('\n').length + ' 行';
    }
  } catch (e) {
    if (!fpState || fpState.path !== path) return;
    pre.textContent = '';
    $('fpNote').textContent = '预览失败：' + e.message;
  }
}
/* 行号栏与正文同屏滚动；横向滚动时吸附左侧，便于对照相同行号 */
function fpGutter(count) {
  if (count <= 0) return null;
  const g = el('span', 'fp-gutter');
  g.setAttribute('aria-hidden', 'true');
  g.textContent = Array.from({ length: count }, (_, i) => i + 1).join('\n');
  return g;
}
function fpSetPlainPre(pre, text) {
  pre.textContent = '';
  const gutter = fpGutter(diffTextLines(text).length);
  if (gutter) pre.appendChild(gutter);
  pre.appendChild(el('code', 'fp-plain', text));
}
function fpRenderRich(showSource) {
  const pre = $('fpBody'), rich = $('fpRich'), tog = $('fpToggle');
  fpState.showSource = showSource;
  tog.classList.remove('hidden');
  tog.textContent = showSource ? (fpState.kind === 'md' ? '渲染' : '预览') : '源码';
  if (showSource) {
    rich.classList.add('hidden'); pre.classList.remove('hidden');
    fpSetPlainPre(pre, fpState.content);
  } else {
    pre.classList.add('hidden'); rich.classList.remove('hidden'); rich.textContent = '';
    if (fpState.kind === 'md') {
      const b = el('div', 'body md fp-md');
      b.innerHTML = MD.render(fpState.content);
      MD.bindCopy(b);
      rich.appendChild(b);
    } else if (fpState.kind === 'html') {
      const fr = el('iframe', 'fp-frame');
      fr.setAttribute('sandbox', '');
      fr.srcdoc = fpState.content;
      fr.title = fpState.path;
      rich.appendChild(fr);
    } else if (fpState.kind === 'table') {
      rich.appendChild(fpRenderTable(fpState.content, fpState.delimiter));
    } else {
      const box = el('pre', 'fp-code');
      const gutter = fpGutter(diffTextLines(fpState.content).length);
      if (gutter) box.appendChild(gutter);
      const code = el('code');
      code.innerHTML = fpHighlight(fpState.content, fpState.ext || '');
      box.appendChild(code);
      rich.appendChild(box);
    }
  }
  pre.scrollTop = 0;
  rich.scrollTop = 0;
  $('fpNote').textContent = fpState.note
    + (fpState.kind === 'html' && !showSource ? ' · 沙箱预览（脚本已禁用）' : '');
}
let fileSearchTimer = null;
async function runFileSearch() {
  const q = $('fileSearch').value.trim();
  const box = $('fileTree');
  if (!q) { loadTree(''); return; }
  if (!S.id) { box.textContent = '先进入会话再浏览文件'; return; }
  try {
    const r = await api('/files/search?session_id=' + S.id + '&q=' + encodeURIComponent(q));
    box.textContent = '';
    (r.entries || []).forEach((e) => {
      const row = el('div', 'ft-node');
      row.appendChild(el('span', 'ft-caret', e.dir ? '▸' : ' '));
      row.appendChild(el('span', 'ft-name' + (e.dir ? ' dir' : ''), e.path));
      if (!e.dir) row.appendChild(el('span', 'ft-size', fmtBytes(e.size || 0)));
      row.onclick = () => {
        if (e.dir) { $('fileSearch').value = ''; loadTree(e.path); }
        else previewFile(e.path);
      };
      box.appendChild(row);
    });
    if (!(r.entries || []).length) box.appendChild(el('div', 'mon-empty', '无匹配文件'));
  } catch (e2) { box.textContent = '搜索失败：' + e2.message; }
}

function closeMenus() {
  $('modelMenu').classList.add('hidden');
  $('modeMenu').classList.add('hidden');
  $('gearMenu').classList.add('hidden');
  $('wtMenu').classList.add('hidden');
}

/* ── 隔离工作树 ───────────────────────────────────── */
async function toggleWtMenu() {
  const m = $('wtMenu');
  const willOpen = m.classList.contains('hidden');
  closeMenus();
  if (!willOpen) return;
  m.textContent = '';
  let info = null;
  try { info = await api('/sessions/' + S.id + '/worktree'); } catch (e) { /* 读取失败只显示占位 */ }
  m.appendChild(el('div', 'gear-title', '隔离工作树'));
  const enabled = info && info.enabled;
  const note = !enabled ? '当前会话未启用隔离'
    : '分支 ' + info.branch + ' · ' + (info.dirty ? '有未提交改动' : '无未提交改动')
      + ' · 未合并提交 ' + (info.unmerged_commits == null ? '?' : info.unmerged_commits);
  m.appendChild(el('div', 'gear-note', note));
  if (enabled) {
    const merge = el('button', 'pick-item');
    merge.appendChild(el('span', 'pick-name', '合并到主工作区'));
    merge.onclick = () => { closeMenus(); worktreeMerge(); };
    const discard = el('button', 'pick-item');
    discard.appendChild(el('span', 'pick-name', '丢弃工作树…'));
    discard.onclick = () => { closeMenus(); worktreeDiscard(); };
    m.appendChild(merge);
    m.appendChild(discard);
  }
  m.classList.remove('hidden');
}

async function worktreeMerge() {
  try {
    const r = await api('/sessions/' + S.id + '/worktree/merge', {
      method: 'POST', body: JSON.stringify({ message: 'codeagent: 会话 ' + S.id + ' 变更' })
    });
    const extra = r.conflicts && r.conflicts.length ? ' 冲突文件：' + r.conflicts.join(', ') : '';
    row(r.ok ? 'ok' : 'warn', '工作树合并', (r.message || '') + extra);
  } catch (e) { row('error', '工作树合并失败', e.message); }
}

async function worktreeDiscard() {
  let info = null;
  try { info = await api('/sessions/' + S.id + '/worktree'); } catch (e) { /* 保持二次确认 */ }
  const risky = info && (info.dirty || (info.unmerged_commits || 0) > 0);
  if (risky && !confirm('工作树有未提交改动或未合并提交，丢弃后不可恢复。确认丢弃？')) return;
  try {
    const r = await api('/sessions/' + S.id + '/worktree/discard', {
      method: 'POST', body: JSON.stringify({ force: true })
    });
    row(r.ok ? 'ok' : 'warn', '工作树丢弃', r.message || '');
    $('wtBtn').classList.add('hidden');
    S.isolated = false;
  } catch (e) { row('error', '工作树丢弃失败', e.message); }
}
async function toggleModelMenu() {
  const m = $('modelMenu');
  const willOpen = m.classList.contains('hidden');
  closeMenus();
  if (!willOpen) return;
  m.textContent = '';
  try {
    const r = await api('/models');
    S.models = r.models || [];
  } catch (e) { S.models = []; }
  const autoItem = el('button', 'pick-item' + (S.pendingModel === 'auto' ? ' active' : ''));
  autoItem.appendChild(el('span', 'pick-name', 'auto'));
  autoItem.appendChild(el('span', 'pick-tag', '自动路由 · 按任务成本与能力选型'));
  autoItem.onclick = () => { closeMenus(); runCommand('/model auto'); };
  m.appendChild(autoItem);
  if (!S.models.length) m.appendChild(el('div', 'pick-empty', '尚未配置模型 · 请在 ⚙ 设置中添加'));
  S.models.forEach((mo) => {
    const unavailable = mo.key_configured === false;
    const it = el('button', 'pick-item' + (mo.name === S.pendingModel ? ' active' : '')
      + (unavailable ? ' is-unavailable' : ''));
    it.appendChild(el('span', 'pick-name', mo.name));
    const tags = [];
    if (mo.vision) tags.push('视觉');
    if (unavailable) tags.push('未配 Key · 不可用');
    if (tags.length) it.appendChild(el('span', 'pick-tag', tags.join(' · ')));
    if (unavailable) {
      it.disabled = true;
      it.title = '未配置 API Key，暂不可用；请到 ⚙ 设置里配置 Key 或改选其他模型';
    } else {
      it.onclick = () => { closeMenus(); runCommand('/model ' + mo.name); };
    }
    m.appendChild(it);
  });
  const manage = el('button', 'pick-item pick-manage');
  manage.appendChild(el('span', 'pick-name', '⚙ 管理模型…'));
  manage.onclick = () => { closeMenus(); toggleGear(); };
  m.appendChild(manage);
  m.classList.remove('hidden');
}
function toggleModeMenu() {
  const m = $('modeMenu');
  const willOpen = m.classList.contains('hidden');
  closeMenus();
  if (!willOpen) return;
  m.textContent = '';
  [['ASK', '写操作/命令兜底询问'], ['AUTO', '免兜底询问（deny 与高危仍生效）'],
   ['READ_ONLY', '只读，禁写与命令'], ['PLAN', '只规划，禁写与命令']].forEach(([v, d]) => {
    const it = el('button', 'pick-item' + (v === S.pendingMode ? ' active' : ''));
    it.appendChild(el('span', 'pick-name', v));
    it.appendChild(el('span', 'pick-tag', d));
    it.onclick = () => { closeMenus(); runCommand('/mode ' + v); };
    m.appendChild(it);
  });
  m.classList.remove('hidden');
}

/* ── 设置功能菜单 ───────────────────────────────── */
async function modelSection(g) {
  const sec = el('div', 'gear-sec');
  sec.appendChild(el('div', 'gear-label', '模型配置（自定义 OpenAI 兼容模型）'));
  let data;
  try { data = await api('/models' + (S.id ? '?session_id=' + encodeURIComponent(S.id) : '')); S.models = data.models || []; }
  catch (e) { sec.appendChild(el('div', 'gear-mini', '模型加载失败：' + e.message)); g.appendChild(sec); return; }
  if (data.auto) {
    const a = data.auto;
    sec.appendChild(el('div', 'gear-mini', 'auto 路由：能力档=' + (a.strong || 'local-stub')
      + ' · 默认=' + (a.default || 'local-stub')
      + (a.spent != null ? ' · 已花 ' + Number(a.spent).toFixed(4) : '')));
    const work = a.work || a.plan;
    if (work) {
      sec.appendChild(el('div', 'gear-mini', '当前选择：' + (work.model || '默认') + ' — ' + (work.reason || '')
        + (work.fallbacks && work.fallbacks.length ? ' · 备选 ' + work.fallbacks.join(' → ') : '')));
    } else if (a.note) {
      sec.appendChild(el('div', 'gear-mini', a.note));
    }
  }

  const listBox = el('div', 'model-list');
  const form = el('div', 'model-form hidden');
  const fName = el('input', 'gear-input'); fName.placeholder = '名称（字母数字 _-）';
  const fUrl = el('input', 'gear-input'); fUrl.placeholder = 'base_url（https://…/v1）';
  const fWin = el('input', 'gear-input'); fWin.type = 'number'; fWin.placeholder = 'context_window（默认 128000）';
  const fEnv = el('input', 'gear-input'); fEnv.placeholder = 'api_key_env（默认 CODEAGENT_API_KEY）';
  const fVis = el('input'); fVis.type = 'checkbox';
  const mkRow = (label, node) => { const r = el('div', 'gear-row'); r.appendChild(el('span', 'gear-mini model-flabel', label)); r.appendChild(node); return r; };
  form.appendChild(mkRow('名称', fName));
  form.appendChild(mkRow('地址', fUrl));
  form.appendChild(mkRow('窗口', fWin));
  form.appendChild(mkRow('Key env', fEnv));
  const visRow = el('div', 'gear-row'); visRow.appendChild(el('span', 'gear-mini model-flabel', '视觉')); visRow.appendChild(fVis);
  form.appendChild(visRow);
  const formBtns = el('div', 'gear-row');
  const save = el('button', 'ghost mini', '保存');
  const cancel = el('button', 'ghost mini', '取消');
  formBtns.append(save, cancel);
  form.appendChild(formBtns);

  const openForm = (mo) => {
    form.classList.remove('hidden');
    fName.value = mo ? mo.name : '';
    fName.disabled = !!mo;
    fUrl.value = mo ? (mo.base_url || '') : '';
    fWin.value = mo && mo.context_window ? mo.context_window : '';
    fEnv.value = mo ? (mo.api_key_env || '') : '';
    fVis.checked = !!(mo && mo.vision);
    (mo ? fUrl : fName).focus();
  };
  cancel.onclick = () => form.classList.add('hidden');
  save.onclick = async () => {
    const body = {
      name: fName.value.trim(), base_url: fUrl.value.trim(),
      context_window: fWin.value ? Number(fWin.value) : 128000,
      api_key_env: fEnv.value.trim() || 'CODEAGENT_API_KEY', vision: fVis.checked
    };
    try {
      const r = await api('/models', { method: 'POST', body: JSON.stringify(body) });
      S.models = r.models || [];
      form.classList.add('hidden');
      renderList();
      row('system', '模型配置', '已保存模型 ' + body.name);
    } catch (e) { row('error', '模型保存失败', e.message); }
  };

  const renderList = () => {
    listBox.textContent = '';
    if (!S.models.length) listBox.appendChild(el('div', 'gear-mini', '尚未配置模型'));
    S.models.forEach((mo) => {
      const r = el('div', 'gear-row model-row');
      const sym = mo.price_currency === 'USD' ? '$' : '¥';
      const priceBit = mo.input_price != null
        ? ' · ' + sym + mo.input_price + ' / ' + sym + mo.output_price + '（每百万 token）'
        : ' · 未定价';
      const info = el('span', 'model-info', mo.name + ' · ' + (mo.context_window || '?')
        + (mo.vision ? ' · 视觉' : '') + priceBit + (mo.key_configured === false ? ' · 未配Key' : ''));
      info.title = mo.base_url || '';
      r.appendChild(info);
      const ed = el('button', 'ghost mini', '编辑');
      ed.onclick = () => openForm(mo);
      const del = el('button', 'ghost mini', '删除');
      del.onclick = async () => {
        if (!confirm('删除模型 ' + mo.name + '？')) return;
        try {
          const r2 = await api('/models/' + encodeURIComponent(mo.name), { method: 'DELETE' });
          S.models = r2.models || [];
          renderList();
          row('system', '模型配置', '已删除模型 ' + mo.name);
        } catch (e) { row('error', '模型删除失败', e.message); }
      };
      r.append(ed, del);
      listBox.appendChild(r);
    });
  };

  const addBtn = el('button', 'ghost mini', '＋ 添加模型');
  addBtn.onclick = () => openForm(null);
  sec.appendChild(listBox);
  sec.appendChild(addBtn);
  sec.appendChild(form);
  sec.appendChild(el('div', 'gear-mini', '密钥不入界面：写入 ' + (data.key_dir || '~/.config/code-agent')
    + '/<名称>.key（chmod 600）或设置对应环境变量。'));
  g.appendChild(sec);
  renderList();
}

/* ── MCP 服务器管理（界面化增删改 + 热加载） ─────── */
async function mcpSection(g, gs) {
  const sec = el('div', 'gear-sec');
  sec.appendChild(el('div', 'gear-label', 'MCP 服务器'));
  let st;
  try { st = await api('/mcp'); }
  catch (e) { sec.appendChild(el('div', 'gear-mini', 'MCP 加载失败：' + e.message)); g.appendChild(sec); return; }
  const userCfg = (gs && gs.user && gs.user.mcpServers) || {};
  const listBox = el('div', 'model-list');
  const form = el('div', 'model-form hidden');
  const fName = el('input', 'gear-input'); fName.placeholder = '名称（字母数字 _-）';
  const fCmd = el('input', 'gear-input'); fCmd.placeholder = 'command（stdio 必填，与 url 二选一）';
  const fArgs = el('textarea', 'gear-ta'); fArgs.rows = 2; fArgs.placeholder = 'args：每行一个';
  const fUrl = el('input', 'gear-input'); fUrl.placeholder = 'url（streamable-http 必填）';
  const fEnv = el('textarea', 'gear-ta'); fEnv.rows = 2; fEnv.placeholder = 'env：JSON 对象，可空';
  const fDis = el('input'); fDis.type = 'checkbox';
  const mkRow = (label, node) => { const r = el('div', 'gear-row'); r.appendChild(el('span', 'gear-mini model-flabel', label)); r.appendChild(node); return r; };
  form.appendChild(mkRow('名称', fName));
  form.appendChild(mkRow('command', fCmd));
  form.appendChild(mkRow('args', fArgs));
  form.appendChild(mkRow('url', fUrl));
  form.appendChild(mkRow('env', fEnv));
  const disRow = el('div', 'gear-row'); disRow.appendChild(el('span', 'gear-mini model-flabel', '禁用')); disRow.appendChild(fDis);
  form.appendChild(disRow);
  const btns = el('div', 'gear-row');
  const save = el('button', 'ghost mini', '保存并连接');
  const cancel = el('button', 'ghost mini', '取消');
  btns.append(save, cancel);
  form.appendChild(btns);
  cancel.onclick = () => form.classList.add('hidden');

  const renderList = () => {
    listBox.textContent = '';
    const servers = st.servers || [];
    if (!servers.length) listBox.appendChild(el('div', 'gear-mini', '尚未配置 MCP server'));
    servers.forEach((sv) => {
      const name = sv.name || sv.server;
      const r = el('div', 'gear-row model-row');
      const info = el('span', 'model-info', name + ' · ' + (sv.state || '?') + ' · 工具 ' + (sv.tools != null ? sv.tools : '?'));
      info.title = sv.error || '';
      r.appendChild(info);
      const rc = el('button', 'ghost mini', '重连');
      rc.onclick = async () => {
        try { await api('/mcp/' + encodeURIComponent(name) + '/reconnect', { method: 'POST' }); st = await api('/mcp'); renderList(); }
        catch (e) { row('error', '重连失败', e.message); }
      };
      const ed = el('button', 'ghost mini', '编辑');
      ed.onclick = () => openForm(name);
      const del = el('button', 'ghost mini', '删除');
      if (!userCfg[name]) { del.disabled = true; del.title = '项目级配置不可在界面删除'; }
      del.onclick = async () => {
        if (!confirm('删除 MCP server ' + name + '？')) return;
        try {
          await api('/mcp/' + encodeURIComponent(name), { method: 'DELETE' });
          st = await api('/mcp');
          delete userCfg[name];
          renderList();
          row('system', 'MCP', '已删除 ' + name);
        } catch (e) { row('error', 'MCP 删除失败', e.message); }
      };
      r.append(rc, ed, del);
      listBox.appendChild(r);
    });
  };
  const openForm = (name) => {
    form.classList.remove('hidden');
    const c = name ? (userCfg[name] || {}) : {};
    fName.value = name || '';
    fName.disabled = !!name;
    fCmd.value = c.command || '';
    fArgs.value = (c.args || []).join('\n');
    fUrl.value = c.url || '';
    fEnv.value = c.env ? JSON.stringify(c.env, null, 2) : '';
    fDis.checked = !!c.disabled;
    (name ? fCmd : fName).focus();
  };
  save.onclick = async () => {
    const name = fName.value.trim();
    const config = {};
    if (fCmd.value.trim()) {
      config.command = fCmd.value.trim();
      config.args = fArgs.value.split('\n').map((x) => x.trim()).filter(Boolean);
    } else if (fUrl.value.trim()) {
      config.url = fUrl.value.trim();
      config.transport = 'streamable-http';
    } else {
      row('error', 'MCP 保存失败', 'command 与 url 必填其一'); return;
    }
    if (fEnv.value.trim()) {
      try { config.env = JSON.parse(fEnv.value); }
      catch (e) { row('error', 'MCP 保存失败', 'env 不是合法 JSON'); return; }
    }
    if (fDis.checked) config.disabled = true;
    try {
      const r = await api('/mcp', { method: 'POST', body: JSON.stringify({ name, config }) });
      userCfg[name] = config;
      st = await api('/mcp');
      form.classList.add('hidden');
      renderList();
      row('system', 'MCP', '已保存 ' + name + ' · ' + r.state + (r.error ? ' · ' + r.error : ' · 工具 ' + r.tool_count));
    } catch (e) { row('error', 'MCP 保存失败', e.message); }
  };
  const addBtn = el('button', 'ghost mini', '＋ 添加 server');
  addBtn.onclick = () => openForm(null);
  sec.appendChild(listBox);
  sec.appendChild(addBtn);
  sec.appendChild(form);
  sec.appendChild(el('div', 'gear-mini', '写入用户级 settings.json 的 mcpServers 段并热加载；stdio 用 command，远程用 url（streamable-http）。'));
  g.appendChild(sec);
  renderList();
}

/* ── 压缩 / 向量索引 全局设置 ───────────────────── */
async function tuningSection(g, gs) {
  const merged = (gs && gs.merged) || {};
  const compact = merged.compact || {};
  const index = merged.index || {};
  const embedding = merged.embedding || {};
  const sec = el('div', 'gear-sec');
  sec.appendChild(el('div', 'gear-label', '上下文压缩'));
  const en = el('input'); en.type = 'checkbox'; en.checked = compact.enabled !== false;
  const enRow = el('div', 'gear-row');
  enRow.append(el('span', 'gear-mini', '自动压缩'), en);
  sec.appendChild(enRow);
  const ev = el('input', 'gear-input'); ev.type = 'number'; ev.step = '0.05'; ev.placeholder = 'evict_ratio 0.5~0.95';
  ev.value = compact.evict_ratio != null ? compact.evict_ratio : '';
  const su = el('input', 'gear-input'); su.type = 'number'; su.step = '0.05'; su.placeholder = 'summary_ratio 0.5~0.95';
  su.value = compact.summary_ratio != null ? compact.summary_ratio : '';
  const r2 = el('div', 'gear-row');
  r2.append(el('span', 'gear-mini', '驱逐'), ev, el('span', 'gear-mini', '摘要'), su);
  sec.appendChild(r2);
  const saveC = el('button', 'ghost mini', '保存压缩设置');
  saveC.onclick = async () => {
    const c = { enabled: en.checked };
    if (ev.value !== '') c.evict_ratio = Number(ev.value);
    if (su.value !== '') c.summary_ratio = Number(su.value);
    try {
      await api('/settings', { method: 'POST', body: JSON.stringify({ compact: c }) });
      row('system', '设置', '压缩设置已更新（手动 /compact 不受开关影响）');
    } catch (e) { row('error', '设置失败', e.message); }
  };
  sec.appendChild(saveC);
  sec.appendChild(el('div', 'gear-mini', '阈值留空用默认；增量摘要自动合并上一轮摘要。'));
  g.appendChild(sec);

  const sec2 = el('div', 'gear-sec');
  sec2.appendChild(el('div', 'gear-label', '向量索引 / 语义检索'));
  const ien = el('input'); ien.type = 'checkbox'; ien.checked = index.enabled !== false;
  const iRow = el('div', 'gear-row');
  iRow.append(el('span', 'gear-mini', '启用索引'), ien);
  sec2.appendChild(iRow);
  const emb = el('select', 'gear-select');
  [['auto', 'auto（配了远程用远程，否则本地）'], ['local', 'local（确定性 TF-IDF）'], ['remote', 'remote（OpenAI 兼容 embeddings）']]
    .forEach(([v, t]) => { const o = el('option', null, t); o.value = v; emb.appendChild(o); });
  emb.value = index.embedder || 'auto';
  sec2.appendChild(mkRow2('embedder', emb));
  const em = el('input', 'gear-input'); em.placeholder = 'embedding model（如 text-embedding-3-small）';
  em.value = embedding.model || '';
  const eu = el('input', 'gear-input'); eu.placeholder = 'embedding base_url（https://…/v1）';
  eu.value = embedding.base_url || '';
  const ek = el('input', 'gear-input'); ek.placeholder = 'api_key_env（默认 OPENAI_API_KEY）';
  ek.value = embedding.api_key_env || '';
  const eb = el('input', 'gear-input'); eb.placeholder = 'batch_size（默认 64；DashScope 上限 10）';
  eb.value = embedding.batch_size == null ? '' : String(embedding.batch_size);
  sec2.appendChild(mkRow2('model', em));
  sec2.appendChild(mkRow2('base_url', eu));
  sec2.appendChild(mkRow2('key env', ek));
  sec2.appendChild(mkRow2('batch_size', eb));
  const saveI = el('button', 'ghost mini', '保存索引设置');
  saveI.onclick = async () => {
    const body = { index: { enabled: ien.checked, embedder: emb.value } };
    const e = {};
    if (em.value.trim()) e.model = em.value.trim();
    if (eu.value.trim()) e.base_url = eu.value.trim();
    if (ek.value.trim()) e.api_key_env = ek.value.trim();
    const bn = Number(eb.value.trim());
    if (eb.value.trim() && Number.isFinite(bn) && bn >= 1) e.batch_size = Math.min(256, Math.round(bn));
    if (Object.keys(e).length) body.embedding = e;
    try {
      await api('/settings', { method: 'POST', body: JSON.stringify(body) });
      row('system', '设置', '索引设置已更新（下次检索生效）');
      loadIdx();
    } catch (e2) { row('error', '设置失败', e2.message); }
  };
  sec2.appendChild(saveI);
  const idxLine = el('div', 'gear-mini', '索引状态：读取中…');
  const rebuild = el('button', 'ghost mini', '立即重建索引');
  const idxRow = el('div', 'gear-row');
  idxRow.appendChild(rebuild);
  sec2.appendChild(idxRow);
  sec2.appendChild(idxLine);
  const wsQuery = () => (S.id ? '?session_id=' + encodeURIComponent(S.id) : '');
  const idxText = (r, prefix) => prefix + (r.enabled ? '启用' : '关闭')
    + ' · embedder=' + (r.embedder || '未建')
    + ' · ' + (r.files || 0) + ' 文件 / ' + (r.chunks || 0) + ' chunks'
    + (r.built_at ? ' · 构建 ' + r.built_at : '')
    + (r.note ? ' · ' + r.note : '');
  async function loadIdx() {
    try { idxLine.textContent = idxText(await api('/index/status' + wsQuery()), '索引状态：'); }
    catch (e) { idxLine.textContent = '索引状态读取失败：' + e.message; }
  }
  rebuild.onclick = async () => {
    rebuild.disabled = true;
    idxLine.textContent = '重建中…（大仓库可能需要几十秒）';
    try {
      const r = await api('/index/refresh', { method: 'POST', body: JSON.stringify(S.id ? { session_id: S.id } : {}) });
      idxLine.textContent = idxText(r, '索引已刷新：');
    } catch (e) { idxLine.textContent = '重建失败：' + e.message; }
    rebuild.disabled = false;
  };
  loadIdx();
  sec2.appendChild(el('div', 'gear-mini', '未配远程端点时自动本地 TF-IDF 兜底；检索为向量+字面混合召回。'));
  g.appendChild(sec2);

  const secWiki = el('div', 'gear-sec');
  secWiki.appendChild(el('div', 'gear-label', '代码库百科 / LSP'));
  const wikiLine = el('div', 'gear-mini', '百科：读取中…');
  const lspLine = el('div', 'gear-mini', 'LSP：读取中…');
  secWiki.append(wikiLine, lspLine);
  g.appendChild(secWiki);
  (async () => {
    try {
      const w = await api('/wiki' + wsQuery());
      wikiLine.textContent = '百科：' + (w.exists
        ? '已生成 · ' + (w.bytes || 0) + ' 字节 · ' + (w.age_hours != null ? w.age_hours + ' 小时前' : '')
        : '未生成') + (w.plan_exists ? ' · 有 wiki-plan' : '') + (w.hint ? ' · ' + w.hint : '');
    } catch (e) { wikiLine.textContent = '百科状态读取失败：' + e.message; }
    try {
      const l = await api('/lsp/status' + wsQuery());
      lspLine.textContent = 'LSP：' + ((l.servers || []).length
        ? l.servers.map((s) => s.name + '(' + s.source + (s.running ? '·运行中' : '') + ')').join('、')
        : (l.hint || '无可用服务'));
    } catch (e) { lspLine.textContent = 'LSP 状态读取失败：' + e.message; }
  })();
}
function mkRow2(label, node) {
  const r = el('div', 'gear-row');
  r.appendChild(el('span', 'gear-mini model-flabel', label));
  r.appendChild(node);
  return r;
}

async function toggleGear() {
  const g = $('gearMenu');
  const willOpen = g.classList.contains('hidden');
  closeMenus();
  if (!willOpen) return;
  g.textContent = '';
  g.appendChild(el('div', 'gear-title', '设置'));
  await modelSection(g);
  let gs = null;
  try { gs = await api('/settings'); } catch (e) { /* 全局设置读取失败不阻断其余段 */ }
  await mcpSection(g, gs);
  await tuningSection(g, gs);
  if (!S.id) {
    g.appendChild(el('div', 'gear-note', '会话设置需先开始会话。'));
    g.classList.remove('hidden');
    return;
  }
  let cfg;
  try { cfg = await api('/sessions/' + S.id + '/settings'); }
  catch (e) { g.appendChild(el('div', 'pick-empty', '设置加载失败：' + e.message)); g.classList.remove('hidden'); return; }

  g.appendChild(el('div', 'gear-title', '会话设置'));

  // 审批超时
  const sec1 = el('div', 'gear-sec');
  sec1.appendChild(el('div', 'gear-label', '审批超时' + (cfg.approval_timeout_overridden ? '（已覆盖）' : '（默认）')));
  const sel = el('select', 'gear-select');
  const presets = [[cfg.approval_timeout_default_ms, '默认 ' + Math.round(cfg.approval_timeout_default_ms / 1000) + 's'],
    [30000, '30s'], [60000, '60s'], [120000, '120s'], [300000, '300s'], [600000, '600s']];
  presets.forEach(([v, t]) => { const o = el('option', null, t); o.value = v; sel.appendChild(o); });
  sel.value = String(cfg.approval_timeout_ms);
  sel.onchange = async () => {
    const v = Number(sel.value);
    const body = { approval_timeout_ms: v === cfg.approval_timeout_default_ms ? null : v };
    try { await api('/sessions/' + S.id + '/settings', { method: 'POST', body: JSON.stringify(body) }); row('system', '设置', '审批超时已更新'); }
    catch (e) { row('error', '设置失败', e.message); }
  };
  sec1.appendChild(sel);
  g.appendChild(sec1);

  const secRounds = el('div', 'gear-sec');
  secRounds.appendChild(el('div', 'gear-label', '本轮轮次上限' + (cfg.max_rounds_overridden ? '（已覆盖）' : '（默认）')));
  const rounds = el('input', 'gear-input');
  rounds.type = 'number'; rounds.min = '20'; rounds.max = '1000'; rounds.step = '1'; rounds.value = cfg.max_rounds;
  const roundsRow = el('div', 'gear-row');
  roundsRow.append(el('span', 'gear-mini', '轮'), rounds, el('span', 'gear-mini', '20–1000'));
  secRounds.appendChild(roundsRow);
  const saveRounds = el('button', 'ghost mini', '保存轮次上限');
  saveRounds.onclick = async () => {
    const value = Number(rounds.value);
    if (!Number.isInteger(value) || value < 20 || value > 1000) {
      row('error', '设置失败', '轮次上限需为 20–1000 的整数');
      return;
    }
    try {
      await api('/sessions/' + S.id + '/settings', { method: 'POST', body: JSON.stringify({ max_rounds: value }) });
      row('system', '设置', '轮次上限已更新为 ' + value + '（下一轮生效，70% 预警）');
    } catch (e) { row('error', '设置失败', e.message); }
  };
  const resetRounds = el('button', 'ghost mini', '恢复默认');
  resetRounds.onclick = async () => {
    try {
      const r = await api('/sessions/' + S.id + '/settings', { method: 'POST', body: JSON.stringify({ max_rounds: null }) });
      rounds.value = r.max_rounds;
      row('system', '设置', '轮次上限已恢复默认 ' + r.max_rounds + '（下一轮生效）');
    } catch (e) { row('error', '设置失败', e.message); }
  };
  const roundsActions = el('div', 'gear-row');
  roundsActions.append(saveRounds, resetRounds);
  secRounds.appendChild(roundsActions);
  secRounds.appendChild(el('div', 'gear-mini', '默认 ' + cfg.max_rounds_default + ' 轮；达到 70% 提前预警，连续失败熔断与金额提醒/时间硬闸不受影响。'));
  g.appendChild(secRounds);

  // 金额：整元提醒 + 可选硬闸
  const sec2 = el('div', 'gear-sec');
  sec2.appendChild(el('div', 'gear-label', '金额（每满 ¥1 自动提醒，不中断；硬闸 0 = 关闭）'));
  const hard = el('input', 'gear-input'); hard.type = 'number'; hard.step = '0.0001'; hard.value = cfg.hard_cost;
  const row2 = el('div', 'gear-row');
  row2.append(el('span', 'gear-mini', '硬闸'), hard);
  sec2.appendChild(row2);
  const saveCost = el('button', 'ghost mini', '保存硬闸');
  saveCost.onclick = async () => {
    try {
      await api('/sessions/' + S.id + '/settings', { method: 'POST', body: JSON.stringify({ hard_cost: Number(hard.value) }) });
      row('system', '设置', '金额硬闸已更新（0 = 关闭）'); refresh();
    } catch (e) { row('error', '设置失败', e.message); }
  };
  sec2.appendChild(saveCost);
  g.appendChild(sec2);

  // 权限规则
  const sec3 = el('div', 'gear-sec');
  sec3.appendChild(el('div', 'gear-label', '权限规则（每行一条，如 Bash(rm:*)）'));
  const mk = (label, val) => {
    sec3.appendChild(el('div', 'gear-mini', label));
    const ta = el('textarea', 'gear-ta'); ta.rows = 2; ta.value = (val || []).join('\n');
    sec3.appendChild(ta);
    return ta;
  };
  const allow = mk('Allow', cfg.allow_rules);
  const ask = mk('Ask', cfg.ask_rules);
  const deny = mk('Deny', cfg.deny_rules);
  const saveRules = el('button', 'ghost mini', '保存规则');
  saveRules.onclick = async () => {
    const lines = (t) => t.value.split('\n').map((x) => x.trim()).filter(Boolean);
    try {
      await api('/sessions/' + S.id + '/settings', { method: 'POST', body: JSON.stringify({ allow_rules: lines(allow), ask_rules: lines(ask), deny_rules: lines(deny) }) });
      row('system', '设置', '权限规则已更新（本会话生效）');
    } catch (e) { row('error', '设置失败', e.message); }
  };
  sec3.appendChild(saveRules);
  g.appendChild(sec3);

  const note = el('div', 'gear-note', '模型与权限模式用输入区下拉切换（模式升权需审批）。headless=' + cfg.headless + '。');
  g.appendChild(note);
  g.classList.remove('hidden');
}

/* ── 欢迎页 ─────────────────────────────────────── */
function hideWelcome() {
  const w = $('welcome');
  if (w && !w.classList.contains('hidden')) w.classList.add('hidden');
}
function showWelcome() { $('welcome').classList.remove('hidden'); }

/* ── 补全 ───────────────────────────────────────── */
function hideSuggest() {
  suggest.className = 'suggest hidden';
  suggest.textContent = '';
  S.sugItems = [];
  S.sugKind = null;
}
function showSuggest(kind, items) {
  S.sugKind = kind;
  S.sugItems = items;
  S.sugIdx = 0;
  suggest.textContent = '';
  items.forEach((it, i) => {
    const n = el('div', 'item' + (i === 0 ? ' sel' : ''));
    n.appendChild(el('span', 'k', it.key));
    n.appendChild(el('span', 'd', it.desc || ''));
    n.onmousedown = (ev) => { ev.preventDefault(); S.sugIdx = i; applySuggest(); };
    suggest.appendChild(n);
  });
  suggest.className = 'suggest';
}
function moveSuggest(d) {
  if (!S.sugItems.length) return;
  S.sugIdx = (S.sugIdx + d + S.sugItems.length) % S.sugItems.length;
  [...suggest.children].forEach((c, i) => c.className = 'item' + (i === S.sugIdx ? ' sel' : ''));
  suggest.children[S.sugIdx].scrollIntoView({ block: 'nearest' });
}
function applySuggest() {
  const it = S.sugItems[S.sugIdx];
  if (!it) return;
  const v = input.value;
  if (S.sugKind === 'slash') {
    input.value = '/' + it.key + (it.hint ? ' ' : '');
  } else {
    const at = v.lastIndexOf('@');
    input.value = v.slice(0, at + 1) + it.key + (it.key.endsWith('/') ? '' : ' ');
  }
  hideSuggest();
  autoGrow();
  input.focus();
  if (S.sugKind === 'at' && it.key.endsWith('/')) triggerSuggest();
}
async function triggerSuggest() {
  const v = input.value;
  if (v.startsWith('/') && !v.includes(' ')) {
    const q = v.slice(1);
    const items = S.commands.filter((c) => c.name.startsWith(q)).map((c) => ({
      key: c.name, desc: c.description + '（' + (c.kind === 'CONTROL' ? '控制类' : '提示类') + '）',
      hint: c.argument_hint
    }));
    items.length ? showSuggest('slash', items) : hideSuggest();
    return;
  }
  const at = v.lastIndexOf('@');
  if (at >= 0 && !/\s/.test(v.slice(at + 1))) {
    const prefix = v.slice(at + 1);
    try {
      const r = await api('/files?session_id=' + S.id + '&prefix=' + encodeURIComponent(prefix));
      const items = (r.entries || []).slice(0, 40).map((e) => ({ key: e, desc: '' }));
      items.length ? showSuggest('at', items) : hideSuggest();
    } catch (e) { hideSuggest(); }
    return;
  }
  hideSuggest();
}

/* ── 输入事件 ───────────────────────────────────── */
input.addEventListener('input', () => { autoGrow(); triggerSuggest(); });
input.addEventListener('keydown', (ev) => {
  // 输入法组合中的 Enter/Esc 是候选确认与取消，不能当作发送/中断
  if (ev.isComposing || ev.keyCode === 229) return;
  if (S.sugItems.length) {
    if (ev.key === 'ArrowDown') { ev.preventDefault(); moveSuggest(1); return; }
    if (ev.key === 'ArrowUp') { ev.preventDefault(); moveSuggest(-1); return; }
    if (ev.key === 'Tab' || (ev.key === 'Enter' && !ev.shiftKey)) { ev.preventDefault(); applySuggest(); return; }
    if (ev.key === 'Escape') { ev.preventDefault(); hideSuggest(); return; }
  }
  if (ev.key === 'Enter' && !ev.shiftKey) { ev.preventDefault(); send(); return; }
  if (ev.key === 'Escape') { ev.preventDefault(); interrupt(); return; }
  if (ev.key === 'ArrowUp' && input.value === '' && S.history.length) {
    ev.preventDefault();
    S.histIdx = Math.max(0, S.histIdx - 1);
    input.value = S.history[S.histIdx] || '';
    autoGrow();
    return;
  }
  if (ev.key === 'ArrowDown' && S.history.length && S.histIdx < S.history.length) {
    ev.preventDefault();
    S.histIdx = Math.min(S.history.length, S.histIdx + 1);
    input.value = S.history[S.histIdx] || '';
    autoGrow();
  }
});
input.addEventListener('paste', (ev) => {
  const cd = ev.clipboardData || window.clipboardData;
  const files = cd && cd.files ? [...cd.files] : [];
  const imgs = files.filter((f) => f.type && f.type.startsWith('image/'));
  if (imgs.length) { ev.preventDefault(); imgs.forEach(readImageFile); return; }
  const text = cd ? cd.getData('text') : '';
  if (text && text.length > 2000) {
    ev.preventDefault();
    S.paste = text;
    const box = $('pendingPaste');
    box.className = 'paste';
    box.textContent = '已折叠长粘贴：' + text.length + ' 字符 / ' + text.split('\n').length + ' 行（发送时按原文提交）';
    const x = el('button', 'ghost', '展开');
    x.onclick = () => { input.value = input.value.replace(PASTE_TOKEN, text); clearPaste(); autoGrow(); };
    const del = el('button', 'ghost', '丢弃');
    del.onclick = () => { input.value = input.value.replace(PASTE_TOKEN, ''); clearPaste(); autoGrow(); };
    box.append(x, del);
    input.value += PASTE_TOKEN;
    autoGrow();
  }
});
document.addEventListener('keydown', (ev) => {
  if (!$('changesModal').classList.contains('hidden') && ev.key === 'Escape') {
    ev.preventDefault(); closeChangesPanel(); return;
  }
  if (!$('diffModal').classList.contains('hidden') && ev.key === 'Escape') {
    ev.preventDefault(); closeFileDiff(); return;
  }
  if (!$('turnSummaryPopover').classList.contains('hidden') && ev.key === 'Escape') {
    ev.preventDefault(); closeTurnSummary(); return;
  }
  if (ev.target === input) return;
  const id = firstApproval();
  if (id && (ev.key === 'y' || ev.key === 'n')) {
    ev.preventDefault();
    resolve(id, ev.key === 'y' ? 'allow' : 'deny', 'once', null);
    return;
  }
  if (ev.key === 'Escape') { ev.preventDefault(); closeMenus(); interrupt(); }
});
document.addEventListener('click', (ev) => {
  if (!ev.target.closest('.picker')) closeMenus();
  if (!ev.target.closest('#turnSummary')) closeTurnSummary();
});

async function interrupt() {
  if (!S.id) return;
  try {
    await api('/sessions/' + S.id + '/interrupt', { method: 'POST' });
    row('warn', '中断', '已请求中断（Esc）；后台进程需销毁会话才强杀');
  } catch (e) { row('error', '中断失败', e.message); }
}

/* ── 按钮装配 ───────────────────────────────────── */
$('btnSend').onclick = send;
$('diffClose').onclick = closeFileDiff;
$('diffModal').onclick = (ev) => { if (ev.target === $('diffModal')) closeFileDiff(); };
$('btnChanges').onclick = (ev) => {
  ev.stopPropagation();
  if ($('changesModal').classList.contains('hidden')) { S.chg.scope = 'current'; openChangesPanel(); } else closeChangesPanel();
};
$('chgClose').onclick = closeChangesPanel;
$('changesModal').onclick = (ev) => { if (ev.target === $('changesModal')) closeChangesPanel(); };
$('chgModeFull').onclick = () => { S.chg.mode = 'full'; syncChgMode(); renderChangesPanel(); };
$('chgModeDiff').onclick = () => { S.chg.mode = 'diff'; syncChgMode(); renderChangesPanel(); };
$('chgScope').onchange = () => {
  S.chg.scope = $('chgScope').value;
  S.chg.selected = null;
  S.chg.follow = false;
  renderChangesPanel();
};
$('diffModeFull').onclick = () => { S.fileDiff.mode = 'full'; renderFileDiff(); };
$('diffModeDiff').onclick = () => { S.fileDiff.mode = 'diff'; renderFileDiff(); };
$('chgCommit').onclick = () => commitChanges(false);
$('chgCommitPush').onclick = () => commitChanges(true);
$('chgMsg').addEventListener('keydown', (ev) => {
  if (ev.key === 'Enter' && !ev.isComposing) { ev.preventDefault(); commitChanges(false); }
});
$('turnChangesOpen').onclick = () => { closeTurnSummary(); S.chg.scope = 'current'; openChangesPanel(); };
$('btnInterrupt').onclick = interrupt;
$('btnSessions').onclick = () => { $('drawer').classList.contains('hidden') ? openDrawer() : closeDrawer(); };
$('btnDrawerClose').onclick = closeDrawer;
$('btnDrawerNew').onclick = () => { closeDrawerIfOverlay(); startFresh(); };
$('scrim').onclick = () => { closeDrawer(); closeMonitor(); closeExplorer(); };
/* 宽带停靠时侧栏本来就在：点击仍需把「待审批」分组滚进视野并高亮，否则看起来像点不开。 */
$('btnNeeds').onclick = (ev) => { ev.stopPropagation(); openNeedsInbox(); };
$('btnFiles').onclick = (ev) => { ev.stopPropagation(); toggleExplorer(); };
$('btnExplorerClose').onclick = closeExplorer;
$('btnExplorerRefresh').onclick = () => { $('fileSearch').value = ''; loadTree('', true); };
$('fpClose').onclick = hidePreview;
$('fpExpand').onclick = () => {
  const expanded = $('explorer').classList.toggle('preview-expanded');
  document.body.classList.toggle('preview-expanded', expanded);
  $('fpExpand').textContent = expanded ? '收起' : '展开';
  $('fpExpand').title = expanded ? '收起预览' : '展开预览';
  $('fpExpand').setAttribute('aria-expanded', String(expanded));
  syncPanelWidth();
};
$('btnTreeToggle').onclick = () => setTreeCollapsed(!$('explorer').classList.contains('tree-collapsed'));
$('btnTreeExpandAll').onclick = expandWholeTree;
$('btnTreeCollapseAll').onclick = collapseWholeTree;
setupPanelResizer('explorerResize', () => panelMode() === 'monitor' ? null : panelMode());
setupPanelResizer('monitorResize', () => panelMode() === 'monitor' ? 'monitor' : null);
$('fpToggle').onclick = () => { if (fpState && fpState.content != null) fpRenderRich(!fpState.showSource); };
$('fileSearch').addEventListener('input', () => {
  clearTimeout(fileSearchTimer);
  fileSearchTimer = setTimeout(runFileSearch, 250);
});
$('btnMonitor').onclick = (ev) => { ev.stopPropagation(); toggleMonitor(); };
$('btnUsage').onclick = (ev) => { ev.stopPropagation(); toggleUsage(); };
$('btnUsageRefresh').onclick = loadUsage;
$('btnUsageClose').onclick = closeUsage;
$('btnMonitorRefresh').onclick = refreshMonitor;
$('btnMonitorClose').onclick = closeMonitor;
$('turnSummaryToggle').onclick = toggleTurnSummary;
$('turnStepsToggle').onclick = toggleAllSteps;
$('sessSearch').addEventListener('input', renderSessionList);
$('modelBtn').onclick = (ev) => { ev.stopPropagation(); toggleModelMenu(); };
$('modeBtn').onclick = (ev) => { ev.stopPropagation(); toggleModeMenu(); };
$('wtBtn').onclick = (ev) => { ev.stopPropagation(); toggleWtMenu(); };
$('btnGear').onclick = (ev) => { ev.stopPropagation(); toggleGear(); };
$('btnAttach').onclick = () => $('fileInput').click();
$('fileInput').onchange = (e) => { [...e.target.files].forEach(readImageFile); e.target.value = ''; };
document.querySelectorAll('.starter').forEach((b) => {
  b.onclick = () => { input.value = b.dataset.text; autoGrow(); input.focus(); hideWelcome(); };
});

/* ── 启动 ───────────────────────────────────────── */
(async function boot() {
  try {
    const h = await api('/health');
    S.pendingModel = h.default_model;
    try { S.models = (await api('/models')).models || []; } catch (e) { S.models = []; }
    $('modelLabel').textContent = modelDisplay(h.default_model);
    row('system', '就绪', 'home ' + h.home + ' · 模型 ' + modelDisplay(h.default_model)
      + ' · MCP ' + (h.mcp_servers.length ? h.mcp_servers.join(', ') : '未配置'));
  } catch (e) {
    row('error', '服务不可达', e.message);
    return;
  }
  let restored = false;
  try {
    const list = await api('/sessions');
    const ts = (s) => s.created_at ? Number(s.created_at) : (Date.parse(s.modified) || 0);
    // 默认只进用户会话：子代理 task_*、团队成员 team_* 不作为首页入口；候选=进行中+已暂停+已归档
    const all = (list.live || []).filter((s) => !s.parent_id && !s.team_id).map((s) => Object.assign({ live: true }, s))
      .concat((list.persisted || []).filter((s) => String(s.session_id).startsWith('s_')).map((s) => Object.assign({ live: false }, s)))
      .concat((list.archived || []).filter((s) => String(s.session_id).startsWith('s_')).map((s) => Object.assign({ live: false }, s)));
    all.sort((a, b) => ts(b) - ts(a));
    // 对齐 Qoder：启动回到最近一次会话（进行中/历史均可）
    const latest = all[0];
    if (latest) {
      if (latest.live) await switchLive(latest.session_id);
      else await openPersisted(latest.session_id);
      restored = true;
    }
  } catch (e) { /* 恢复失败回退到欢迎页，首次发送时懒创建 */ }
  if (!restored) showWelcome();
  if (wideScreen()) openDrawer();
  window.addEventListener('resize', () => {
    if (!$('drawer').classList.contains('hidden')) setDrawer(true);
    syncPanelWidth();
  });
  input.focus();
  setInterval(refresh, 5000);
  setInterval(loadSessions, 5000);
})();