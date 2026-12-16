import { $, RT, S, cacheMarkDirty, cacheMarkFull, cacheMarkRemoved, el, flushCacheSave, hideWelcome, input, stream } from './state.js';
import { applyQuestionResult, buildQuestionCard, setQuestionState } from './approvals.js';
import { renderPlanCard, scheduleChangesPanel, snapshotCompletedTurn, shouldRenderPlanCard } from './changes.js';
import { changeStats, inlineChangePreview, openFileDiff } from './diff.js';
import { addMsgActs, attachUserImages, clearCompacting, eventDetails, eventMetrics, fmtEventNumber, fmtTok, mdBody, shapeResultSummary } from './messages.js';
import { jumpToPreview } from './panels.js';
import { scrollStick, uiNow } from './timeline.js';

/* ── 统一对话块（v2）：服务端 TimelineProjector 的 snapshot/patch，Web 与原生同源 ── */
const TL_WINDOW = 160;
function tl() {
  if (!RT.tl.blocks) RT.tl.blocks = new Map();
  if (!RT.tl.foldDirty) RT.tl.foldDirty = new Set();
  return RT.tl;
}

export function resetTlState() {
  const t = RT.tl;
  if (t.raf) cancelAnimationFrame(t.raf);
  t.raf = 0;
  if (t.root) t.root.remove();
  t.root = null;
  t.blocks = new Map();
  t.order = [];
  t.nodes = new Map();
  t.dirty = new Set();
  t.foldDirty = new Set();
  t.detailFolds = new Map();
  t.byTurn = new Map();
  t.turnCache = new Map();
  t.renderLimit = TL_WINDOW;
  t.tailCutoff = -1;
  t.renderedTurns = new Set();
  t.seq = 0;
  t.currentTurnId = '';
  t.currentTurn = 0;
  S.turnFinished = false;
  S.turnSnapshotTaken = false;
  S.hasTools = false;
  S.turnTools = new Set();
  S.turnChanges = [];
  S.changes = {};
  RT.v2 = false;
}

function scheduleCacheSave() {
  const c = RT.cacheState;
  // 已有待落盘任务就复用：流式期间补丁连发也不能让缓存保存被无限推迟
  if (c.timer || c.idle) return;
  c.timer = setTimeout(() => {
    c.timer = 0;
    if (window.requestIdleCallback) {
      c.idle = requestIdleCallback(() => { c.idle = 0; flushCacheSave(); }, { timeout: 1500 });
    } else {
      flushCacheSave();
    }
  }, 2000);
}

export function restoreBlocksCache(rec) {
  applyTimeline({ op: 'snapshot', v: 2, seq: rec.seq || 0, blocks: rec.blocks || [], from_cache_v3: rec.fromV3 === true });
}

function invTurn(t, turnId) {
  if (!turnId || !t.turnCache) return;
  const p = turnId + '|';
  for (const k of t.turnCache.keys()) if (k.startsWith(p)) t.turnCache.delete(k);
}
function indexBlock(t, b, id) {
  const tid = b && b.turn_id;
  if (!tid || !t.byTurn) return;
  let ids = t.byTurn.get(tid);
  if (!ids) { ids = []; t.byTurn.set(tid, ids); }
  if (ids[ids.length - 1] !== id && !ids.includes(id)) ids.push(id);
  invTurn(t, tid);
}
function unindexBlock(t, b, id) {
  const tid = b && b.turn_id;
  if (!tid || !t.byTurn) return;
  const ids = t.byTurn.get(tid);
  if (ids) {
    const i = ids.indexOf(id);
    if (i >= 0) ids.splice(i, 1);
    if (!ids.length) t.byTurn.delete(tid);
  }
  invTurn(t, tid);
}

export function applyTimeline(p) {
  if (!p || !p.op) return;
  const t = tl();
  if (p.op === 'snapshot') {
    RT.v2 = true;
    RT.cacheState.v2 = true;
    if (t.raf) cancelAnimationFrame(t.raf);
    t.raf = 0;
    t.blocks = new Map();
    t.order = [];
    t.nodes = new Map();
    t.dirty = new Set();
    t.foldDirty = new Set();
    t.detailFolds = new Map();
    t.byTurn = new Map();
    t.turnCache = new Map();
    t.renderLimit = TL_WINDOW;
    t.tailCutoff = -1;
    t.renderedTurns = new Set();
    t.seq = Number(p.seq || 0) || 0;
    t.currentTurnId = '';
    t.currentTurn = 0;
    [...stream.children].forEach((c) => { if (c.id !== 'welcome') c.remove(); });
    t.root = null;
    for (const b of (p.blocks || [])) {
      if (!b || !b.id || t.blocks.has(b.id)) continue;
      t.blocks.set(b.id, b);
      t.order.push(b.id);
      indexBlock(t, b, b.id);
    }
    restoreSideEffects();
    buildAllNodes();
    if (t.order.length) hideWelcome();
    if (t.seq > 0) {
      S.lastFileSeq = t.seq;
      S.lastEventId = 'f' + t.seq;
    }
    if (p.from_cache_v3) {
      RT.cacheState.full = false;
      RT.cacheState.dirtyBlocks.clear();
      RT.cacheState.removedBlocks.clear();
    } else {
      cacheMarkFull();
    }
    scrollStick();
    scheduleCacheSave();
    return;
  }
  if (p.op === 'patch') {
    if (!RT.v2) return;
    const at = Number(p.at_seq || 0);
    if (at && t.seq && at < t.seq) return;
    if (at > t.seq) {
      t.seq = at;
      S.lastFileSeq = at;
      S.lastEventId = 'f' + at;
    }
    for (const id of (p.removes || [])) {
      if (!t.blocks.has(id)) continue;
      const old = t.blocks.get(id);
      t.blocks.delete(id);
      const at2 = t.order.indexOf(id);
      if (at2 >= 0) t.order.splice(at2, 1);
      unindexBlock(t, old, id);
      if (old && old.turn_id && (old.type === 'notice' || old.type === 'final')) t.foldDirty.add(old.turn_id);
      const n = t.nodes.get(id);
      if (n) n.remove();
      t.nodes.delete(id);
      t.dirty.delete(id);
      cacheMarkRemoved(id);
    }
    for (const b of (p.upserts || [])) {
      if (!b || !b.id) continue;
      const old = t.blocks.get(b.id);
      const isNew = !old;
      if (isNew) t.order.push(b.id);
      else {
        // 保留已有字段防止局部补丁丢键
        b = Object.assign({}, old, b);
      }
      if (old && old.turn_id && old.turn_id !== b.turn_id) unindexBlock(t, old, b.id);
      t.blocks.set(b.id, b);
      if (isNew || (old && old.turn_id !== b.turn_id)) indexBlock(t, b, b.id);
      invTurn(t, b.turn_id);
      blockSideEffect(b, isNew);
      t.dirty.add(b.id);
      cacheMarkDirty(b.id);
      if (b.turn_id && (b.type === 'notice' || b.type === 'final')) t.foldDirty.add(b.turn_id);
    }
    scheduleFlush();
    scheduleCacheSave();
  }
}

