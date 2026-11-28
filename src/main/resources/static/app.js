'use strict';

const $ = (id) => document.getElementById(id);
const stream = $('stream');
const input = $('input');
const suggest = $('suggest');

const S = {
  id: null,
  es: null,
  lastEventId: 0,
  live: {},          // message_id -> body element（流式增量）
  cards: {},         // tool_use_id -> card element
  approvals: {},     // request_id -> element
  commands: [],
  history: [],
  histIdx: -1,
  sugItems: [],
  sugIdx: 0,
  sugKind: null,
  paste: null,
  busy: false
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

function row(kind, who, text) {
  const r = el('div', 'row ' + kind);
  r.appendChild(el('div', 'who', who));
  const b = el('div', 'body', text === undefined ? '' : text);
  r.appendChild(b);
  push(r);
  return b;
}

function card(cls) {
  const c = el('div', 'card' + (cls ? ' ' + cls : ''));
  push(c);
  return c;
}

async function api(path, opts) {
  const res = await fetch('/api' + path, Object.assign({
    headers: { 'Content-Type': 'application/json' }
  }, opts));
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
  setChip('mode', s.mode);
  setChip('model', s.model);
  paintState(s.state);
  paintBudget(s.breakdown);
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
  es.onopen = () => { };
  es.onerror = () => { /* EventSource 自带重连；重连时带 Last-Event-ID */ };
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

function handle(name, p) {
  switch (name) {
    case 'hello': break;
    case 'replay_notice': row('warn', '重连补发', p.note); break;
    case 'session_start':
      setChip('sid', p.session_id); setChip('mode', p.mode); setChip('model', p.model);
      row('system', '会话', p.session_id + ' · ' + p.workspace + ' · ' + p.mode + ' · ' + p.model);
      refresh();
      break;
    case 'phase': paintState(p.state); break;
    case 'user_message':
      row('user', p.queued ? (p.steered ? '你（插话·已入队）' : '你（已入队）') : '你', p.text);
      break;
    case 'token': {
      const mid = p.message_id || 'a';
      if (!S.live[mid]) S.live[mid] = row('assistant', 'agent', '');
      const b = S.live[mid];
      const stick = atBottom();
      b.textContent += (p.delta || '');
      if (stick) stream.scrollTop = stream.scrollHeight;
      break;
    }
    case 'thinking':
      row('system', '思考', p.delta || p.text || '');
      break;
    case 'message':
      if (p.role === 'assistant' && p.message_id && S.live[p.message_id]) {
        if (p.content) S.live[p.message_id].textContent = p.content;
        delete S.live[p.message_id];
      } else if (p.role === 'assistant' && p.content) {
        row('assistant', 'agent', p.content);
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
    case 'tool_call': {
      const c = card();
      const head = el('div', 'head');
      head.appendChild(el('span', 'name', p.name));
      head.appendChild(el('span', null, '轮 ' + p.round));
      head.appendChild(el('span', 'badge', '运行中'));
      c.appendChild(head);
      c.appendChild(el('pre', null, JSON.stringify(p.args, null, 2)));
      S.cards[p.tool_use_id] = c;
      break;
    }
    case 'tool_result': {
      const c = S.cards[p.tool_use_id];
      if (c) {
        c.className = 'card ' + (p.ok ? 'ok' : 'fail');
        const badge = c.querySelector('.badge');
        badge.textContent = (p.ok ? '成功' : '失败') + ' · ' + p.duration_ms + 'ms' + (p.truncated ? ' · 已截断' : '');
        badge.className = 'badge ' + (p.ok ? 'ok' : 'fail');
        c.appendChild(el('pre', null, p.text || '(空)'));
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
    case 'subagent_start':
      row('system', '子 Agent 派发', JSON.stringify(p));
      break;
    case 'subagent_done': {
      const c = card(p.status === 'completed' ? 'ok' : 'fail');
      c.appendChild(el('div', 'head', '子 Agent 回执 · ' + (p.task_id || '') + ' · ' + (p.status || '')));
      c.appendChild(el('pre', null, JSON.stringify(p, null, 2)));
      break;
    }
    default: break;
  }
}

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
  acts.append(y, n, scope, reason, el('span', 'kbd', '超时 ' + Math.round((p.timeout_ms || 0) / 1000) + 's 自动拒绝'));
  box.appendChild(acts);
  $('approvals').appendChild(box);
  S.approvals[p.request_id] = box;
  y.focus();
}

function removeApproval(id) {
  const box = S.approvals[id];
  if (box) { box.remove(); delete S.approvals[id]; }
}

async function resolve(id, decision, scope, reason) {
  try {
    await api('/sessions/' + S.id + '/approvals/' + id, {
      method: 'POST', body: JSON.stringify({ decision, scope, reason })
    });
    removeApproval(id);
  } catch (e) {
    row('error', '审批失败', e.message);
  }
}

function firstApproval() {
  const keys = Object.keys(S.approvals);
  return keys.length ? keys[0] : null;
}

async function send() {
  const raw = input.value;
  const text = S.paste ? raw.replace(PASTE_TOKEN, S.paste) : raw;
  if (!text.trim()) return;
  S.history.push(text);
  S.histIdx = S.history.length;
  input.value = '';
  clearPaste();
  autoGrow();
  hideSuggest();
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
        body: JSON.stringify({ text, priority: $('steer').checked ? 'HIGH' : 'NORMAL' })
      });
    }
  } catch (e) {
    row('error', '提交失败', e.message);
  }
}

