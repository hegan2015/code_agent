import { api, modelDisplay, setChip } from './api.js';
import { removeApproval } from './approvals.js';
import { closeChangesPanel } from './changes.js';
import { resetTlState } from './blocks.js';
import { row } from './messages.js';
import { closeMonitor, paintMonitorBadge, relocateExplorer } from './panels.js';
import { renderQueue } from './queue.js';
import { clearSsePaused, openSessionEvents } from './sse.js';
import { $, RT, S, el, flushCacheSave, hideWelcome, input, resetCacheState, showWelcome } from './state.js';
import { bottomObserver, resetStepTracking, stickBottom } from './timeline.js';
import { notifySession, paintSnapshot, paintState, refresh } from './view.js';
/* ── 会话 ───────────────────────────────────────── */
export async function newSession() {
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
export function adoptSession(s) {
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
export function resetStream() {
  flushCacheSave();
  clearSsePaused();
  resetCacheState();
  resetTlState();
  RT.cacheHold = null;
  [...stream.children].forEach((c) => { if (c.id !== 'welcome') c.remove(); });
  bottomObserver.disconnect();
  RT.followBottom = true;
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
export async function startFresh() {
  resetStream();
  showWelcome();
  await newSession();
  input.focus();
}
export function clearCurrentSession() {
  if (RT.sseRetryTimer) { clearTimeout(RT.sseRetryTimer); RT.sseRetryTimer = 0; }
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
export async function switchLive(id) {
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
export async function openPersisted(id) {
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
export function findSess(id) {
  const d = S.sessData;
  return d.live.find((s) => s.session_id === id)
    || d.persisted.find((s) => s.session_id === id)
    || d.archived.find((s) => s.session_id === id);
}
export function clearUnread(id) {
  const s = findSess(id);
  if (s && s.meta && s.meta.unread) {
    api('/sessions/' + id + '/meta', { method: 'POST', body: JSON.stringify({ unread: false }) })
      .then(loadSessions).catch(() => { });
  }
}
export async function setMeta(id, patch) {
  try {
    await api('/sessions/' + id + '/meta', { method: 'POST', body: JSON.stringify(patch) });
    loadSessions();
  } catch (e) { row('error', '标记失败', e.message); }
}
export async function loadCommands() {
  if (!S.id) return;
  try {
    const r = await api('/commands?session_id=' + S.id);
    S.commands = r.commands || [];
    (r.warnings || []).forEach((w) => row('warn', '命令加载告警', w));
  } catch (e) { /* 目录失败不阻断输入 */ }
}

/* ── 会话侧栏 ───────────────────────────────────── */
export const PANEL_DEFAULT_WIDTH = { tree: 440, preview: 600, monitor: 360 };
export function panelDefaultWidth(mode) {
  return mode === 'expanded' ? Math.max(280, Math.round(innerWidth / 3)) : PANEL_DEFAULT_WIDTH[mode];
}
export function panelMode() {
  if (document.body.classList.contains('monitor-open')) return 'monitor';
  if (!document.body.classList.contains('files-open')) return null;
  if ($('explorer').classList.contains('preview-expanded')) return 'expanded';
  if ($('explorer').classList.contains('preview-open')) return 'preview';
  return 'tree';
}
export function panelWidthLimit(mode) {
  const left = document.body.classList.contains('docked') ? 320 : 0;
  const available = Math.max(280, innerWidth - left - 320);
  return mode === 'expanded' ? available : Math.min(panelDefaultWidth(mode), available);
}
export function setPanelWidth(mode, width) {
  if (!mode || innerWidth <= 720) return;
  const next = Math.round(Math.max(280, Math.min(panelWidthLimit(mode), width)));
  S.panelWidths[mode] = next;
  syncPanelWidth(mode);
}
export function syncPanelWidth(mode = panelMode()) {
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
export function setupPanelResizer(id, modeForHandle) {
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
export const wideScreen = () => window.matchMedia('(min-width: 1000px)').matches;
export function setDrawer(open) {
  const dock = open && wideScreen();
  $('drawer').classList.toggle('hidden', !open);
  document.body.classList.toggle('docked', dock);
  $('scrim').classList.toggle('hidden', !open || dock);
  const settled = open ? loadSessions() : null;
  syncPanelWidth();
  return settled;
}
export function openDrawer() { setDrawer(true); }
export function closeDrawer() { setDrawer(false); }
export function closeDrawerIfOverlay() { if (!document.body.classList.contains('docked')) closeDrawer(); }
export function flashNode(node) {
  if (!node) return;
  node.classList.remove('flash');
  void node.offsetWidth;
  node.classList.add('flash');
  setTimeout(() => node.classList.remove('flash'), 1400);
}
export async function openNeedsInbox() {
  S.needsFlashUntil = Date.now() + 1400;
  if ($('drawer').classList.contains('hidden')) await setDrawer(true);
  else await loadSessions();
  const group = $('sessionList').querySelector('.sess-group.needs');
  if (!group) return;
  group.scrollIntoView({ block: 'nearest' });
  flashNode(group);
}
/* 已停留在该会话时再点行：把待审批卡片滚进视野并高亮，避免「点了没反应」。 */
export function focusApprovals() {
  const box = $('approvals').querySelector('.approval');
  if (!box) return;
  if (box.scrollIntoView) box.scrollIntoView({ block: 'nearest' });
  flashNode(box);
}
export async function loadSessions() {
  try {
    const r = await api('/sessions');
    S.sessData = { live: r.live || [], persisted: r.persisted || [], archived: r.archived || [] };
  } catch (e) {
    S.sessData = { live: [], persisted: [], archived: [] };
  }
  watchBackgroundSessions();
  paintMonitorBadge();
  paintNeedsBadge();
  const open = !$('drawer').classList.contains('hidden');
  if (!open) { S.sessSig = ''; return; }
  if (S.renaming) return;
  const sig = (S.id || '') + '|' + (Date.now() < S.needsFlashUntil ? '1' : '0') + '|' + JSON.stringify(S.sessData);
  if (sig === S.sessSig) return;
  S.sessSig = sig;
  renderSessionList();
}
/* 后台会话（非当前）状态跃迁才提醒：轮询发现忙→闲/轮数增长/新增审批，标未读并弹提示。 */
export function watchBackgroundSessions() {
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
export function markUnread(s) {
  if (!s.meta) s.meta = {};
  if (s.meta.unread) return;
  s.meta.unread = true;
  api('/sessions/' + s.session_id + '/meta', {
    method: 'POST', body: JSON.stringify({ unread: true }),
  }).catch(() => { });
}
export function notifyDone(s) {
  markUnread(s);
  const ok = s.state === 'IDLE';
  notifySession(ok ? '会话已完成' : '会话异常结束',
    '《' + (s.title || s.session_id) + '》' + (ok ? ' 本轮已完成' : ' 状态 ' + s.state), s.session_id);
}
export function notifyNeedsMe(s) {
  markUnread(s);
  notifySession('会话等待审批',
    '《' + (s.title || s.session_id) + '》有 ' + s.pending_approvals + ' 个待审批请求', s.session_id, 'approval');
}
export function paintNeedsBadge() {
  const n = S.sessData.live.reduce((a, s) => a + (s.pending_approvals || 0), 0);
  const b = $('btnNeeds');
  b.textContent = n ? 'Needs Me · ' + n : 'Needs Me';
  b.classList.toggle('hidden', n === 0);
  b.classList.toggle('hot', n > 0);
}
const DRAG = { id: null, allowed: false };
function orderOf(s) {
  const v = s && s.meta ? s.meta.order : null;
  return typeof v === 'number' && Number.isFinite(v) ? v : Number.MAX_SAFE_INTEGER;
}
function byOrder(arr) {
  return arr.map((x, i) => ({ x, i }))
    .sort((a, b) => (orderOf(a.x[0]) - orderOf(b.x[0])) || (a.i - b.i))
    .map((y) => y.x);
}
function dateBucket(s) {
  let t = Number(s && s.updated_at) || 0;
  if (!t && s && s.modified) t = Date.parse(s.modified) || 0;
  if (!t) return '更早';
  const now = new Date();
  const startToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  const day = 86400000;
  if (t >= startToday) return '今天';
  if (t >= startToday - day) return '昨天';
  if (t >= startToday - 6 * day) return '近 7 天';
  return '更早';
}
async function saveBucketOrder(bucket) {
  const items = [...$('sessionList').querySelectorAll('.sess-item')].filter((n) => n.dataset.bucket === bucket);
  const patches = [];
  items.forEach((n, i) => {
    const id = n.dataset.sid;
    const rec = findSess(id);
    if (rec) {
      rec.meta = rec.meta || {};
      if (rec.meta.order === i + 1) return;
      rec.meta.order = i + 1;
    }
    patches.push(api('/sessions/' + id + '/meta', {
      method: 'POST', body: JSON.stringify({ order: i + 1 }),
    }).catch(() => { }));
  });
  if (!patches.length) return;
  try { await Promise.all(patches); } catch (e) { /* 忽略单个失败 */ }
  S.sessSig = '';
  loadSessions();
}
function bindDrag(item, id) {
  item.draggable = true;
  item.addEventListener('pointerdown', (ev) => {
    DRAG.allowed = !(ev.target && ev.target.closest && ev.target.closest('button, input, a, textarea'));
  });
  item.addEventListener('dragstart', (ev) => {
    if (!DRAG.allowed || S.renaming) { ev.preventDefault(); return; }
    DRAG.id = id;
    if (ev.dataTransfer) {
      ev.dataTransfer.effectAllowed = 'move';
      ev.dataTransfer.setData('text/plain', id);
    }
    item.classList.add('dragging');
  });
  item.addEventListener('dragend', () => { item.classList.remove('dragging'); DRAG.id = null; });
  item.addEventListener('dragover', (ev) => {
    if (!DRAG.id || DRAG.id === id) return;
    const src = $('sessionList').querySelector('.sess-item.dragging');
    if (!src || src.dataset.bucket !== item.dataset.bucket) return;
    ev.preventDefault();
    item.classList.add('drop-target');
  });
  item.addEventListener('dragleave', () => item.classList.remove('drop-target'));
  item.addEventListener('drop', (ev) => {
    item.classList.remove('drop-target');
    if (!DRAG.id || DRAG.id === id) return;
    const src = $('sessionList').querySelector('.sess-item.dragging');
    if (!src || src.dataset.bucket !== item.dataset.bucket) return;
    ev.preventDefault();
    const rect = item.getBoundingClientRect();
    const after = ev.clientY > rect.top + rect.height / 2;
    item.parentNode.insertBefore(src, after ? item.nextSibling : item);
    saveBucketOrder(item.dataset.bucket);
  });
}
export function renderSessionList() {
  const list = $('sessionList');
  list.textContent = '';
  const q = ($('sessSearch').value || '').trim().toLowerCase();
  const match = (s) => !String(s.session_id || '').startsWith('task_')
    && (!q || [s.title, s.session_id, s.model, s.mode].join(' ').toLowerCase().includes(q));
  const meta = (s) => s.meta || {};
  const live = byOrder(S.sessData.live.filter(match));
  const liveIds = new Set(live.map((s) => s.session_id));
  const persisted = byOrder((S.sessData.persisted || []).filter((s) => !liveIds.has(s.session_id) && match(s)));
  const archived = byOrder(S.sessData.archived.filter(match));
  const all = live.map((s) => [s, 'live'])
    .concat(persisted.map((s) => [s, 'persisted']))
    .concat(archived.map((s) => [s, 'archived']));

  const needs = live.filter((s) => s.pending_approvals > 0);
  if (needs.length) {
    const head = el('div', 'sess-group needs', 'Needs Me · 待审批 ' + needs.length);
    /* 轮询重渲染会清掉一次性高亮，点击后的短暂窗口里重新带上。 */
    if (Date.now() < S.needsFlashUntil) head.classList.add('flash');
    list.appendChild(head);
    needs.forEach((s) => list.appendChild(sessionItem(s, 'live', 'needs')));
  }
  const pinned = all.filter(([s]) => meta(s).pinned);
  if (pinned.length) {
    list.appendChild(el('div', 'sess-group', '置顶 · ' + pinned.length));
    pinned.forEach(([s, k]) => list.appendChild(sessionItem(s, k, 'pinned')));
  }
  const groups = {};
  all.forEach(([s, k]) => {
    const g = meta(s).group;
    if (!meta(s).pinned && g) (groups[g] = groups[g] || []).push([s, k]);
  });
  Object.keys(groups).sort().forEach((g) => {
    list.appendChild(el('div', 'sess-group', '分组 · ' + g));
    groups[g].forEach(([s, k]) => list.appendChild(sessionItem(s, k, 'group:' + g)));
  });
  const rest = all.filter(([s]) => !meta(s).pinned && !meta(s).group);
  const restLive = rest.filter(([, k]) => k === 'live');
  const restPersisted = rest.filter(([, k]) => k === 'persisted');
  const restArchived = rest.filter(([, k]) => k === 'archived');
  if (restLive.length) {
    list.appendChild(el('div', 'sess-group', '进行中 · ' + restLive.length));
    restLive.forEach(([s]) => list.appendChild(sessionItem(s, 'live', 'live')));
  }
  if (restPersisted.length) {
    const buckets = ['今天', '昨天', '近 7 天', '更早'];
    const by = {};
    restPersisted.forEach((x) => {
      const b = dateBucket(x[0]);
      (by[b] = by[b] || []).push(x);
    });
    buckets.forEach((b) => {
      const items = by[b] || [];
      if (!items.length) return;
      list.appendChild(el('div', 'sess-group', '已暂停 · ' + b + ' · ' + items.length));
      items.slice(0, 80).forEach(([s]) => list.appendChild(sessionItem(s, 'persisted', 'persisted-' + b)));
    });
  }
  if (restArchived.length) {
    list.appendChild(el('div', 'sess-group', '已归档 · ' + restArchived.length));
    restArchived.slice(0, 80).forEach(([s]) => list.appendChild(sessionItem(s, 'archived', 'archived')));
  }
  if (!all.length) {
    list.appendChild(el('div', 'sess-empty', q ? '无匹配会话' : '暂无会话'));
  }
}
export function sessionItem(s, kind, bucket) {
  const id = s.session_id;
  const isLive = kind === 'live';
  const isArchived = kind === 'archived';
  const meta = s.meta || {};
  const b = el('div', 'sess-item' + (id === S.id ? ' active' : ''));
  b.dataset.sid = id;
  b.dataset.bucket = bucket || kind;
  bindDrag(b, id);
  const main = el('div', 'sess-main');
  const title = el('div', 'sess-title');
  if (meta.unread) title.appendChild(el('span', 'unread-dot'));
  if (meta.pinned) title.appendChild(el('span', 'pin-mark', '📌'));
  title.appendChild(document.createTextNode(s.title || id));
  main.appendChild(title);
  const sub = el('div', 'sess-sub');
  const bits = [];
  if (meta.group) bits.push('[' + meta.group + ']');
  if (meta.side_of) bits.push('Side of ' + String(meta.side_of).slice(0, 10));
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
    const side = el('button', 'ghost mini', '派生 Side');
    side.title = '基于该归档会话的工作区/模式/模型派生独立 Side task，并记录 side_of 关联';
    side.onclick = async (ev) => {
      ev.stopPropagation();
      try {
        const ns = await api('/sessions/' + id + '/side-task', { method: 'POST', body: JSON.stringify({}) });
        row('system', 'Side task', '已派生 Side task：' + (ns.title || ns.session_id));
        adoptSession(ns);
        loadSessions();
      } catch (e) { row('error', '派生 Side 失败', e.message); }
    };
    acts.appendChild(side);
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
export function beginRename(item, titleEl, id) {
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