function scheduleFlush() {
  const t = tl();
  if (t.raf) return;
  t.raf = requestAnimationFrame(() => {
    t.raf = 0;
    flushDirty();
  });
}

function flushDirty() {
  const t = tl();
  if (!t.root) return;
  const ids = [...t.dirty];
  t.dirty.clear();
  for (const id of ids) {
    const b = t.blocks.get(id);
    if (!b) continue;
    const old = t.nodes.get(id);
    if (!isPrimary(b)) {
      if (old) { old.remove(); t.nodes.delete(id); }
      continue;
    }
    if (!old) {
      const oi = t.order.indexOf(id);
      if (t.tailCutoff >= 0 && (oi < 0 || oi < t.tailCutoff)) continue;
      const node = buildBlockNode(b);
      if (node) {
        t.root.appendChild(node);
        t.nodes.set(id, node);
        if (b.turn_id && t.renderedTurns) t.renderedTurns.add(b.turn_id);
      }
    } else {
      const node = updateBlockNode(old, b);
      if (node && node !== old) {
        if (old.isConnected) old.replaceWith(node); else t.root.appendChild(node);
        t.nodes.set(id, node);
      }
    }
  }
  const turns = [...(t.foldDirty || [])];
  t.foldDirty.clear();
  for (const turnId of turns) refreshDetailsFold(turnId);
  scrollStick();
}

/* 快照恢复：历史轮次只渲染，不触发 API/计划卡；仅把展示态对齐到最后一个轮次 */
function restoreSideEffects() {
  const t = tl();
  S.turnSnapshotTaken = false;
  S.turnFinished = false;
  S.hasTools = false;
  S.turnTools = new Set();
  S.turnStartedAt = null;
  S.turnElapsedMs = null;
  S.turnTotal = null;
  S.changes = {};
  let lastUser = null;
  for (let i = t.order.length - 1; i >= 0; i--) {
    const b = t.blocks.get(t.order[i]);
    if (b && b.type === 'user') { lastUser = b; break; }
  }
  const turnId = lastUser ? lastUser.turn_id : '';
  if (lastUser) {
    S.turnStartedAt = Number(lastUser.ts) || uiNow();
    S.lastUserText = lastUser.text || '';
    RT.tl.currentTurnId = lastUser.turn_id || '';
    RT.tl.currentTurn = Number(lastUser.turn) || 0;
  }
  for (const id of t.order) {
    const b = t.blocks.get(id);
    if (!b || b.type === 'user') continue;
    if (turnId && b.turn_id !== turnId) continue;
    if (b.type === 'tool') {
      S.hasTools = true;
      if (b.change && b.change.path) {
        S.changes[b.change.path] = Object.assign({ tool: b.name, ok: b.state === 'ok' }, b.change);
      }
    } else if (b.type === 'final') {
      clearCompacting();
      S.turnFinished = true;
      if (lastUser && lastUser.ts && b.ts) S.turnElapsedMs = Math.max(0, Number(b.ts) - Number(lastUser.ts));
      if (b.metrics && b.metrics.turn_rounds != null) S.turnTotal = Number(b.metrics.turn_rounds);
      if (b.stop_reason === 'max_rounds') {
        input.placeholder = '本轮已达上限，点「继续当前会话」或直接发送消息；无需新建会话';
      }
    }
  }
}

