/* ?probe=1：首屏/回放性能探针（只在显式开启时生效，数据留在 window.__stats 供取证） */
export const __PROBE = location.search.includes('probe');
window.__stats = { n: 0, parse: 0, handle: 0, byEvent: {}, cnt: {}, longtasks: [], firstEventAt: 0, lastReplayAt: 0, liveAfter: 0, cacheLoadMs: 0, cacheReplay: 0, cacheItems: 0 };
if (__PROBE && window.PerformanceObserver) {
  try {
    new PerformanceObserver((l) => {
      for (const e of l.getEntries()) window.__stats.longtasks.push([Math.round(e.startTime), Math.round(e.duration)]);
    }).observe({ entryTypes: ['longtask'] });
  } catch (e) { }
}

export const $ = (id) => document.getElementById(id);
/* 可选 API 令牌：从 ?token= 捕获存入 sessionStorage，之后同源 fetch 自动带 Authorization；SSE 由 sse.js 拼 ?token= */
const _qsToken = new URLSearchParams(location.search).get('token');
if (_qsToken) sessionStorage.setItem('codeagent_token', _qsToken);
export const authToken = () => sessionStorage.getItem('codeagent_token') || '';
export function setAuthToken(t) {
  if (t) sessionStorage.setItem('codeagent_token', t);
  else sessionStorage.removeItem('codeagent_token');
}
const _nativeFetch = window.fetch.bind(window);
window.fetch = (url, opts) => {
  const t = authToken();
  if (!t) return _nativeFetch(url, opts);
  const o = Object.assign({}, opts);
  o.headers = Object.assign({}, o.headers || {}, { Authorization: 'Bearer ' + t });
  return _nativeFetch(url, o);
};
export const stream = $('stream');
export const input = $('input');
export const suggest = $('suggest');
/* 共享运行态：跨模块读写的可变标志集中挂在一个对象上，避免 ESM 只读导入限制。 */
export const RT = {
  replaying: false,
  replayIdleTimer: 0,
  summaryDirty: false,
  cacheEpoch: 0,
  cacheState: { events: [], painted: false, overflow: false, timer: 0, v2: false, full: false, dirtyBlocks: new Set(), removedBlocks: new Set() },
  cacheHold: null,
  pendingConfirm: null,
  followBottom: true,
  sseRetryTimer: 0,
  fileSearchTimer: null,
  /* v2 统一块：服务端投影快照/增量，Web 与原生端同款消费 */
  v2: false,
  tl: {
    blocks: null,
    order: [],
    seq: 0,
    root: null,
    nodes: new Map(),
    dirty: new Set(),
    raf: 0,
    detailFolds: new Map(),
    currentTurnId: '',
    currentTurn: 0
  }
};

