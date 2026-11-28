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
  sessData: { live: [], persisted: [] }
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
  if (s.title) {
    $('title').textContent = s.title;
    $('title').title = s.title + '（' + s.session_id + '）';
    document.title = s.title + ' · code-agent';
  }
  paintState(s.state);
  paintBudget(s.breakdown);
  if (s.model) { $('modelLabel').textContent = s.model; S.pendingModel = s.model; }
  if (s.mode) { $('modeLabel').textContent = s.mode; S.pendingMode = s.mode; }
  if (s.cost) {
    const cur = s.cost.currency || 'CNY';
    const sym = cur === 'USD' ? '$' : '¥';
    $('costText').textContent = sym + Number(s.cost.cost_total || 0).toFixed(4)
      + (s.cost.priced === false ? '（未定价）' : '')
      + (s.cost.cost_children ? '（含子 ' + Number(s.cost.cost_children).toFixed(4) + '）' : '');
    $('costText').title = s.cost.usage_basis + (s.cost.warning ? ' · ' + s.cost.warning : '');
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
    'message', 'budget', 'compressed', 'tool_call', 'tool_result', 'permission_ask', 'permission_result',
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
    case 'replay_notice': row('warn', '重连补发', p.note); break;
    case 'session_start':
      setChip('sid', p.session_id);
      row('system', '会话', p.session_id + ' · ' + p.workspace + ' · ' + p.mode + ' · ' + p.model);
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
    case 'compressed': {
      const c = card();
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
      row('error', p.code || '错误', (p.message || '') + (p.recoverable === false ? '（不可恢复）' : ''));
      break;
    case 'result': {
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
  if (id === S.id) { closeDrawer(); return; }
  resetStream();
  S.id = id;
  S.lastEventId = 0;
  connect();
  await refresh();
  loadCommands();
  hideWelcome();
  closeDrawer();
}
async function resumePersisted(id) {
  try {
    const s = await api('/sessions', { method: 'POST', body: JSON.stringify({ model: S.pendingModel, mode: S.pendingMode }) });
    resetStream();
    adoptSession(s);
    await api('/sessions/' + S.id + '/resume', { method: 'POST', body: JSON.stringify({ source_id: id }) });
    row('system', '恢复', '已从历史会话 ' + id + ' 恢复上下文');
    await refresh();
    hideWelcome();
    closeDrawer();
  } catch (e) { row('error', '恢复失败', e.message); }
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
function openDrawer() {
  $('drawer').classList.remove('hidden');
  $('scrim').classList.remove('hidden');
  loadSessions();
}
function closeDrawer() {
  $('drawer').classList.add('hidden');
  $('scrim').classList.add('hidden');
}
async function loadSessions() {
  try {
    const r = await api('/sessions');
    S.sessData = { live: r.live || [], persisted: r.persisted || [] };
  } catch (e) {
    S.sessData = { live: [], persisted: [] };
  }
  renderSessionList();
}
function renderSessionList() {
  const list = $('sessionList');
  list.textContent = '';
  const q = ($('sessSearch').value || '').trim().toLowerCase();
  const match = (s) => !q || [s.title, s.session_id, s.model, s.mode].join(' ').toLowerCase().includes(q);
  const live = S.sessData.live.filter(match);
  const persisted = S.sessData.persisted.filter(match);
  if (live.length) {
    list.appendChild(el('div', 'sess-group', '进行中'));
    live.forEach((s) => list.appendChild(sessionItem(s, true)));
  }
  if (persisted.length) {
    list.appendChild(el('div', 'sess-group', '历史轨迹'));
    persisted.slice(0, 80).forEach((s) => list.appendChild(sessionItem(s, false)));
  }
  if (!live.length && !persisted.length) list.appendChild(el('div', 'sess-empty', q ? '无匹配会话' : '暂无会话'));
}
function sessionItem(s, isLive) {
  const id = s.session_id;
  const b = el('div', 'sess-item' + (id === S.id ? ' active' : ''));
  const main = el('div', 'sess-main');
  const title = el('div', 'sess-title', s.title || id);
  main.appendChild(title);
  const sub = el('div', 'sess-sub');
  const bits = [];
  if (s.model) bits.push(s.model);
  if (s.mode) bits.push(s.mode);
  if (s.rounds != null) bits.push('轮 ' + s.rounds);
  if (s.modified) bits.push(String(s.modified).slice(0, 16).replace('T', ' '));
  sub.textContent = bits.join(' · ');
  main.appendChild(sub);
  main.onclick = () => { isLive ? switchLive(id) : resumePersisted(id); };
  b.appendChild(main);

  const acts = el('div', 'sess-acts');
  const state = el('span', 'sess-state' + (isLive ? ' live' : ''), isLive ? s.state : '已归档');
  acts.appendChild(state);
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
  }
  b.appendChild(acts);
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
  if (!S.models.length) m.appendChild(el('div', 'pick-empty', '模型目录不可用'));
  S.models.forEach((mo) => {
    const it = el('button', 'pick-item' + (mo.name === S.pendingModel ? ' active' : ''));
    it.appendChild(el('span', 'pick-name', mo.name));
    const tags = [];
    if (mo.vision) tags.push('视觉');
    if (mo.key_configured === false) tags.push('未配Key');
    if (mo.name === 'local-stub') tags.push('离线桩');
    if (tags.length) it.appendChild(el('span', 'pick-tag', tags.join(' · ')));
    it.onclick = () => { closeMenus(); runCommand('/model ' + mo.name); };
    m.appendChild(it);
  });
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
async function toggleGear() {
  const g = $('gearMenu');
  const willOpen = g.classList.contains('hidden');
  closeMenus();
  if (!willOpen) return;
  g.textContent = '';
  if (!S.id) { g.appendChild(el('div', 'pick-empty', '无会话')); g.classList.remove('hidden'); return; }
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
$('btnSessions').onclick = openDrawer;
$('btnDrawerClose').onclick = closeDrawer;
$('btnDrawerNew').onclick = () => { closeDrawer(); startFresh(); };
$('scrim').onclick = closeDrawer;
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
    $('modelLabel').textContent = h.default_model;
    row('system', '就绪', 'home ' + h.home + ' · 默认模型 ' + h.default_model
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
      else await resumePersisted(latest.session_id);
      restored = true;
    }
  } catch (e) { /* 恢复失败回退到欢迎页，首次发送时懒创建 */ }
  if (!restored) showWelcome();
  input.focus();
  setInterval(refresh, 5000);
})();