/* ── 旁路状态：与旧时间线保持一致的面板/预算/变更/计划/任务状态 ── */
function blockSideEffect(b, isNew) {
  if (!isNew) {
    if (b.type === 'tool') {
      if (b.change && b.change.path) {
        S.changes[b.change.path] = Object.assign({ tool: b.name, ok: b.state === 'ok' }, b.change);
      }
      scheduleChangesPanel();
    }
    return;
  }
  switch (b.type) {
    case 'user': {
      if (S.turnFinished) snapshotCompletedTurn();
      S.turnSnapshotTaken = false;
      S.chg.scope = 'current';
      S.steps = {};
      S.stepList = [];
      S.activeStep = null;
      S.think = null;
      S.tasks = [];
      S.turnStartRound = null;
      S.turnStartedAt = Number(b.ts) || uiNow();
      S.turnFinished = false;
      S.turnElapsedMs = null;
      S.turnTotal = null;
      S.hasTools = false;
      S.turnTools = new Set();
      S.lastUserText = b.text || '';
      RT.tl.currentTurnId = b.turn_id || '';
      RT.tl.currentTurn = Number(b.turn) || 0;
      hideWelcome();
      break;
    }
    case 'tool': {
      S.hasTools = true;
      if (b.change && b.change.path) {
        S.changes[b.change.path] = Object.assign({ tool: b.name, ok: b.state === 'ok' }, b.change);
      }
      scheduleChangesPanel();
      break;
    }
    case 'final': {
      clearCompacting();
      S.turnFinished = true;
      let started = S.turnStartedAt;
      if (!started) {
        const first = firstBlockOfTurn(b.turn_id);
        started = first && first.ts ? Number(first.ts) : null;
      }
      if (started && b.ts) S.turnElapsedMs = Math.max(0, Number(b.ts) - Number(started));
      if (b.metrics && b.metrics.turn_rounds != null) S.turnTotal = Number(b.metrics.turn_rounds);
      if (!S.hasTools) S.hasTools = turnBlocks(b.turn_id, 'tool').length > 0;
      if (b.stop_reason === 'max_rounds') {
        input.placeholder = '本轮已达上限，点「继续当前会话」或直接发送消息；无需新建会话';
      } else {
        input.placeholder = '给 code-agent 发消息…';
      }
      if (S.pendingMode === 'PLAN' && b.status !== 'failed'
          && String(b.final_text || '').trim()
          && shouldRenderPlanCard({ final_text: b.final_text, intent: b.intent })) {
        renderPlanCard(b.final_text);
      }
      if (typeof refresh === 'function') refresh();
      scheduleChangesPanel();
      break;
    }
    default:
      break;
  }
}

let refreshFn = null;
export function bindRefresh(fn) { refreshFn = fn; }
// 延迟绑定避免 blocks ↔ view 循环（view 在启动时调用 bindRefresh）
function refresh() { if (refreshFn) refreshFn(); }

function turnBlocks(turnId, type) {
  const t = tl();
  if (!turnId) return [];
  const key = turnId + '|' + (type || '');
  if (t.turnCache && t.turnCache.has(key)) return t.turnCache.get(key);
  const out = [];
  const ids = t.byTurn ? t.byTurn.get(turnId) : null;
  if (ids) {
    for (const id of ids) {
      const b = t.blocks.get(id);
      if (b && (!type || b.type === type)) out.push(b);
    }
  } else {
    for (const id of t.order) {
      const b = t.blocks.get(id);
      if (b && b.turn_id === turnId && (!type || b.type === type)) out.push(b);
    }
  }
  if (t.turnCache) t.turnCache.set(key, out);
  return out;
}

function firstBlockOfTurn(turnId) {
  return turnBlocks(turnId)[0] || null;
}

function isPrimary(b) {
  if (!b) return false;
  if (b.type === 'meta') return false;
  if (b.type === 'notice' && (b.scope === 'detail' || b.scope === 'detail-only')) return false;
  return true;
}

/* ── 构建/更新 ─────────────────────────────────────── */
function wrap(b, extra = '') {
  const node = el('div', 'tl-block tl-' + b.type + (extra ? ' ' + extra : ''));
  node.dataset.id = b.id;
  node.dataset.turn = String(b.turn || '');
  node._type = b.type;
  node._block = b;
  return node;
}

function buildAllNodes() {
  const t = tl();
  if (t.root) { t.root.remove(); t.root = null; }
  const primary = [];
  for (const id of t.order) {
    const b = t.blocks.get(id);
    if (b && isPrimary(b)) primary.push(b);
  }
  const limit = Math.max(1, t.renderLimit || TL_WINDOW);
  const start = Math.max(0, primary.length - limit);
  const shown = start > 0 ? primary.slice(start) : primary;
  t.nodes = new Map();
  t.renderedTurns = new Set();
  t.tailCutoff = -1;
  if (shown.length) t.tailCutoff = t.order.indexOf(shown[0].id);
  const children = [];
  for (const b of shown) {
    const node = buildBlockNode(b);
    if (!node) continue;
    t.nodes.set(b.id, node);
    children.push(node);
    if (b.turn_id) t.renderedTurns.add(b.turn_id);
  }
  const root = el('div', 'tl');
  root.id = 'tl';
  if (start > 0) {
    const more = el('button', 'ghost mini tl-more', '加载更早（还有 ' + start + ' 条）');
    more.type = 'button';
    more.onclick = () => {
      const fromBottom = stream.scrollHeight - stream.scrollTop;
      t.renderLimit = limit + TL_WINDOW;
      buildAllNodes();
      stream.scrollTop = Math.max(0, stream.scrollHeight - fromBottom);
    };
    root.appendChild(more);
  }
  for (const n of children) root.appendChild(n);
  t.root = root;
  stream.appendChild(root);
  for (const tid of t.renderedTurns) refreshDetailsFold(tid);
}

function buildBlockNode(b) {
  switch (b.type) {
    case 'user': return buildUser(b);
    case 'thinking': return buildThinking(b);
    case 'assistant_text': return buildAssistant(b);
    case 'tool': return buildTool(b);
    case 'question': return buildQuestion(b);
    case 'approval': return buildApproval(b);
    case 'error': return buildError(b);
    case 'final': return buildFinal(b);
    case 'notice': return buildNoticeBlock(b);
    default: {
      const n = wrap(b);
      n.appendChild(el('div', 'tl-unknown', JSON.stringify(b)));
      return n;
    }
  }
}

