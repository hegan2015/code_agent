import { api } from './api.js';
import { changeStats, paintDiff } from './diff.js';
import { mdBody, row } from './messages.js';
import { jumpToPreview } from './panels.js';
import { $, RT, S, el, input, pageHidden } from './state.js';
import { push, uiNow } from './timeline.js';
/* ── 执行与变更窗口 ───────────────────────────────── */
export const CHG_LINE_CAP = 6000;
export const CHG_CONTEXT = 3;

export function turnElapsedMs() {
  if (S.turnFinished && S.turnElapsedMs != null) return S.turnElapsedMs;
  if (!S.turnStartedAt) return 0;
  return uiNow() - S.turnStartedAt;
}
export function fmtElapsed(ms) {
  const s = Math.max(0, Math.round(ms / 1000));
  if (s < 60) return s + '秒';
  return Math.floor(s / 60) + '分' + String(s % 60).padStart(2, '0') + '秒';
}
function v2BlocksForTurn() {
  const t = RT.tl;
  if (!RT.v2 || !t.blocks || !t.order.length) return null;
  const tid = t.currentTurnId;
  const out = [];
  const ids = t.byTurn ? t.byTurn.get(tid) : null;
  if (ids) {
    for (const id of ids) {
      const b = t.blocks.get(id);
      if (b) out.push(b);
    }
    return out;
  }
  for (const id of t.order) {
    const b = t.blocks.get(id);
    if (b && b.turn_id === tid) out.push(b);
  }
  return out;
}
function v2ToolBlocks() {
  const blocks = v2BlocksForTurn();
  return blocks ? blocks.filter((b) => b.type === 'tool') : null;
}
function toolChange(b) {
  const path = (b.change && b.change.path) || b.path;
  if (!path) return null;
  let ch = b.change;
  if (!ch && b.state === 'ok' && b.name === 'WriteFile' && b.args && b.args.content !== undefined) {
    ch = { path, kind: 'created', before: '', after: String(b.args.content) };
  }
  if (!ch && b.state === 'ok' && b.name === 'EditFile' && b.args && b.args.old_string !== undefined) {
    ch = { path, kind: 'modified', before: String(b.args.old_string), after: String(b.args.new_string || ''), snippet: true };
  }
  return ch ? { path: ch.path || path, change: ch, state: b.state } : null;
}
function collectV2Changes() {
  const net = new Map();
  const failed = [];
  const failedAt = new Map();
  const running = [];
  v2ToolBlocks().forEach((b) => {
    const tc = toolChange(b);
    if (!tc) return;
    if (b.state === 'running') {
      if (!running.some((r) => r.path === tc.path)) running.push({ path: tc.path, round: 1 });
      return;
    }
    if (b.state === 'failed' || b.state === 'error') {
      failedAt.set(tc.path, (failedAt.get(tc.path) || 0) + 1);
      if (!failed.some((f) => f.path === tc.path)) failed.push({ path: tc.path, round: 1 });
      return;
    }
    const ch = Object.assign({ path: tc.path }, tc.change);
    const prev = net.get(tc.path);
    if (prev) {
      prev.change.after = ch.after;
      prev.change.after_truncated = ch.after_truncated;
    } else {
      net.set(tc.path, { path: tc.path, round: 1, change: ch });
    }
  });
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
export function collectTurnChanges() {
  if (RT.v2 && RT.tl.blocks && RT.tl.order.length) return collectV2Changes();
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
export function turnStatus(changes, v2Tools) {
  if (!changes) changes = collectTurnChanges();
  if (v2Tools === undefined) v2Tools = v2ToolBlocks();
  const toolFail = v2Tools
    ? v2Tools.filter((b) => b.state === 'failed' || b.state === 'error').length
    : [...S.turnTools].filter((card) => card.classList.contains('fail')).length;
  const failed = changes.failed.length + toolFail;
  if (!S.hasTools && !S.turnFinished) return { key: 'idle', text: '待开始', failed };
  if (S.turnFinished) return { key: failed ? 'fail' : 'ok', text: failed ? '失败' : '已完成', failed };
  return { key: 'running', text: '运行中', failed };
}
/* 完结轮次快照：新一轮开始前调用，保留文件变更供抽屉回看（提交仍只针对本轮）。 */
export function snapshotCompletedTurn() {
  if (!S.turnFinished || S.turnSnapshotTaken) return;
  S.turnSnapshotTaken = true;
  const changes = collectTurnChanges();
  if (!changes.files.length) return;
  const status = turnStatus();
  const v2Blocks = v2BlocksForTurn();
  const rounds = S.stepList.map((step) => step._round).filter(Boolean);
  const from = rounds.length ? Math.min(...rounds) : 1;
  const to = S.turnTotal || Math.max(from, ...rounds, 1);
  const started = S.turnStartedAt ? new Date(S.turnStartedAt) : new Date();
  S.turnSeq += 1;
  const v2Tools = v2ToolBlocks() || [];
  const toolCount = v2Blocks
    ? v2Tools.length
    : S.turnTools.size + S.stepList.reduce((n, step) => n + step._list.querySelectorAll('.change-item').length, 0);
  S.turnChanges.push({
    id: 'turn-' + S.turnSeq,
    time: started.toLocaleTimeString('zh-CN', { hour12: false, hour: '2-digit', minute: '2-digit' }),
    rounds: from === to ? String(from) : from + '–' + to,
    files: changes.files,
    added: changes.added, removed: changes.removed,
    toolCount: toolCount,
    failed: status.failed, status: status.key, statusText: status.text,
    elapsed: turnElapsedMs()
  });
  if (S.turnChanges.length > 20) S.turnChanges.splice(0, S.turnChanges.length - 20);
}
export function activeChangeSet() {
  const hit = S.turnChanges.find((t) => t.id === S.chg.scope);
  return hit || collectTurnChanges();
}
export function isHistoryScope() {
  return S.chg.scope !== 'current' && S.turnChanges.some((t) => t.id === S.chg.scope);
}
export function renderScopeOptions(currentCount) {
  const sel = $('chgScope');
  if (!sel) return;
  sel.textContent = '';
  const currentFiles = currentCount != null ? currentCount : collectTurnChanges().files.length;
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
export function renderChangesPanel() {
  if (!S.chg.open) return;
  const historical = isHistoryScope();
  const snap = historical ? S.turnChanges.find((t) => t.id === S.chg.scope) : null;
  const changes = historical ? { files: snap.files, running: [], failed: [], added: snap.added, removed: snap.removed }
    : collectTurnChanges();
  const v2Tools = historical ? null : v2ToolBlocks();
  const status = historical ? { key: snap.status, text: snap.statusText, failed: snap.failed }
    : turnStatus(changes, v2Tools);
  const stateEl = $('chgState');
  stateEl.textContent = historical ? '历史轮次 · ' + snap.statusText : status.text;
  stateEl.dataset.state = status.key;
  $('chgElapsed').textContent = historical
    ? fmtElapsed(snap.elapsed)
    : status.key === 'idle' ? '0秒' : fmtElapsed(turnElapsedMs());

  renderScopeOptions(historical ? collectTurnChanges().files.length : changes.files.length);

  const head = $('chgHeadStats');
  head.textContent = '';
  const chip = (label, value) => {
    const c = el('span', 'chg-chip', label);
    if (value !== undefined) c.appendChild(el('b', null, String(value)));
    head.appendChild(c);
  };
  /* 文件工具也计入工具数：change-item 与工具调用一一对应。 */
  const fileToolCalls = S.stepList.reduce((n, step) => n + step._list.querySelectorAll('.change-item').length, 0);
  chip('工具', historical ? snap.toolCount : (v2Tools ? v2Tools.length : S.turnTools.size + fileToolCalls));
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
      renderCommitMeta(changes.files);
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
  renderCommitMeta(historical ? null : changes.files);
}

/* ── 变更闭环：勾选提交 ───────────────────────────── */
export function selectedCommitFiles() {
  return collectTurnChanges().files.map((f) => f.path).filter((p) => !S.chg.unchecked.has(p));
}
export function renderCommitMeta(files) {
  const historical = isHistoryScope();
  let all = 0;
  let picked = 0;
  if (!historical) {
    const list = files || collectTurnChanges().files;
    all = list.length;
    picked = list.filter((f) => !S.chg.unchecked.has(f.path)).length;
  }
  $('chgSelMeta').textContent = historical ? '历史轮次 · 仅供查看'
    : all ? picked + ' / ' + all + ' 已勾选' : '暂无文件';
  $('chgMsg').disabled = historical;
  [['chgCommit', false], ['chgCommitPush', true]].forEach(([id]) => {
    const btn = $(id);
    if (btn) btn.disabled = S.chg.busy || historical || picked === 0;
  });
}
export function showCommitOut(text) {
  const out = $('chgCommitOut');
  out.textContent = text;
  out.classList.toggle('hidden', !text);
}
export async function commitChanges(push) {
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

/* ── 计划确认卡 ───────────────────────────────────── */
export const READONLY_INTENTS = new Set(['QUESTION', 'ANALYZE', 'LOCATE', 'REPORT']);
/* 只在「真的是计划」时弹卡：只读意图、缺三件套、与上次计划同文都不打扰用户。 */
export function shouldRenderPlanCard(p) {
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
export function renderPlanCard(text) {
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
export async function approvePlan(card, btn) {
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
export function renderChangesDiff(changes) {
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
export function syncChgMode() {
  [['chgModeFull', 'full'], ['chgModeDiff', 'diff']].forEach(([id, mode]) => {
    const on = S.chg.mode === mode;
    $(id).classList.toggle('on', on);
    $(id).setAttribute('aria-pressed', String(on));
  });
}
export function openChangesPanel(path) {
  if (path) { S.chg.scope = 'current'; S.chg.selected = path; S.chg.follow = false; }
  S.chg.open = true;
  if (chgRenderTimer) { clearTimeout(chgRenderTimer); chgRenderTimer = 0; }
  $('changesModal').classList.remove('hidden');
  syncChgMode();
  renderChangesPanel();
  if (!S.chg.timer) {
    S.chg.timer = setInterval(() => {
      if (pageHidden()) return;
      if (S.chg.open && !S.turnFinished && (S.hasTools || S.turnStartedAt)) {
        $('chgElapsed').textContent = fmtElapsed(turnElapsedMs());
      }
    }, 1000);
  }
}
let chgRenderTimer = 0;
export function scheduleChangesPanel() {
  if (!S.chg.open || chgRenderTimer) return;
  chgRenderTimer = setTimeout(() => {
    chgRenderTimer = 0;
    if (S.chg.open) renderChangesPanel();
  }, 120);
}
export function closeChangesPanel() {
  S.chg.open = false;
  $('changesModal').classList.add('hidden');
  if (S.chg.timer) { clearInterval(S.chg.timer); S.chg.timer = 0; }
  if (chgRenderTimer) { clearTimeout(chgRenderTimer); chgRenderTimer = 0; }
}
export function resultChangesBlock(files) {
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