export const S = {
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
export const CACHE_MAX_EVENTS = 60000;
export const cacheDb = (() => {
  let p = null;
  return () => {
    if (p) return p;
    p = new Promise((res, rej) => {
      if (!window.indexedDB) { rej(new Error('no indexeddb')); return; }
      const rq = indexedDB.open('codeagent-cache', 2);
      rq.onupgradeneeded = () => {
        const db = rq.result;
        if (!db.objectStoreNames.contains('events')) {
          db.createObjectStore('events', { keyPath: 'sid' });
        }
        if (!db.objectStoreNames.contains('blocks')) {
          const st = db.createObjectStore('blocks', { keyPath: 'key' });
          st.createIndex('sid', 'sid', { unique: false });
        }
      };
      rq.onsuccess = () => res(rq.result);
      rq.onerror = () => rej(rq.error || new Error('idb open failed'));
    });
    return p;
  };
})();
const blockKey = (sid, id) => sid + '\u0000' + id;
const sidRange = (sid) => IDBKeyRange.bound(sid + '\u0000', sid + '\u0000\uffff');

export async function cacheLoad(sid) {
  try {
    const db = await cacheDb();
    const rec = await new Promise((res) => {
      try {
        const rq = db.transaction('events', 'readonly').objectStore('events').get(sid);
        rq.onsuccess = () => res(rq.result || null);
        rq.onerror = () => res(null);
      } catch (e) { res(null); }
    });
    if (!rec) return null;
    if (rec.v !== 3) return rec;
    const order = Array.isArray(rec.order) ? rec.order : [];
    const rows = await new Promise((res) => {
      try {
        const rq = db.transaction('blocks', 'readonly').objectStore('blocks').getAll(sidRange(sid));
        rq.onsuccess = () => res(rq.result || []);
        rq.onerror = () => res([]);
      } catch (e) { res([]); }
    });
    const map = new Map();
    for (const r of rows) if (r && r.id && r.block) map.set(r.id, r.block);
    const blocks = [];
    for (const id of order) { const b = map.get(id); if (b) blocks.push(b); }
    return { sid, v: 2, fromV3: true, last: rec.last || '', saved_at: rec.saved_at || 0, seq: rec.seq || 0, blocks };
  } catch (e) { return null; }
}
export async function cacheSave(rec) {
  try {
    const db = await cacheDb();
    await new Promise((res) => {
      const tx = db.transaction('events', 'readwrite');
      tx.objectStore('events').put(rec);
      tx.oncomplete = res; tx.onerror = res; tx.onabort = res;
    });
  } catch (e) { }
}
async function cacheSaveV3(sid, meta, full, fullBlocks, dirtyPairs, removedIds) {
  try {
    const db = await cacheDb();
    await new Promise((res) => {
      const tx = db.transaction(['events', 'blocks'], 'readwrite');
      const es = tx.objectStore('events');
      const bs = tx.objectStore('blocks');
      es.put(meta);
      if (full) {
        bs.delete(sidRange(sid));
        for (const b of fullBlocks) bs.put({ key: blockKey(sid, b.id), sid, id: b.id, block: b });
      } else {
        for (const [id, b] of dirtyPairs) {
          if (b) bs.put({ key: blockKey(sid, id), sid, id, block: b });
          else bs.delete(blockKey(sid, id));
        }
        for (const id of removedIds) bs.delete(blockKey(sid, id));
      }
      tx.oncomplete = res; tx.onerror = res; tx.onabort = res;
    });
  } catch (e) { }
}
export function cacheDrop(sid) {
  cacheDb().then((db) => {
    const tx = db.transaction(['events', 'blocks'], 'readwrite');
    tx.objectStore('events').delete(sid);
    try { tx.objectStore('blocks').delete(sidRange(sid)); } catch (e) { }
  }).catch(() => { });
}
/* 缓存脏块跟踪：v2 时间线快照/补丁只把变化的块写进 IndexedDB，避免整份序列化 */
export function cacheMarkFull() {
  const c = RT.cacheState;
  c.full = true;
  c.dirtyBlocks.clear();
  c.removedBlocks.clear();
}
export function cacheMarkDirty(id) {
  if (!id) return;
  const c = RT.cacheState;
  c.removedBlocks.delete(id);
  c.dirtyBlocks.add(id);
}
export function cacheMarkRemoved(id) {
  if (!id) return;
  const c = RT.cacheState;
  c.dirtyBlocks.delete(id);
  c.removedBlocks.add(id);
}
/* 缓存状态与 S 解耦：换会话时整体作废，避免串台 */
export function resetCacheState() {
  RT.cacheEpoch++;
  clearTimeout(RT.cacheState.timer);
  if (RT.cacheState.idle && window.cancelIdleCallback) { try { cancelIdleCallback(RT.cacheState.idle); } catch (e) { } }
  RT.cacheState = { events: [], painted: false, overflow: false, timer: 0, v2: false, full: false, dirtyBlocks: new Set(), removedBlocks: new Set() };
}
export function cacheRecord(name, p) {
  if (!S.id || RT.cacheState.overflow) return;
  if (name === 'hello' || name === 'replay_notice' || name === 'timeline') return;
  // v2 会话只存统一块快照（由 timeline 模块触发 flushCacheSave），不再存原始事件流
  if (RT.cacheState.v2) return;
  RT.cacheState.events.push([name, p]);
  if (RT.cacheState.events.length > CACHE_MAX_EVENTS) {
    // 超量会话不落盘：截断的事件流重建不出正确历史，宁可不缓存
    RT.cacheState.overflow = true;
    RT.cacheState.events = [];
    cacheDrop(S.id);
    return;
  }
  clearTimeout(RT.cacheState.timer);
  RT.cacheState.timer = setTimeout(flushCacheSave, 1500);
}
export function flushCacheSave() {
  const c = RT.cacheState;
  clearTimeout(c.timer);
  c.timer = 0;
  if (c.idle) {
    if (window.cancelIdleCallback) { try { cancelIdleCallback(c.idle); } catch (e) { } }
    c.idle = 0;
  }
  if (!S.id || c.overflow) return;
  if (c.v2) {
    const tl = RT.tl;
    if (!tl.blocks || !tl.blocks.size || tl.blocks.size > 4000) {
      if (tl.blocks && tl.blocks.size > 4000) {
        c.overflow = true;
        cacheDrop(S.id);
      }
      c.full = false;
      c.dirtyBlocks.clear();
      c.removedBlocks.clear();
      return;
    }
    const sid = S.id;
    const last = S.lastEventId ? String(S.lastEventId) : '';
    const full = !!c.full;
    const fullBlocks = full ? tl.order.map((id) => tl.blocks.get(id)).filter(Boolean) : null;
    const dirtyPairs = full ? null : [...c.dirtyBlocks].map((id) => [id, tl.blocks.get(id) || null]);
    const removedIds = full ? [] : [...c.removedBlocks];
    const order = tl.order.slice();
    c.full = false;
    c.dirtyBlocks.clear();
    c.removedBlocks.clear();
    cacheSaveV3(
      sid,
      { sid, v: 3, last, saved_at: Date.now(), seq: tl.seq || 0, order },
      full, fullBlocks, dirtyPairs || [], removedIds
    );
    return;
  }
  if (!c.events.length) return;
  cacheSave({ sid: S.id, v: 1, last: S.lastEventId ? String(S.lastEventId) : '', saved_at: Date.now(), events: c.events });
}
export function pageHidden() { return document.visibilityState === 'hidden'; }window.addEventListener('pagehide', flushCacheSave);
export function el(tag, cls, text) {
  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text !== undefined) n.textContent = text;
  return n;
}
export function autoGrow() {
  input.style.height = 'auto';
  input.style.height = Math.min(220, input.scrollHeight) + 'px';
}
export function closeMenus() {
  $('modelMenu').classList.add('hidden');
  $('modeMenu').classList.add('hidden');
  $('wtMenu').classList.add('hidden');
}

/* ── 欢迎页 ─────────────────────────────────────── */
export function hideWelcome() {
  const w = $('welcome');
  if (w && !w.classList.contains('hidden')) w.classList.add('hidden');
}
export function showWelcome() { $('welcome').classList.remove('hidden'); }