function updateBlockNode(old, b) {
  switch (b.type) {
    case 'thinking':
      updateThinking(old, b);
      old._block = b;
      return old;
    case 'assistant_text':
      updateAssistant(old, b);
      old._block = b;
      return old;
    case 'question':
      updateQuestion(old, b);
      old._block = b;
      return old;
    case 'user': {
      if ((b.text || '') === (old._block.text || '')) {
        const body = old.querySelector('.body');
        if (body && b.images && b.images.length) attachUserImages(body, b.images);
        old._block = b;
        return old;
      }
      const node = buildUser(b);
      return node;
    }
    case 'tool': {
      const wasOpen = old._details ? old._details.open : false;
      const node = buildTool(b);
      if (node._details) node._details.open = wasOpen;
      if (wasOpen) buildToolBody(node, b);
      return node;
    }
    case 'final': {
      const oldFold = old.querySelector('.tl-details');
      const wasOpen = oldFold ? oldFold.open : null;
      const node = buildFinal(b);
      if (wasOpen != null) {
        const tid = b.turn_id;
        if (tid) RT.tl.foldDirty.add(tid);
        const fold = RT.tl.detailFolds.get(tid);
        if (fold) fold.open = wasOpen;
      }
      return node;
    }
    default: {
      const wasOpen = old.open;
      const node = buildBlockNode(b);
      if (node && wasOpen != null && node.tagName === 'DETAILS') node.open = wasOpen;
      return node;
    }
  }
}

function buildUser(b) {
  const n = wrap(b, 'row user');
  n.appendChild(el('div', 'who', '你'));
  const body = el('div', 'body');
  body.textContent = b.text || '';
  n.appendChild(body);
  addMsgActs(n, body, 'user');
  attachUserImages(body, b.images || []);
  return n;
}

function thinkSnippet(text) {
  const flat = String(text || '').replace(/\s+/g, ' ').trim();
  if (!flat) return '';
  return flat.length > 72 ? flat.slice(0, 72) + '…' : flat;
}

function thinkHead(b) {
  const running = b.state === 'running';
  if (running) {
    return ['思考中…', thinkSnippet(b.text) || b.summary || ''];
  }
  const ms = Number(b.duration_ms != null ? b.duration_ms
    : (b.ended_at && b.started_at ? b.ended_at - b.started_at : 0)) || 0;
  const secs = Math.max(0, Math.round(ms / 1000));
  return ['已思考 ' + secs + ' 秒', b.summary || thinkSnippet(b.text) || ''];
}

function buildThinking(b) {
  const n = wrap(b);
  const d = el('details', 'tl-thinking');
  d.dataset.state = b.state || 'running';
  d.open = b.state === 'running';
  const head = el('summary', 'tl-think-head');
  head.appendChild(el('span', 'tl-think-spin'));
  const title = el('span', 'tl-think-title');
  const sum = el('span', 'tl-think-summary');
  head.append(title, sum);
  const pre = el('pre', 'tl-think-body');
  pre.textContent = b.text || '';
  d.append(head, pre);
  d.addEventListener('toggle', () => { d.dataset.userToggled = '1'; });
  n.appendChild(d);
  n._title = title;
  n._sum = sum;
  n._pre = pre;
  n._details = d;
  applyThinkHead(n, b);
  return n;
}

function applyThinkHead(n, b) {
  const [title, summary] = thinkHead(b);
  n._title.textContent = title;
  n._sum.textContent = summary ? ' · ' + summary : '';
}

function updateThinking(old, b) {
  old._details.dataset.state = b.state || 'running';
  old._pre.textContent = b.text || '';
  applyThinkHead(old, b);
  if (!old._details.dataset.userToggled) {
    old._details.open = b.state === 'running';
  }
}

function buildAssistant(b) {
  const n = wrap(b, 'row assistant');
  n.dataset.state = b.state || 'done';
  n.appendChild(el('div', 'who', 'agent'));
  const body = el('div', 'body md');
  mdBody(body, b.text || '');
  n.appendChild(body);
  addMsgActs(n, body, 'assistant');
  n._body = body;
  n._text = b.text || '';
  return n;
}

function updateAssistant(old, b) {
  old.dataset.state = b.state || 'done';
  const text = b.text || '';
  const streaming = b.streaming === true || b.state === 'running';
  const flush = () => {
    if (old._mdTimer) { clearTimeout(old._mdTimer); old._mdTimer = 0; }
    old._pendingText = null;
    if (!old.isConnected) return;
    if (text !== old._text) {
      old._text = text;
      mdBody(old._body, text);
    }
  };
  if (!streaming) { flush(); return; }
  if (text === old._text) return;
  old._pendingText = text;
  if (old._mdTimer) return;
  old._mdTimer = setTimeout(() => {
    old._mdTimer = 0;
    if (!old.isConnected) { old._pendingText = null; return; }
    const t = old._pendingText;
    old._pendingText = null;
    if (t != null && t !== old._text) {
      old._text = t;
      mdBody(old._body, t);
    }
  }, 120);
}

function fmtMs(ms) {
  const v = Number(ms || 0);
  if (!v) return '';
  return v >= 1000 ? (Math.round(v / 100) / 10) + 's' : v + 'ms';
}

function toolIcon(state) {
  if (state === 'ok') return '✓';
  if (state === 'failed') return '✗';
  return '◌';
}