const PASTE_TOKEN = '[[PASTED]]';

function clearPaste() {
  S.paste = null;
  $('pendingPaste').className = 'paste hidden';
  $('pendingPaste').textContent = '';
}

function autoGrow() {
  input.style.height = 'auto';
  input.style.height = Math.min(220, input.scrollHeight) + 'px';
}

async function newSession() {
  const s = await api('/sessions', { method: 'POST', body: JSON.stringify({}) });
  S.id = s.session_id;
  S.lastEventId = 0;
  S.live = {}; S.cards = {};
  Object.keys(S.approvals).forEach(removeApproval);
  paintSnapshot(s);
  connect();
  loadCommands();
}

async function loadCommands() {
  if (!S.id) return;
  try {
    const r = await api('/commands?session_id=' + S.id);
    S.commands = r.commands || [];
    (r.warnings || []).forEach((w) => row('warn', '命令加载告警', w));
  } catch (e) { /* 目录失败时补全为空，不阻断输入 */ }
}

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
  const text = (ev.clipboardData || window.clipboardData).getData('text');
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
  if (ev.key === 'Escape') { ev.preventDefault(); interrupt(); }
});

async function interrupt() {
  if (!S.id) return;
  try {
    await api('/sessions/' + S.id + '/interrupt', { method: 'POST' });
    row('warn', '中断', '已请求中断（Esc）；后台进程需销毁会话才强杀');
  } catch (e) { row('error', '中断失败', e.message); }
}

$('btnSend').onclick = send;
$('btnInterrupt').onclick = interrupt;
$('btnNew').onclick = async () => {
  if (S.id) {
    try { await api('/sessions/' + S.id, { method: 'DELETE' }); } catch (e) { /* 已销毁 */ }
  }
  stream.textContent = '';
  await newSession();
};

(async function boot() {
  try {
    const h = await api('/health');
    row('system', '就绪', 'home ' + h.home + ' · 默认模型 ' + h.default_model
      + ' · MCP ' + (h.mcp_servers.length ? h.mcp_servers.join(', ') : '未配置'));
  } catch (e) {
    row('error', '服务不可达', e.message);
    return;
  }
  await newSession();
  input.focus();
  setInterval(refresh, 5000);
})();