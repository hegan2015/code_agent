import { renderChangesPanel } from './changes.js';
import { changeStats, inlineChangePreview, openFileDiff } from './diff.js';
import { jumpToPreview } from './panels.js';
import { $, S, autoGrow, el, input, stream } from './state.js';
import { closeCompletedSteps, closeThinking, ensureAgentStep, finishTimeline, push, refreshTimelineCount, scrollStick, stampRoundSecs, timelineAppend, uiNow, updateAgentStep, updateTurnSummary } from './timeline.js';
/* ── 消息行 ───────────────────────────────────────── */
export function row(kind, who, text, target = null) {
  const r = el('div', 'row ' + kind);
  r.appendChild(el('div', 'who', who));
  const b = el('div', 'body', text === undefined ? '' : text);
  r.appendChild(b);
  if (kind === 'user' || kind === 'assistant') addMsgActs(r, b, kind);
  if (target) target.appendChild(r);
  else push(r);
  return b;
}
export function mdBody(b, text) { b.innerHTML = MD.render(text); MD.bindCopy(b); }

/* 用户附图：新版事件带落盘附件 URL；旧轨迹只有 message 记录里的 dataURL，也一并回显 */
export function rowWithImages(kind, who, text, images) {
  const b = row(kind, who, text);
  attachUserImages(b, images);
  return b;
}

export function attachUserImages(body, images) {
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
export function openImageViewer(url, name) {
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
export function closeImageViewer() {
  const ov = $('imgViewer');
  if (!ov) return;
  ov.classList.add('hidden');
  const im = $('imgViewerImg');
  if (im) im.removeAttribute('src');
}

/* 子代理回执正文是结构化 JSON：时间线只留标题行与终态，细节以子任务卡为准 */
export function clipReceipt(text) {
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
export function addMsgActs(r, b, kind) {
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
export function msgCopyText(r, b) {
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
export function shapeResultSummary(row, ledger) {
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

export function ledgerModel(text, ledger) {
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

export function parseLedgerText(text) {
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
export function splitOpenLedgerItems(s) {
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

export function splitLedgerItems(s) {
  return String(s || '').split(/[；;]\s*/).map((x) => x.trim()).filter(Boolean);
}

export function splitLedgerNote(s) {
  const m = String(s).match(/^(.*?)\s*[（(]([^（）()]*)[)）]\s*$/);
  return m ? { text: m[1].trim(), note: m[2].trim() } : { text: String(s).trim(), note: '' };
}

export function renderLedgerBlock(model) {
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

export function ledgerChip(kind, num, label) {
  const chip = el('span', 'ledger-chip ' + kind);
  chip.appendChild(el('b', '', String(num)));
  chip.appendChild(el('span', 'ledger-chip-label', label));
  return chip;
}

export function ledgerGroup(title, items, kind) {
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

export function ledgerCopyText(model) {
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
export function argSummary(name, args) {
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
export const FILE_TOOLS = new Set(['WriteFile', 'EditFile']);
export const TOOL_LABELS = {
  WriteFile: '写入文件', EditFile: '编辑文件', Write: '写入文件', Edit: '编辑文件',
  ReadFile: '读取文件', Read: '读取文件', Bash: '终端命令', Shell: '终端命令',
  Glob: '搜索文件', Grep: '搜索内容', WebFetch: '抓取网页', WebSearch: '联网搜索',
  Task: '子任务', Browser: '浏览器', TodoWrite: '更新待办', TodoList: '更新待办'
};
export function toolLabel(name) { return TOOL_LABELS[name] || name; }
export function finalizeTurnSteps(turnRounds, status = 'ok') {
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
export function fileToolCard(p) {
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
export function updateFileToolResult(item, p) {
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
export function toolCard(p) {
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
export function eventCard(kind, tone, title, glyph, badge, target = null) {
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
export function eventMeta(head, text) {
  head.insertBefore(el('span', 'event-meta', text), head.querySelector('.event-badge'));
}
export function eventMetric(label, value) {
  const stat = el('span', 'event-stat');
  stat.appendChild(el('span', 'event-stat-label', label));
  stat.appendChild(el('strong', null, value));
  return stat;
}
export function eventMetrics(items) {
  const row = el('div', 'event-metrics');
  items.forEach(([label, value]) => row.appendChild(eventMetric(label, value)));
  return row;
}
export function eventDetails(label, text, open = false) {
  const d = el('details', 'event-details');
  if (open) d.open = true;
  d.appendChild(el('summary', null, label));
  d.appendChild(el('pre', null, text));
  return d;
}
export function fmtEventNumber(value) {
  return Number(value || 0).toLocaleString('en-US');
}
/* 压缩事件只占一行：token 数字用 k/M 短格式，摘要与告警按需展开。 */
export function fmtTok(value) {
  const n = Number(value || 0);
  if (n >= 1000000) return (Math.round(n / 100000) / 10) + 'M';
  if (n >= 1000) return (Math.round(n / 100) / 10) + 'k';
  return String(n);
}
export function compactLine(tone, glyph, text) {
  const box = el('div', 'compact-line tone-' + tone);
  const main = el('div', 'compact-main');
  main.appendChild(el('span', 'compact-glyph', glyph));
  main.appendChild(el('span', 'compact-text', text));
  box.appendChild(main);
  push(box);
  return box;
}
export function compactDetails(label, text) {
  const d = el('details', 'compact-details');
  d.appendChild(el('summary', null, label));
  d.appendChild(el('pre', null, text));
  return d;
}
/* compressed 事件与 /compact 命令的 data 结构一致，共用同一行文案。
 * 连续压缩（回放或长任务常见一口气十几次）合并为一行，避免把消息流冲散。 */
export function compactOutcomeLine(p) {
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
/* /compact、/model 预压缩走 command_result 收尾；轮次结束/出错也要清掉未收尾的压缩中卡片。 */
export function clearCompacting() {
  if (S.compactingCard) { S.compactingCard.remove(); S.compactingCard = null; }
}