function buildTool(b) {
  const n = wrap(b);
  const d = el('details', 'tl-tool');
  d.dataset.state = b.state || 'running';
  const head = el('summary', 'tl-tool-head');
  const ico = el('span', 'tl-tool-ico', toolIcon(b.state));
  head.appendChild(ico);
  const label = el('span', 'tl-tool-label', b.label || b.name || '工具');
  label.title = b.name || '';
  head.appendChild(label);
  if (b.path) {
    const p = el('button', 'file-path tl-tool-path', b.path);
    p.type = 'button';
    p.title = '跳到文件预览：' + b.path;
    p.onclick = (ev) => { ev.preventDefault(); ev.stopPropagation(); jumpToPreview(b.path); };
    head.appendChild(p);
  } else if (b.arg_summary) {
    head.appendChild(el('span', 'tl-tool-arg', b.arg_summary));
  }
  if (b.change && Number.isFinite(Number(b.add)) && Number.isFinite(Number(b.del))
      && (b.add != null || b.del != null) && (b.add || b.del)) {
    const stats = el('span', 'tl-tool-stats');
    stats.appendChild(el('span', 'change-stat add', '+' + (b.add || 0)));
    stats.appendChild(el('span', 'change-stat del', '−' + (b.del || 0)));
    head.appendChild(stats);
  }
  let meta = '';
  if (b.state === 'running') meta = '运行中';
  else if (b.state === 'failed') meta = '失败' + (b.duration_ms ? ' · ' + fmtMs(b.duration_ms) : '');
  else meta = fmtMs(b.duration_ms) || (b.name === 'Bash' ? '已运行' : '完成');
  head.appendChild(el('span', 'tl-tool-meta', meta));
  d.appendChild(head);
  const body = el('div', 'tl-tool-body');
  d.appendChild(body);
  d.addEventListener('toggle', () => {
    if (d.open && !n._bodyBuilt) buildToolBody(n, n._block);
  });
  n.appendChild(d);
  n._details = d;
  n._head = head;
  n._body = body;
  n._bodyBuilt = false;
  if (b.images && b.images.length) {
    d.open = true;
    buildToolBody(n, b);
  }
  return n;
}

function buildToolBody(n, b) {
  if (!n || !n._body) return;
  const body = n._body;
  const wasOpen = n._details.open;
  body.textContent = '';
  n._bodyBuilt = true;
  if (!wasOpen) { n._details.open = true; }
  if (b.change) {
    const path = b.change.path || b.path || '';
    if (b.change.before != null && b.change.after != null) {
      const preview = inlineChangePreview(b.change);
      if (preview) body.appendChild(preview);
    }
    const bar = el('div', 'tl-tool-actions');
    const cmp = el('button', 'ghost mini', b.name === 'WriteFile' ? '查看文件' : '查看对比');
    cmp.type = 'button';
    cmp.onclick = (ev) => {
      ev.stopPropagation();
      const rec = S.changes[path] || {
        path, tool: b.name, ok: b.state === 'ok',
        change: Object.assign({}, b.change, { tool: b.name, ok: b.state === 'ok' })
      };
      S.changes[path] = rec;
      openFileDiff(path, rec);
    };
    bar.appendChild(cmp);
    if (b.add != null || b.del != null) {
      const st = el('span', 'tl-tool-stat');
      st.appendChild(el('span', 'change-stat add', '+' + (b.add || 0)));
      st.appendChild(el('span', 'change-stat del', '−' + (b.del || 0)));
      bar.appendChild(st);
    }
    body.appendChild(bar);
  }
  if (b.result_text) {
    const head = el('div', 'tl-tool-result-head');
    head.appendChild(el('span', null, '输出'));
    const copy = el('button', 'ghost mini', '复制结果');
    copy.type = 'button';
    copy.onclick = (ev) => {
      ev.stopPropagation();
      MD.copyText(b.result_text).then(() => {
        copy.textContent = '已复制';
        setTimeout(() => { copy.textContent = '复制结果'; }, 1200);
      });
    };
    head.appendChild(copy);
    body.appendChild(head);
    body.appendChild(el('pre', 'tl-tool-result', b.result_text));
  } else if (b.state === 'running') {
    body.appendChild(el('div', 'tl-tool-empty', '执行中…'));
  }
  if (b.truncated) body.appendChild(el('div', 'tl-tool-note', '输出已截断'));
  (b.warnings || []).forEach((w) => body.appendChild(el('div', 'tl-tool-warn', String(w))));
  (b.images || []).forEach((img) => {
    if (!img || !img.url) return;
    const a = el('a', 'tool-image');
    a.href = img.url; a.target = '_blank'; a.rel = 'noopener';
    a.title = '新窗口打开原图：' + (img.name || '');
    const im = el('img');
    im.src = img.url; im.alt = img.alt || img.name || '工具图片'; im.loading = 'lazy';
    a.appendChild(im);
    body.appendChild(a);
  });
  if (b.args && Object.keys(b.args).length) {
    const raw = el('details', 'raw-details');
    raw.appendChild(el('summary', null, '调用参数'));
    raw.appendChild(el('pre', null, JSON.stringify(b.args, null, 2)));
    body.appendChild(raw);
  }
}

function buildQuestion(b) {
  const n = wrap(b);
  const payload = {
    request_id: b.request_id,
    questions: b.questions || [],
    timeout_ms: b.timeout_ms,
    expires_at: b.expires_at,
    replayed: !S.pendingQuestions.has(b.request_id),
    state: b.state
  };
  const card = buildQuestionCard(payload);
  if (card) n.appendChild(card);
  else n.appendChild(el('div', 'tl-question-empty', '（提问内容缺失）'));
  applyQuestionBlock(n, b);
  return n;
}

