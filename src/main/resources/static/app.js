'use strict';

const $ = (id) => document.getElementById(id);
const stream = $('stream');
const input = $('input');
const suggest = $('suggest');

const S = {
  id: null,
  es: null,
  lastEventId: 0,
  live: {},
  cards: {},
  approvals: {},
  think: null,
  commands: [],
  history: [],
  histIdx: -1,
  sugItems: [],
  sugIdx: 0,
  sugKind: null,
  paste: null,
  images: [],
  busy: false,
  pendingModel: null,
  pendingMode: 'ASK',
  models: [],
  compactingCard: null,
  sessData: { live: [], persisted: [], archived: [] },
  workspace: null,
  monitorTimer: null
};

function el(tag, cls, text) {
  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text !== undefined) n.textContent = text;
  return n;
}

function atBottom() {
  return stream.scrollHeight - stream.scrollTop - stream.clientHeight < 60;
}
function push(node) {
  const stick = atBottom();
  stream.appendChild(node);
  if (stick) stream.scrollTop = stream.scrollHeight;
  return node;
}
function scrollStick() { if (atBottom()) stream.scrollTop = stream.scrollHeight; }

/* ── 消息行 ───────────────────────────────────────── */
function row(kind, who, text) {
  const r = el('div', 'row ' + kind);
  r.appendChild(el('div', 'who', who));
  const b = el('div', 'body', text === undefined ? '' : text);
  r.appendChild(b);
  if (kind === 'user' || kind === 'assistant') addMsgActs(r, b, kind);
  push(r);
  return b;
}
function mdBody(b, text) { b.innerHTML = MD.render(text); MD.bindCopy(b); }
function addMsgActs(r, b, kind) {
  const acts = el('div', 'msgacts');
  const copy = el('button', 'ghost mini', '复制');
  copy.onclick = () => MD.copyText(b.innerText).then(() => {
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

/* ── 工具卡片 ─────────────────────────────────────── */
function argSummary(name, args) {
  if (!args) return '';
  if (args.command) return String(args.command).slice(0, 80);
  if (args.file_path || args.path) return String(args.file_path || args.path);
  if (args.pattern) return String(args.pattern);
  if (args.url) return String(args.url);
  const k = Object.keys(args);
  return k.length ? k[0] + '=' + String(args[k[0]]).slice(0, 60) : '';
}
function toolCard(p) {
  const c = el('details', 'card running');
  c.open = true;
  const head = el('summary', 'head');
  head.appendChild(el('span', 'name', p.name));
  head.appendChild(el('span', 'argsum', argSummary(p.name, p.args)));
  head.appendChild(el('span', null, '轮 ' + p.round));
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
  push(c);
  S.cards[p.tool_use_id] = c;
  return c;
}
function card(cls) {
  const c = el('div', 'card' + (cls ? ' ' + cls : ''));
  push(c);
  return c;
}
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
function modelDisplay(name) { return !name || name === 'local-stub' ? '未配置模型' : name; }

function paintBudget(b) {
  if (!b) return;
  const pct = Math.max(0, Math.min(100, b.percent || 0));
  const fill = $('fill');
  fill.style.width = pct.toFixed(1) + '%';
  fill.className = 'fill' + (pct >= 92 ? ' err' : pct >= 80 ? ' warn' : '');
  $('budgetText').textContent = '窗口 ' + b.total + ' / ' + b.window + '（' + pct.toFixed(1) + '%）'
    + ' · sys ' + b.system + ' tools ' + b.tools + ' skill ' + b.skills + ' mem ' + b.memory + ' msg ' + b.messages;
  $('budgetText').title = '口径：' + b.basis;
}

function paintSnapshot(s) {
  setChip('sid', s.session_id);
  if (s.workspace) { S.workspace = s.workspace; paintExplorerRoot(); }
  if (s.title) {
    $('title').textContent = s.title;
    $('title').title = s.title + '（' + s.session_id + '）';
    document.title = s.title + ' · code-agent';
  }
  paintState(s.state);
  paintBudget(s.breakdown);
  if (s.model) { $('modelLabel').textContent = modelDisplay(s.model); S.pendingModel = s.model; }
  if (s.mode) { $('modeLabel').textContent = s.mode; S.pendingMode = s.mode; }
  if (s.cost) {
    const cur = s.cost.currency || 'CNY';
    const sym = cur === 'USD' ? '$' : '¥';
    $('costText').textContent = sym + Number(s.cost.cost_total || 0).toFixed(4)
      + (s.cost.priced === false ? '（未定价）' : '')
      + (s.cost.cost_children ? '（含子 ' + Number(s.cost.cost_children).toFixed(4) + '）' : '');
    $('costText').title = s.cost.usage_basis + (s.cost.warning ? ' · ' + s.cost.warning : '');
    const hit = s.cost.cache_hit_rate;
    $('cacheText').textContent = hit == null ? '' : '缓存 ' + (Number(hit) * 100).toFixed(1) + '%';
  }
  $('timeText').textContent = '活跃 ' + Math.round((s.active_ms || 0) / 1000) + 's';
  $('roundText').textContent = '轮 ' + (s.rounds || 0);
  $('queueHint').textContent = s.queued ? '排队 ' + s.queued + ' 条' : '';
}

function paintState(state) {
  const n = $('state');
  n.textContent = state;
  n.className = 'chip ' + (state === 'RUNNING' ? 'state-running'
    : state === 'AWAITING_APPROVAL' ? 'state-awaiting' : 'state-idle');
  S.busy = state === 'RUNNING' || state === 'AWAITING_APPROVAL';
  $('btnSend').textContent = S.busy ? '排队' : '发送';
  if (!S.busy && S.think) { S.think.el.open = false; S.think = null; }
}

async function refresh() {
  if (!S.id) return;
  try { paintSnapshot(await api('/sessions/' + S.id)); } catch (e) { /* 快照失败不影响事件流 */ }
}

function connect() {
  if (S.es) S.es.close();
  const url = '/api/sessions/' + S.id + '/events' + (S.lastEventId ? '?last_event_id=' + S.lastEventId : '');
  const es = new EventSource(url);
  S.es = es;
  es.onerror = () => { };
  const names = ['hello', 'replay_notice', 'session_start', 'phase', 'user_message', 'token', 'thinking',
    'message', 'budget', 'compacting', 'compressed', 'tool_call', 'tool_result', 'permission_ask', 'permission_result',
    'error', 'result', 'command_result', 'subagent_start', 'subagent_done'];
  names.forEach((n) => es.addEventListener(n, (ev) => {
    if (ev.lastEventId && /^\d+$/.test(ev.lastEventId)) S.lastEventId = Number(ev.lastEventId);
    let p = {};
    try { p = JSON.parse(ev.data); } catch (e) { p = { raw: ev.data }; }
    handle(n, p);
  }));
}

function scheduleRender(live) {
  if (live.raf) return;
  live.raf = requestAnimationFrame(() => {
    live.raf = 0;
    mdBody(live.body, live.raw);
    live.body.appendChild(el('span', 'cursor', '▋'));
    scrollStick();
  });
}

function handle(name, p) {
  switch (name) {
    case 'hello': break;
    case 'replay_notice': if (S.lastEventId) row('warn', '重连补发', p.note); break;
    case 'session_start':
      setChip('sid', p.session_id);
      S.workspace = p.workspace;
      paintExplorerRoot();
      relocateExplorer();
      row('system', '会话', p.session_id + ' · ' + p.workspace + ' · ' + p.mode + ' · ' + modelDisplay(p.model));
      refresh();
      break;
    case 'phase': paintState(p.state); break;
    case 'user_message':
      hideWelcome();
      row('user', p.queued ? (p.steered ? '你（插话·已入队）' : '你（已入队）') : '你', p.text);
      break;
    case 'token': {
      hideWelcome();
      const mid = p.message_id || 'a';
      if (!S.live[mid]) {
        const r = el('div', 'row assistant');
        r.appendChild(el('div', 'who', 'agent'));
        const b = el('div', 'body md');
        r.appendChild(b);
        addMsgActs(r, b, 'assistant');
        push(r);
        S.live[mid] = { row: r, body: b, raw: '', raf: 0 };
      }
      const live = S.live[mid];
      live.raw += (p.delta || '');
      scheduleRender(live);
      break;
    }
    case 'thinking': {
      if (!S.think) {
        const d = el('details', 'think');
        d.open = true;
        d.appendChild(el('summary', null, '思考中…'));
        const pre = el('pre');
        d.appendChild(pre);
        push(d);
        S.think = { el: d, pre: pre, raw: '', sum: d.querySelector('summary') };
      }
      S.think.raw += (p.delta || p.text || '');
      S.think.pre.textContent = S.think.raw;
      S.think.sum.textContent = '思考（' + S.think.raw.length + ' 字）';
      scrollStick();
      break;
    }
    case 'message':
      if (p.role === 'assistant' && p.message_id && S.live[p.message_id]) {
        const live = S.live[p.message_id];
        if (live.raf) cancelAnimationFrame(live.raf);
        live.raw = p.content || live.raw;
        mdBody(live.body, live.raw);
        delete S.live[p.message_id];
      } else if (p.role === 'assistant' && p.content) {
        hideWelcome();
        const b = row('assistant', 'agent', '');
        b.classList.add('md');
        mdBody(b, p.content);
      }
      break;
    case 'budget': paintBudget(p); break;
    case 'compacting': {
      clearCompacting();
      const c = card('compacting');
      const head = el('div', 'head');
      head.appendChild(el('span', 'spinner'));
      head.appendChild(el('span', null, '上下文压缩中…（' + (p.trigger || 'auto') + ' · ' + (p.before_tokens || 0) + ' tokens）'));
      c.appendChild(head);
      S.compactingCard = c;
      break;
    }
    case 'compressed': {
      let c = S.compactingCard;
      if (c) { c.className = 'card'; c.textContent = ''; S.compactingCard = null; }
      else c = card();
      c.appendChild(el('div', 'head', '上下文压缩 · ' + p.kind + ' · ' + p.before_tokens + ' → ' + p.after_tokens + ' tokens'));
      if (p.summary) c.appendChild(el('pre', null, p.summary));
      (p.warnings || []).forEach((w) => row('warn', '压缩告警', w));
      if (p.breakdown) paintBudget(p.breakdown);
      break;
    }
    case 'tool_call': toolCard(p); break;
    case 'tool_result': {
      const c = S.cards[p.tool_use_id];
      if (c) {
        c.className = 'card ' + (p.ok ? 'ok' : 'fail');
        const badge = c.querySelector('.badge');
        badge.textContent = (p.ok ? '成功' : '失败') + ' · ' + p.duration_ms + 'ms' + (p.truncated ? ' · 已截断' : '');
        badge.className = 'badge ' + (p.ok ? 'ok' : 'fail');
        const bodyWrap = c.querySelector('.cardbody');
        bodyWrap.appendChild(el('pre', 'result', p.text || '(空)'));
        const copy = el('button', 'ghost mini copyres', '复制结果');
        copy.onclick = (ev) => { ev.stopPropagation(); MD.copyText(p.text || '').then(() => {
          copy.textContent = '已复制'; setTimeout(() => { copy.textContent = '复制结果'; }, 1200);
        }); };
        c.querySelector('.head').appendChild(copy);
        c.open = false;
        delete S.cards[p.tool_use_id];
      } else {
        row(p.ok ? 'system' : 'error', '工具结果', p.text || '');
      }
      (p.warnings || []).forEach((w) => row('warn', 'Hook 告警', w));
      break;
    }
    case 'permission_ask': addApproval(p); break;
    case 'permission_result': {
      removeApproval(p.request_id);
      const denied = p.decision !== 'allow';
      row(denied ? 'warn' : 'system', '权限判定',
        (p.tool || '') + ' → ' + p.decision + '（by ' + p.by + '，scope ' + p.scope + '，层 ' + p.layer + '）'
        + (p.reason ? '：' + p.reason : ''));
      refresh();
      break;
    }
    case 'error':
      clearCompacting();
      row('error', p.code || '错误', (p.message || '') + (p.recoverable === false ? '（不可恢复）' : ''));
      break;
    case 'result': {
      clearCompacting();
      const bits = ['状态 ' + p.status, 'stop=' + p.stop_reason, '本轮 ' + p.turn_rounds + ' 轮',
        'token +' + p.prompt_tokens + '/' + p.completion_tokens,
        '累计 ' + (p.cost_total || 0).toFixed(4), '活跃 ' + Math.round((p.active_ms || 0) / 1000) + 's'];
      row(p.status === 'SUCCESS' ? 'system' : 'warn', '本轮结束', bits.join(' · '));
      if (p.team_summary) {
        const c = card();
        c.appendChild(el('div', 'head', '团队汇总'));
        c.appendChild(el('pre', null, JSON.stringify(p.team_summary, null, 2)));
      }
      if (S.think) { S.think.el.open = false; S.think = null; }
      refresh();
      break;
    }
    case 'command_result': {
      clearCompacting();
      const c = card(p.ok ? 'ok' : 'fail');
      c.appendChild(el('div', 'head', '/' + p.command + ' · ' + p.kind + (p.audited ? ' · 已审计' : '')));
      if (p.text) c.appendChild(el('pre', null, p.text));
      if (p.data && Object.keys(p.data).length) c.appendChild(el('pre', null, JSON.stringify(p.data, null, 2)));
      (p.warnings || []).forEach((w) => row('warn', '命令告警', w));
      if (p.data && p.data.needs_confirm) pendingConfirm = p.command;
      refresh();
      break;
    }
    case 'subagent_start': row('system', '子 Agent 派发', JSON.stringify(p)); break;
    case 'subagent_done': {
      const c = card(p.status === 'completed' ? 'ok' : 'fail');
      c.appendChild(el('div', 'head', '子 Agent 回执 · ' + (p.task_id || '') + ' · ' + (p.status || '')));
      c.appendChild(el('pre', null, JSON.stringify(p, null, 2)));
      break;
    }
    default: break;
  }
}

/* ── 审批 ─────────────────────────────────────────── */
let pendingConfirm = null;

function addApproval(p) {
  const box = el('div', 'approval');
  box.appendChild(el('div', 'title', '需要审批：' + p.tool));
  box.appendChild(el('div', 'detail', (p.reason || '') + (p.detail ? '\n' + p.detail : '')));
  box.appendChild(el('pre', null, JSON.stringify(p.args, null, 2)));
  const acts = el('div', 'acts');
  const y = el('button', 'y', '允许 (y)');
  const n = el('button', 'n', '拒绝 (n)');
  const scope = el('select');
  [['once', '仅本次'], ['session', '本会话内'], ['always', '永久允许（写入项目配置）']].forEach(([v, t]) => {
    const o = el('option', null, t); o.value = v; scope.appendChild(o);
  });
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
  const deadline = Date.now() + total;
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
  const s = await api('/sessions', { method: 'POST', body: JSON.stringify(body) });
  adoptSession(s);
}
function adoptSession(s) {
  S.id = s.session_id;
  S.lastEventId = 0;
  S.live = {}; S.cards = {}; S.think = null;
  Object.keys(S.approvals).forEach(removeApproval);
  paintSnapshot(s);
  connect();
  loadCommands();
  relocateExplorer();
}
function resetStream() {
  [...stream.children].forEach((c) => { if (c.id !== 'welcome') c.remove(); });
  S.live = {}; S.cards = {}; S.think = null;
  Object.keys(S.approvals).forEach(removeApproval);
}
async function startFresh() {
  resetStream();
  showWelcome();
  await newSession();
  input.focus();
}
async function switchLive(id) {
  if (id === S.id) { closeDrawerIfOverlay(); return; }
  resetStream();
  S.id = id;
  S.lastEventId = 0;
  connect();
  await refresh();
  loadCommands();
  hideWelcome();
  closeDrawerIfOverlay();
  clearUnread(id);
  relocateExplorer();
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
/* 宽屏停靠默认展开（主内容左移），窄屏保持浮层+遮罩 */
const wideScreen = () => window.matchMedia('(min-width: 1000px)').matches;
function setDrawer(open) {
  const dock = open && wideScreen();
  $('drawer').classList.toggle('hidden', !open);
  document.body.classList.toggle('docked', dock);
  $('scrim').classList.toggle('hidden', !open || dock);
  if (open) loadSessions();
}
function openDrawer() { setDrawer(true); }
function closeDrawer() { setDrawer(false); }
function closeDrawerIfOverlay() { if (!document.body.classList.contains('docked')) closeDrawer(); }
async function loadSessions() {
  try {
    const r = await api('/sessions');
    S.sessData = { live: r.live || [], persisted: r.persisted || [], archived: r.archived || [] };
  } catch (e) {
    S.sessData = { live: [], persisted: [], archived: [] };
  }
  paintMonitorBadge();
  paintNeedsBadge();
  if (!$('drawer').classList.contains('hidden')) renderSessionList();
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
  const match = (s) => !q || [s.title, s.session_id, s.model, s.mode].join(' ').toLowerCase().includes(q);
  const meta = (s) => s.meta || {};
  const live = S.sessData.live.filter(match);
  const persisted = S.sessData.persisted.filter(match);
  const archived = S.sessData.archived.filter(match);
  const all = live.map((s) => [s, 'live'])
    .concat(persisted.map((s) => [s, 'persisted']))
    .concat(archived.map((s) => [s, 'archived']));

  const needs = live.filter((s) => s.pending_approvals > 0);
  if (needs.length) {
    list.appendChild(el('div', 'sess-group needs', 'Needs Me · 待审批 ' + needs.length));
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
    list.appendChild(el('div', 'sess-group', '历史轨迹'));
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
  const running = isLive && (s.state === 'RUNNING' || s.state === 'AWAITING_APPROVAL');
  const stateText = isLive ? s.state : (kind === 'archived' ? '已归档' : '历史');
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
    del.onclick = async (ev) => {
      ev.stopPropagation();
      try {
        await api('/sessions/' + id, { method: 'DELETE' });
        if (id === S.id) { await startFresh(); }
        loadSessions();
      } catch (e) { row('error', '删除失败', e.message); }
    };
    acts.appendChild(del);
  } else if (kind === 'persisted') {
    const arc = el('button', 'ghost mini', '归档');
    arc.onclick = async (ev) => {
      ev.stopPropagation();
      try {
        await api('/sessions/' + id + '/archive', { method: 'POST' });
        loadSessions();
      } catch (e) { row('error', '归档失败', e.message); }
    };
    acts.appendChild(arc);
  } else {
    const un = el('button', 'ghost mini', '恢复');
    un.onclick = async (ev) => {
      ev.stopPropagation();
      try {
        await api('/sessions/' + id + '/unarchive', { method: 'POST' });
        loadSessions();
      } catch (e) { row('error', '恢复归档失败', e.message); }
    };
    acts.appendChild(un);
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
  const wrap = el('div', 'rename-wrap');
  const inp = el('input', 'rename-input');
  inp.value = titleEl.textContent;
  const save = async () => {
    const t = inp.value.trim();
    if (!t) { wrap.replaceWith(titleEl); return; }
    try {
      await api('/sessions/' + id + '/title', { method: 'POST', body: JSON.stringify({ title: t }) });
      titleEl.textContent = t;
      if (id === S.id) refresh();
    } catch (e) { row('error', '重命名失败', e.message); }
    wrap.replaceWith(titleEl);
    loadSessions();
  };
  inp.onkeydown = (ev) => {
    if (ev.key === 'Enter') { ev.preventDefault(); save(); }
    if (ev.key === 'Escape') { ev.preventDefault(); wrap.replaceWith(titleEl); }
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
function toggleMonitor() {
  const m = $('monitor');
  const willOpen = m.classList.contains('hidden');
  closeMenus();
  if (willOpen) {
    $('explorer').classList.add('hidden');
    m.classList.remove('hidden');
    refreshMonitor();
    S.monitorTimer = setInterval(refreshMonitor, 3000);
  } else {
    m.classList.add('hidden');
    clearInterval(S.monitorTimer);
    S.monitorTimer = null;
  }
}
async function refreshMonitor() {
  const body = $('monitorBody');
  let data;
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
    const bits = ['轮 ' + (s.rounds || 0), '¥' + Number(s.cost || 0).toFixed(4)];
    if (s.parent_id) bits.push('子代理');
    if (s.team_id) bits.push('团队 ' + s.team_id);
    if (s.pending_approvals > 0) bits.push('待审批 ' + s.pending_approvals);
    const sub = el('div', 'mon-sub', bits.join(' · '));
    r.appendChild(sub);
    const acts = el('div', 'mon-acts');
    const view = el('button', 'ghost mini', '查看');
    view.onclick = () => switchLive(s.session_id);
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

  const tasks = sec('后台进程' + (S.id ? ' · 当前会话' : ''));
  if (!S.id) {
    tasks.appendChild(el('div', 'mon-empty', '进入会话后展示其后台进程'));
  } else {
    try {
      const ts = await api('/sessions/' + S.id + '/tasks');
      if (!ts.length) tasks.appendChild(el('div', 'mon-empty', '无后台进程'));
      ts.forEach((t) => {
        const r = el('div', 'mon-row');
        const head = el('div', 'mon-head');
        if (t.status === 'running') head.appendChild(el('span', 'spinner'));
        head.appendChild(el('span', 'mon-title', t.command));
        head.appendChild(el('span', 'sess-state' + (t.status === 'running' ? ' running' : ''),
          t.status + (t.exit_code != null ? ' · exit ' + t.exit_code : '')));
        r.appendChild(head);
        r.appendChild(el('div', 'mon-sub', '已运行 ' + Math.round((t.elapsed_ms || 0) / 1000) + 's'
          + (t.lost ? ' · 进程句柄丢失' : '')));
        tasks.appendChild(r);
      });
    } catch (e) { tasks.appendChild(el('div', 'mon-empty', '加载失败：' + e.message)); }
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
  $('filePreview').classList.add('hidden');
  loadTree('');
}
function toggleExplorer() {
  closeMenus();
  const ex = $('explorer');
  const willOpen = ex.classList.contains('hidden');
  ex.classList.toggle('hidden');
  if (willOpen) {
    $('monitor').classList.add('hidden');
    if (S.monitorTimer) { clearInterval(S.monitorTimer); S.monitorTimer = null; }
    $('fileSearch').value = '';
    $('filePreview').classList.add('hidden');
    paintExplorerRoot();
    loadTree('');
  }
}
async function loadTree(path, refresh) {
  const box = $('fileTree');
  if (!S.id) { box.textContent = '先进入会话再浏览文件'; return; }
  box.textContent = '加载中…';
  try {
    const r = await api('/files/tree?session_id=' + S.id + '&depth=2&path=' + encodeURIComponent(path)
      + (refresh ? '&refresh=true' : ''));
    box.textContent = '';
    renderNodes(r.children || [], box, 0);
    if (r.truncated) box.appendChild(el('div', 'gear-mini', '超大仓库：索引已截断'));
    if (!(r.children || []).length) box.appendChild(el('div', 'mon-empty', '空目录'));
  } catch (e) { box.textContent = '加载失败：' + e.message; }
}
function renderNodes(nodes, container, level) {
  nodes.forEach((n) => {
    const row = el('div', 'ft-node');
    row.style.paddingLeft = (6 + level * 14) + 'px';
    if (n.dir) {
      const caret = el('span', 'ft-caret', '▸');
      row.appendChild(caret);
      row.appendChild(el('span', 'ft-name dir', n.name));
      let kids = null;
      row.onclick = async () => {
        if (kids) { kids.remove(); kids = null; caret.textContent = '▸'; return; }
        caret.textContent = '▾';
        kids = el('div', 'ft-kids');
        row.after(kids);
        kids.appendChild(el('div', 'gear-mini', '加载中…'));
        try {
          const r = await api('/files/tree?session_id=' + S.id + '&depth=1&path=' + encodeURIComponent(n.path));
          kids.textContent = '';
          renderNodes(r.children || [], kids, level + 1);
          if (!(r.children || []).length) kids.appendChild(el('div', 'gear-mini', '空目录'));
        } catch (e) { kids.textContent = '加载失败：' + e.message; }
      };
    } else {
      row.appendChild(el('span', 'ft-caret', ' '));
      row.appendChild(el('span', 'ft-name', n.name));
      row.appendChild(el('span', 'ft-size', fmtBytes(n.size || 0)));
      row.onclick = () => previewFile(n.path);
    }
    container.appendChild(row);
  });
}
function fmtBytes(n) {
  if (n < 1024) return n + 'B';
  if (n < 1048576) return (n / 1024).toFixed(1) + 'K';
  return (n / 1048576).toFixed(1) + 'M';
}
async function previewFile(path) {
  const pv = $('filePreview');
  pv.classList.remove('hidden');
  $('fpPath').textContent = path;
  $('fpBody').textContent = '加载中…';
  $('fpNote').textContent = '';
  try {
    const r = await api('/files/content?session_id=' + S.id + '&path=' + encodeURIComponent(path));
    $('fpBody').textContent = r.content;
    $('fpNote').textContent = r.truncated
      ? '已截断：仅前 200KB（共 ' + fmtBytes(r.bytes) + '）'
      : fmtBytes(r.bytes);
  } catch (e) {
    $('fpBody').textContent = '';
    $('fpNote').textContent = '预览失败：' + e.message;
  }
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
  if (!S.models.length) m.appendChild(el('div', 'pick-empty', '尚未配置模型 · 请在 ⚙ 设置中添加'));
  S.models.forEach((mo) => {
    const it = el('button', 'pick-item' + (mo.name === S.pendingModel ? ' active' : ''));
    it.appendChild(el('span', 'pick-name', mo.name));
    const tags = [];
    if (mo.vision) tags.push('视觉');
    if (mo.key_configured === false) tags.push('未配Key');
    if (tags.length) it.appendChild(el('span', 'pick-tag', tags.join(' · ')));
    it.onclick = () => { closeMenus(); runCommand('/model ' + mo.name); };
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
  try { data = await api('/models'); S.models = data.models || []; }
  catch (e) { sec.appendChild(el('div', 'gear-mini', '模型加载失败：' + e.message)); g.appendChild(sec); return; }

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
      const info = el('span', 'model-info', mo.name + ' · ' + (mo.context_window || '?')
        + (mo.vision ? ' · 视觉' : '') + (mo.key_configured === false ? ' · 未配Key' : ''));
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
  sec2.appendChild(mkRow2('model', em));
  sec2.appendChild(mkRow2('base_url', eu));
  sec2.appendChild(mkRow2('key env', ek));
  const saveI = el('button', 'ghost mini', '保存索引设置');
  saveI.onclick = async () => {
    const body = { index: { enabled: ien.checked, embedder: emb.value } };
    const e = {};
    if (em.value.trim()) e.model = em.value.trim();
    if (eu.value.trim()) e.base_url = eu.value.trim();
    if (ek.value.trim()) e.api_key_env = ek.value.trim();
    if (Object.keys(e).length) body.embedding = e;
    try {
      await api('/settings', { method: 'POST', body: JSON.stringify(body) });
      row('system', '设置', '索引设置已更新（下次检索生效）');
    } catch (e2) { row('error', '设置失败', e2.message); }
  };
  sec2.appendChild(saveI);
  sec2.appendChild(el('div', 'gear-mini', '未配远程端点时自动本地 TF-IDF 兜底；检索为向量+字面混合召回。'));
  g.appendChild(sec2);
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

  // 预算闸
  const sec2 = el('div', 'gear-sec');
  sec2.appendChild(el('div', 'gear-label', '金额闸（-1 = 无限制）'));
  const soft = el('input', 'gear-input'); soft.type = 'number'; soft.step = '0.0001'; soft.value = cfg.soft_cost;
  const hard = el('input', 'gear-input'); hard.type = 'number'; hard.step = '0.0001'; hard.value = cfg.hard_cost;
  const row2 = el('div', 'gear-row');
  row2.append(el('span', 'gear-mini', '软'), soft, el('span', 'gear-mini', '硬'), hard);
  sec2.appendChild(row2);
  const saveCost = el('button', 'ghost mini', '保存金额闸');
  saveCost.onclick = async () => {
    try {
      await api('/sessions/' + S.id + '/settings', { method: 'POST', body: JSON.stringify({ soft_cost: Number(soft.value), hard_cost: Number(hard.value) }) });
      row('system', '设置', '金额闸已更新'); refresh();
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
$('btnInterrupt').onclick = interrupt;
$('btnNew').onclick = startFresh;
$('btnSessions').onclick = () => { $('drawer').classList.contains('hidden') ? openDrawer() : closeDrawer(); };
$('btnDrawerClose').onclick = closeDrawer;
$('btnDrawerNew').onclick = () => { closeDrawerIfOverlay(); startFresh(); };
$('scrim').onclick = () => { closeDrawer(); $('monitor').classList.add('hidden'); if (S.monitorTimer) { clearInterval(S.monitorTimer); S.monitorTimer = null; } };
$('btnNeeds').onclick = (ev) => { ev.stopPropagation(); openDrawer(); };
$('btnFiles').onclick = (ev) => { ev.stopPropagation(); toggleExplorer(); };
$('btnExplorerClose').onclick = () => $('explorer').classList.add('hidden');
$('btnExplorerRefresh').onclick = () => { $('fileSearch').value = ''; loadTree('', true); };
$('fpClose').onclick = () => $('filePreview').classList.add('hidden');
$('fileSearch').addEventListener('input', () => {
  clearTimeout(fileSearchTimer);
  fileSearchTimer = setTimeout(runFileSearch, 250);
});
$('btnMonitor').onclick = (ev) => { ev.stopPropagation(); toggleMonitor(); };
$('btnMonitorRefresh').onclick = refreshMonitor;
$('btnMonitorClose').onclick = () => { $('monitor').classList.add('hidden'); clearInterval(S.monitorTimer); S.monitorTimer = null; };
$('sessSearch').addEventListener('input', renderSessionList);
$('modelBtn').onclick = (ev) => { ev.stopPropagation(); toggleModelMenu(); };
$('modeBtn').onclick = (ev) => { ev.stopPropagation(); toggleModeMenu(); };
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
    // 默认只进用户会话：子代理 task_*、团队成员 team_* 不作为首页入口
    const all = (list.live || []).filter((s) => !s.parent_id && !s.team_id).map((s) => Object.assign({ live: true }, s))
      .concat((list.persisted || []).filter((s) => String(s.session_id).startsWith('s_')).map((s) => Object.assign({ live: false }, s)));
    all.sort((a, b) => ts(b) - ts(a));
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
  });
  input.focus();
  setInterval(refresh, 5000);
  setInterval(loadSessions, 5000);
})();