import { CHG_CONTEXT, CHG_LINE_CAP } from './changes.js';
import { row } from './messages.js';
import { jumpToPreview } from './panels.js';
import { $, S, el } from './state.js';
/* ── 行级 diff：唯一口径 ───────────────────────────
   清单行数、详情头部计数、变更高亮都从 diffRows 出，与原生 DiffViewer 同算法：
   先剥公共前后缀，再对中段做 LCS（跨多 hunk 的前后缀跨度会把未改动的整段算成增删）。 */
export const DIFF_CACHE_MAX = 24;
export const diffCache = new Map();
export function diffTextLines(value) {
  const text = String(value == null ? '' : value).replace(/\r\n/g, '\n');
  if (!text) return [];
  const lines = text.split('\n');
  if (lines.length && lines[lines.length - 1] === '') lines.pop();
  return lines;
}
export function hashText(s) {
  let h = 2166136261 >>> 0;
  for (let i = 0; i < s.length; i++) { h ^= s.charCodeAt(i); h = Math.imul(h, 16777619) >>> 0; }
  return h.toString(36);
}
export function diffRows(before, after) {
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
export function diffRowList(xs, ys) {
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
export function diffLcs(xs, ys) {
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
export function statsOfRows(rows) {
  let added = 0, removed = 0;
  for (const r of rows) {
    if (r.m === '+') added++;
    else if (r.m === '-') removed++;
  }
  return { added: added, removed: removed };
}
export function changeStats(before, after) {
  if (before == null || after == null) return { added: 0, removed: 0 };
  return statsOfRows(diffRows(before, after));
}
/* diff 行补左右行号，并按上下文窗口切出 hunk 区间（多段改动分别展示） */
export function numberRows(rows, ctx) {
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
export function hunkSegments(num, hunks, side) {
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
export function fullSegments(num, side, cap) {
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
export function segsNonEmpty(segs) { return segs.filter((s) => s.length); }
export function inlineChangePreview(change) {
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
export function diffPaneSegs(title, segs, mode) {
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
export function paintDiff(meta, body, change, mode, fullHint) {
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
export function syncDiffMode() {
  [['diffModeFull', 'full'], ['diffModeDiff', 'diff']].forEach(([id, mode]) => {
    const on = S.fileDiff.mode === mode;
    $(id).classList.toggle('on', on);
    $(id).setAttribute('aria-pressed', String(on));
  });
}
export function openFileDiff(path, record) {
  const rec = record || S.changes[path];
  if (!rec) return;
  S.fileDiff.path = path;
  S.fileDiff.record = rec;
  renderFileDiff();
  $('diffModal').classList.remove('hidden');
  $('diffClose').focus();
}
export function renderFileDiff() {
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
export function closeFileDiff() { $('diffModal').classList.add('hidden'); }