function applyQuestionBlock(n, b) {
  if (!b || b.type !== 'question') return;
  const rec = S.questions[b.request_id];
  if (!rec) return;
  if (b.state === 'done' && b.result) {
    const res = Object.assign({ request_id: b.request_id }, b.result);
    if (!res.request_id) res.request_id = b.request_id;
    applyQuestionResult(res);
  } else if (b.state === 'done' && b.result_status) {
    const res = { request_id: b.request_id, status: b.result_status, answers: [] };
    applyQuestionResult(res);
  } else if (b.state === 'done') {
    setQuestionState(rec, 'closed', '已结束，等待结果…');
  }
}

function updateQuestion(old, b) {
  applyQuestionBlock(old, b);
}

function approvalStateText(b) {
  if (b.state === 'ok') return '已允许';
  if (b.state === 'denied') return '已拒绝';
  if (b.decision && b.decision !== 'allow') return '已拒绝';
  if (S.pendingApprovals.has(b.request_id)) return '等待你的决定';
  return '已结束';
}

function buildApproval(b) {
  const n = wrap(b);
  const card = el('div', 'tl-approval-card');
  card.dataset.state = b.state || (b.decision ? (b.decision === 'allow' ? 'ok' : 'denied') : 'pending');
  const head = el('div', 'tl-approval-head');
  head.appendChild(el('span', 'tl-approval-ico', b.decision === 'allow' || b.state === 'ok' ? '✓' : b.decision ? '×' : '⚑'));
  head.appendChild(el('span', 'tl-approval-title', '需要审批 · ' + (b.label || b.tool || '工具')));
  head.appendChild(el('span', 'tl-approval-badge', approvalStateText(b)));
  card.appendChild(head);
  if (b.reason) card.appendChild(el('div', 'tl-approval-reason', b.reason));
  if (b.detail) card.appendChild(el('pre', 'tl-approval-detail', b.detail));
  if (b.args && Object.keys(b.args).length) {
    const raw = el('details', 'raw-details');
    raw.appendChild(el('summary', null, '调用参数'));
    raw.appendChild(el('pre', null, JSON.stringify(b.args, null, 2)));
    card.appendChild(raw);
  }
  const pending = approvalStateText(b) === '等待你的决定';
  if (pending) {
    const btn = el('button', 'ghost mini', '在审批栏处理');
    btn.type = 'button';
    btn.onclick = () => {
      const a = S.approvals[b.request_id];
      if (a && a.box) {
        a.box.scrollIntoView({ behavior: 'smooth', block: 'center' });
        const y = a.box.querySelector('button.y');
        if (y) y.focus();
      }
    };
    card.appendChild(btn);
  }
  if (b.decision && b.reason) card.appendChild(el('div', 'tl-approval-note', '理由：' + b.reason));
  n.appendChild(card);
  return n;
}

function buildError(b) {
  const n = wrap(b);
  const loop = b.loop_warning || b.code === 'E_LOOP_WARN' || b.code === 'E_LOOP_MAX_ROUNDS';
  const card = el('div', 'card event-card event-loop tone-' + (loop ? 'warn' : 'error') + ' tl-error-card');
  const head = el('div', 'event-head');
  head.appendChild(el('span', 'event-glyph', loop ? '!' : '×'));
  const title = ({ E_LOOP_WARN: '轮次预警', E_LOOP_MAX_ROUNDS: '轮次已达上限' })[b.code] || '运行错误';
  head.appendChild(el('span', 'event-title', title));
  const badge = el('span', 'event-badge', (b.code || 'ERROR') + ((b.count || 1) > 1 ? ' ×' + b.count : ''));
  head.appendChild(badge);
  card.appendChild(head);
  const body = el('div', 'event-body');
  body.appendChild(el('div', 'event-message', (b.message || '')
    + (b.code === 'E_LOOP_MAX_ROUNDS' ? '' : b.recoverable === false ? '（不可恢复）' : '')));
  card.appendChild(body);
  n.appendChild(card);
  return n;
}

function buildNoticeBlock(b) {
  if (b.scope === 'detail' || b.scope === 'detail-only') return null;
  const n = wrap(b);
  const level = b.level || 'info';
  const card = el('div', 'tl-notice-card tone-' + level);
  card.appendChild(el('span', 'tl-notice-ico', noticeGlyph(b)));
  const main = el('div', 'tl-notice-main');
  if (b.title) main.appendChild(el('div', 'tl-notice-title', b.title));
  if (b.message) main.appendChild(el('div', 'tl-notice-msg', b.message));
  card.appendChild(main);
  n.appendChild(card);
  return n;
}

function buildFinal(b) {
  const n = wrap(b);
  const status = String(b.status || '').toLowerCase();
  n.dataset.status = status;
  n.dataset.stop = b.stop_reason || '';
  if (status === 'failed' || status === 'error') n.classList.add('tone-fail');
  else if (status === 'partial' || status === 'interrupted' || status === 'cancelled') n.classList.add('tone-warn');
  const text = String(b.final_text || '');
  if (text.trim()) {
    const r = el('div', 'row assistant tl-final-answer');
    r.appendChild(el('div', 'who', 'agent'));
    const body = el('div', 'body md');
    mdBody(body, text);
    r.appendChild(body);
    shapeResultSummary(r, b.ledger);
    addMsgActs(r, body, 'assistant');
    n.appendChild(r);
  } else if (status === 'failed' || b.blocked) {
    n.appendChild(el('div', 'tl-final-empty', '本轮未产出最终答复'));
  }
  if (b.blocked || b.stop_reason === 'blocked') {
    const card = el('div', 'tl-blocked');
    card.appendChild(el('div', 'tl-blocked-title', '已暂停 · 需要你的决定'));
    card.appendChild(el('div', 'tl-blocked-reason', b.blocked_reason || '当前路线无进展或关键前提缺失，宿主已停止继续执行。'));
    const btn = el('button', 'ghost mini', '处理好了，继续');
    btn.type = 'button';
    btn.onclick = () => {
      input.value = '我处理好了，继续';
      import('./compose.js').then((m) => m.send());
    };
    card.appendChild(btn);
    n.appendChild(card);
  }
  if (b.stop_reason === 'max_rounds') {
    const btn = el('button', 'ghost mini tl-continue', '继续当前会话（恢复工具）');
    btn.type = 'button';
    btn.onclick = () => {
      import('./sse.js').then((m) => m.continueCurrentTurn(btn));
    };
    n.appendChild(btn);
  }
  const files = changesForTurn(b.turn_id, b);
  if (files.length) n.appendChild(buildChangesBlock(files));
  const foot = el('div', 'tl-final-foot');
  const stateText = ({ success: '完成', partial: '部分完成', failed: '失败', interrupted: '已中断', cancelled: '已取消' })[status] || (b.status || '已结束');
  foot.appendChild(el('span', 'tl-final-state', stateText));
  const m = b.metrics || {};
  const bits = [];
  if (m.turn_rounds != null) bits.push(Number(m.turn_rounds) + ' 轮');
  if (m.tool_calls != null) bits.push(Number(m.tool_calls) + ' 次工具');
  if (m.turn_tokens != null) bits.push(fmtTok(m.turn_tokens) + ' tokens');
  if (m.active_ms != null) bits.push(Math.round(Number(m.active_ms) / 1000) + 's');
  if (bits.length) foot.appendChild(el('span', 'tl-final-meta', bits.join(' · ')));
  if (b.stop_reason && b.stop_reason !== 'end_turn' && b.stop_reason !== 'success') {
    foot.appendChild(el('span', 'tl-final-stop', 'stop=' + b.stop_reason));
  }
  n.appendChild(foot);
  return n;
}

function buildChangesBlock(files) {
  const box = el('div', 'result-changes');
  box.appendChild(el('div', 'result-changes-head', '变更文件 · ' + files.length + ' 个'));
  const list = el('div', 'result-changes-list');
  files.forEach((file) => {
    const row = el('button', 'result-change');
    row.type = 'button';
    const kind = (file.change && file.change.kind) || file.kind || 'modified';
    row.appendChild(el('span', 'chg-file-kind ' + (kind === 'created' ? 'created' : 'modified'), kind === 'created' ? '新增' : '修改'));
    const p = el('span', 'result-change-path', file.path);
    p.title = '查看完整对比：' + file.path;
    row.appendChild(p);
    if (file.hasStat) {
      row.appendChild(el('span', 'change-stat add', '+' + file.added));
      row.appendChild(el('span', 'change-stat del', '−' + file.removed));
    }
    row.onclick = () => {
      const rec = S.changes[file.path] || { path: file.path, change: file.change || { kind, before: null, after: null } };
      S.changes[file.path] = rec;
      if (rec.change && (rec.change.before != null || rec.change.after != null)) openFileDiff(file.path, rec);
      else import('./changes.js').then((m) => m.openChangesPanel(file.path));
    };
    list.appendChild(row);
  });
  box.appendChild(list);
  return box;
}

function changesForTurn(turnId, finalBlock) {
  const net = new Map();
  if (!turnId) return [];
  for (const b of turnBlocks(turnId, 'tool')) {
    let ch = b.change;
    const path = (ch && ch.path) || b.path;
    if (!path) continue;
    if (!ch && b.state === 'ok' && b.name === 'WriteFile' && b.args && b.args.content !== undefined) {
      ch = { path, kind: 'created', before: '', after: String(b.args.content) };
    }
    if (!ch && b.state === 'ok' && b.name === 'EditFile' && b.args && b.args.old_string !== undefined) {
      ch = { path, kind: 'modified', before: String(b.args.old_string), after: String(b.args.new_string || ''), snippet: true };
    }
    if (!ch) continue;
    const prev = net.get(path);
    if (prev) {
      prev.change.after = ch.after;
      prev.change.after_truncated = ch.after_truncated;
    } else {
      net.set(path, { path, change: Object.assign({}, ch) });
    }
  }
  const finFiles = Array.isArray(finalBlock && finalBlock.changed_files) ? finalBlock.changed_files : [];
  for (const f of finFiles) {
    if (!f || !f.path) continue;
    if (!net.has(f.path)) {
      net.set(f.path, { path: f.path, change: { path: f.path, kind: f.kind || 'modified', before: null, after: null } });
    }
  }
  return [...net.values()].map((f) => {
    const hasStat = f.change.before != null && f.change.after != null;
    const st = hasStat ? changeStats(f.change.before, f.change.after) : { added: 0, removed: 0 };
    return Object.assign({}, f, { added: st.added, removed: st.removed, hasStat });
  });
}

/* ── 本轮详情折叠区 ─────────────────────────────────── */
function noticeGlyph(b) {
  const cat = b.category || '';
  if (cat === 'verify') return b.level === 'ok' ? '✓' : '✗';
  if (cat === 'context') return '↓';
  if (cat === 'model') return '⇄';
  if (cat === 'subagent') return '◈';
  if (cat === 'command') return '›';
  if (cat === 'cost') return '¥';
  if (cat === 'review') return '☑';
  if (cat === 'memory') return '✦';
  if (b.level === 'warn') return '!';
  return '·';
}

function noticeRow(b) {
  const r = el('div', 'tl-notice tone-' + (b.level || 'info'));
  r.dataset.id = b.id;
  r.appendChild(el('span', 'tl-notice-ico', noticeGlyph(b)));
  const main = el('div', 'tl-notice-main');
  const title = b.title || b.category || '事件';
  const t = el('span', 'tl-notice-title', title);
  if (b.count && b.count > 1) t.textContent = title + ' ×' + b.count;
  main.appendChild(t);
  if (b.message) main.appendChild(el('span', 'tl-notice-msg', b.message));
  r.appendChild(main);
  return r;
}

function refreshDetailsFold(turnId) {
  const t = tl();
  if (!t.root || !turnId) return;
  const notices = turnBlocks(turnId, 'notice');
  const fin = turnBlocks(turnId, 'final')[0] || null;
  const hasTech = !!(fin && (fin.metrics || fin.verify || fin.citations || fin.models_used || fin.team_summary));
  if (!notices.length && !hasTech) {
    const stale = t.detailFolds.get(turnId);
    if (stale) stale.remove();
    t.detailFolds.delete(turnId);
    return;
  }
  const finNode = fin ? t.nodes.get(fin.id) : null;
  // 最终块存在但未渲染（窗口外）时不把详情区错挂到时间线末尾
  if (fin && !finNode) return;
  if (!fin && t.renderedTurns && !t.renderedTurns.has(turnId)) return;
  const parent = finNode || t.root;
  let fold = t.detailFolds.get(turnId);
  const sig = JSON.stringify([
    notices.map((n) => [n.id, n.title, n.category, n.level, n.message, n.count]),
    fin ? [fin.id, fin.status, fin.stop_reason, fin.metrics, fin.verify, fin.citations, fin.models_used, fin.team_summary]
      : null
  ]);
  if (fold && fold._sig === sig) {
    if (fold.parentElement !== parent) parent.appendChild(fold);
    return;
  }
  if (!fold) {
    fold = el('details', 'tl-details');
    fold.dataset.turn = turnId;
    fold._body = el('div', 'tl-details-body');
    fold.appendChild(el('summary', 'tl-details-summary'));
    fold.appendChild(fold._body);
    t.detailFolds.set(turnId, fold);
  }
  const summary = fold.querySelector('summary');
  const count = notices.length;
  summary.textContent = '本轮详情' + (count ? ' · ' + count + ' 条记录' : ' · 运行信息');
  const body = fold._body;
  body.textContent = '';
  const list = el('div', 'tl-notice-list');
  notices.forEach((n) => list.appendChild(noticeRow(n)));
  if (list.childElementCount) body.appendChild(list);
  if (fin) appendFinalTech(body, fin);
  fold._sig = sig;
  if (fold.parentElement !== parent) parent.appendChild(fold);
}

function appendFinalTech(body, b) {
  const m = b.metrics || {};
  const metrics = [];
  if (m.turn_rounds != null) metrics.push(['本轮轮次', fmtEventNumber(m.turn_rounds)]);
  if (m.tool_calls != null) metrics.push(['工具调用', fmtEventNumber(m.tool_calls)]);
  if (m.prompt_tokens != null || m.completion_tokens != null) {
    metrics.push(['Token', '+' + fmtEventNumber(m.prompt_tokens || 0) + ' / ' + fmtEventNumber(m.completion_tokens || 0)]);
  }
  if (m.cache_hit_tokens != null || m.cache_miss_tokens != null) {
    metrics.push(['缓存命中', fmtEventNumber(m.cache_hit_tokens || 0) + ' / ' + fmtEventNumber(m.cache_miss_tokens || 0)]);
  }
  if (m.turn_cost != null || m.cost_total != null) {
    const cur = m.currency ? ' ' + m.currency : '';
    metrics.push(['累计金额', Number(m.cost_total || m.turn_cost || 0).toFixed(4) + cur]);
  }
  if (m.active_ms != null) metrics.push(['活跃', Math.round(Number(m.active_ms) / 1000) + 's']);
  if (m.empty_retries != null) metrics.push(['空答复重试', fmtEventNumber(m.empty_retries)]);
  if (metrics.length) body.appendChild(eventMetrics(metrics));
  const models = (m.models_used && m.models_used.length) ? m.models_used : (b.models_used || []);
  if (models.length || m.model_reason) {
    const items = [];
    if (models.length) items.push(['模型', models.join(' → ')]);
    if (m.model_reason) items.push(['选模理由', m.model_reason]);
    body.appendChild(eventMetrics(items));
  }
  if (b.verify && Number(b.verify.with_acceptance || 0) > 0) {
    const unverified = Array.isArray(b.verify.unverified) ? b.verify.unverified.length : 0;
    body.appendChild(eventMetrics([
      ['验收通过', fmtEventNumber(b.verify.passed || 0) + ' / ' + fmtEventNumber(b.verify.with_acceptance)],
      ['未验证项', String(unverified)]
    ]));
  }
  if (b.citations && Number(b.citations.total || 0) > 0 && Array.isArray(b.citations.missing) && b.citations.missing.length) {
    body.appendChild(el('div', 'tl-note warn',
      '引用未核实（' + b.citations.verified + '/' + b.citations.total + ' 通过）：' + b.citations.missing.slice(0, 5).join('、')));
  }
  if (b.stop_reason) {
    body.appendChild(el('div', 'tl-note', 'stop=' + b.stop_reason + ' · status=' + (b.status || 'unknown')));
  }
  if (b.team_summary) body.appendChild(eventDetails('团队汇总', JSON.stringify(b.team_summary, null, 2)));
}
