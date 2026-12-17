import { api } from './api.js';
import { fmtEventNumber, row } from './messages.js';
import { paintNeedsBadge, switchLive, syncPanelWidth } from './sessions.js';
import { $, S, closeMenus, el, pageHidden } from './state.js';
import { refresh } from './view.js';
/* ── 任务监控面板（参考 Qoder task-monitor） ─────── */
export function paintMonitorBadge() {
  const hot = S.sessData.live.filter((s) => s.state === 'RUNNING' || s.state === 'AWAITING_APPROVAL').length;
  $('btnMonitor').textContent = hot ? '监控 · ' + hot : '监控';
  $('btnMonitor').classList.toggle('hot', hot > 0);
}
export function closeExplorer() {
  hidePreview();
  $('explorer').classList.add('hidden');
  document.body.classList.remove('files-open');
  syncPanelWidth();
}
export function closeMonitor() {
  $('monitor').classList.add('hidden');
  document.body.classList.remove('monitor-open');
  clearInterval(S.monitorTimer);
  S.monitorTimer = null;
  syncPanelWidth();
}
export function toggleMonitor() {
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
    S.monitorTimer = setInterval(() => { if (!pageHidden()) refreshMonitor(); }, 3000);
  } else {
    closeMonitor();
  }
}
/* ── 用量面板：跨会话聚合，数据来自 /api/usage ── */
export function estimateNote() {
  const p = S.costEstimate;
  if (!p || p.priced === false) return '';
  const amt = Number(p.amount || 0);
  const cur = String(p.currency || 'CNY');
  const shown = cur.startsWith('CNY') ? '≈¥' + amt.toFixed(4)
    : cur.startsWith('USD') ? '$' + amt.toFixed(4) : amt.toFixed(4) + ' ' + cur;
  return '本轮预计 ' + shown + '（缓存命中 ' + Math.round(Number(p.hit_rate || 0) * 100)
    + '%，输出按 ' + Number(p.assumed_output_tokens || 0) + ' tokens 估）';
}
export function closeUsage() {
  const p = $('usage');
  if (!p) return;
  p.classList.add('hidden');
  document.body.classList.remove('monitor-open');
  syncPanelWidth();
}
export function toggleUsage() {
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
export async function loadUsage() {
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

  const met = sec('运行指标（本进程，/api/metrics）');
  try {
    const m = await api('/metrics');
    const sm = m.summary || {};
    const f = (v, d = 0) => Number(v || 0).toFixed(d);
    const ll = sm.llm_latency || {};
    const ttft = sm.ttft || {};
    const tl = sm.tool_latency || {};
    met.appendChild(row('模型调用', (sm.llm_calls || 0) + ' 次 · 均延迟 ' + f(ll.avg_ms) + 'ms · TTFT p50 '
      + f(ttft.p50_ms) + 'ms / p95 ' + f(ttft.p95_ms) + 'ms'));
    met.appendChild(row('Token / 缓存', '入 ' + fmtM(sm.prompt_tokens) + ' · 出 ' + fmtM(sm.completion_tokens)
      + ' · 缓存命中 ' + (sm.cache_hit_ratio == null ? '-' : (Number(sm.cache_hit_ratio) * 100).toFixed(1) + '%')));
    met.appendChild(row('工具 / 压缩 / 熔断', (sm.tool_calls || 0) + ' 次 · 均 ' + f(tl.avg_ms) + 'ms · 压缩 '
      + (sm.compactions || 0) + ' · 无进展预警 ' + (sm.no_progress_warns || 0) + ' / 熔断 '
      + (sm.no_progress_blocks || 0)));
  } catch (e) { met.appendChild(row('运行指标', '读取失败：' + e.message)); }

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

export async function refreshMonitor() {
  const body = $('monitorBody');
  let data;
  try { data = await api('/sessions'); }
  catch (e) { body.textContent = '加载失败：' + e.message; return; }
  S.sessData = { live: data.live || [], persisted: data.persisted || [], archived: data.archived || [] };
  paintMonitorBadge();
  paintNeedsBadge();

  let tasks = null;
  let tasksErr = null;
  if (S.id) {
    try { tasks = await api('/sessions/' + S.id + '/tasks') || []; }
    catch (e) { tasksErr = e.message || String(e); }
  }
  let teams = [];
  try { teams = await api('/teams') || []; }
  catch (e) { /* 团队目录失败不阻断面板 */ }

  const sig = JSON.stringify([S.id, S.sessData, tasks, tasksErr, teams]);
  if (sig === S.monitorSig) return;
  S.monitorSig = sig;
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
  } else if (tasksErr != null) {
    processes.appendChild(el('div', 'mon-empty', '加载失败：' + tasksErr));
    subagents.appendChild(el('div', 'mon-empty', '加载失败：' + tasksErr));
  } else {
    const rows = tasks || [];
    const bashTasks = rows.filter((t) => t.kind !== 'subagent');
    const agentTasks = rows.filter((t) => t.kind === 'subagent');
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
  }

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
}

/* ── 文件浏览面板（目录树 / 文件名搜索 / 预览） ───── */
/* 根标签展示当前会话 workspace；切换会话时面板重定位到新 workspace 根 */
export function paintExplorerRoot() {
  const w = S.workspace || '';
  const n = $('exRoot');
  n.textContent = w ? w.split('/').filter(Boolean).slice(-2).join('/') : '';
  n.title = w;
}
export function relocateExplorer() {
  paintExplorerRoot();
  if ($('explorer').classList.contains('hidden')) return;
  $('fileSearch').value = '';
  hidePreview();
  loadTree('');
}
export function toggleExplorer() {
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
export function setTreeCollapsed(collapsed) {
  $('explorer').classList.toggle('tree-collapsed', collapsed);
  $('btnTreeToggle').setAttribute('aria-expanded', String(!collapsed));
  $('btnTreeToggle').textContent = collapsed ? '展开目录' : '收起目录';
}
export let treeRevision = 0;
export let treeExpandBusy = false;
export function setTreeExpandBusy(busy, status = '') {
  treeExpandBusy = busy;
  $('btnTreeExpandAll').disabled = busy;
  $('btnTreeCollapseAll').disabled = busy;
  $('treeExpandStatus').textContent = status;
}
export async function loadTree(path, refresh) {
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
export function renderNodes(nodes, container, level) {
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
export async function expandWholeTree() {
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
export function collapseWholeTree() {
  treeRevision++;
  $('fileTree').querySelectorAll('.ft-node').forEach((row) => {
    if (typeof row.__expand === 'function') row.__expand(false);
  });
  setTreeExpandBusy(false, '已全部收起');
}
export function fileTreeRow(path) {
  return Array.from($('fileTree').querySelectorAll('.ft-node')).find((row) => row.dataset.path === path) || null;
}
export function selectFileTreeRow(path) {
  $('fileTree').querySelectorAll('.ft-node.selected').forEach((row) => row.classList.remove('selected'));
  const row = fileTreeRow(path);
  if (row) {
    row.classList.add('selected');
    row.scrollIntoView({ block: 'nearest' });
  }
}
export function fmtBytes(n) {
  if (n < 1024) return n + 'B';
  if (n < 1048576) return (n / 1024).toFixed(1) + 'K';
  return (n / 1048576).toFixed(1) + 'M';
}
/* 工具卡路径 → 文件面板：展开祖先目录、定位高亮并打开预览（workspace 外路径由服务端拒绝并明示） */
export async function jumpToPreview(path) {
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
export const FP_IMG_EXTS = ['png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp', 'ico', 'svg'];
export const FP_CODE_EXTS = new Set(['js', 'mjs', 'cjs', 'jsx', 'ts', 'mts', 'cts', 'tsx', 'java', 'py', 'pyw',
  'go', 'rs', 'c', 'h', 'cc', 'cpp', 'cxx', 'hpp', 'hh', 'cs', 'kt', 'kts', 'swift', 'rb', 'php', 'sh',
  'bash', 'zsh', 'fish', 'ps1', 'bat', 'cmd', 'sql', 'css', 'scss', 'sass', 'less', 'vue', 'svelte',
  'dart', 'scala', 'clj', 'cljs', 'ex', 'exs', 'erl', 'hrl', 'hs', 'lhs', 'lua', 'r', 'pl', 'pm',
  'groovy', 'gradle', 'dockerfile', 'makefile', 'gemfile', 'rake', 'graphql', 'gql', 'proto']);
export const FP_DATA_EXTS = new Set(['json', 'jsonc', 'yaml', 'yml', 'toml', 'xml', 'xsd', 'xsl', 'xslt', 'ini',
  'cfg', 'conf', 'config', 'properties', 'env', 'editorconfig', 'gitignore', 'gitattributes', 'npmrc']);
export const FP_TEXT_EXTS = new Set(['txt', 'text', 'log', 'out', 'err', 'md', 'markdown', 'rst', 'adoc', 'asciidoc',
  'html', 'htm', 'csv', 'tsv', 'sql', 'tex']);
export const FP_KEYWORDS = new Set(('as async await break case catch class const continue debugger declare default delete do else enum export extends false finally for from function if implements import in instanceof interface let new null package private protected public readonly return static super switch this throw true try type typeof undefined var void while with yield abstract asserts boolean byte char double final float implements int long native short strictfp synchronized throws transient volatile record sealed permits non-sealed').split(' '));
export let fpState = null;
export function fpExt(path) { const i = path.lastIndexOf('.'); return i < 0 ? '' : path.slice(i + 1).toLowerCase(); }
export function fpBase(path) { return path.split('/').pop().toLowerCase(); }
export function collapsePreview() {
  $('explorer').classList.remove('preview-expanded');
  document.body.classList.remove('preview-expanded');
  $('fpExpand').textContent = '展开';
  $('fpExpand').title = '展开预览';
  $('fpExpand').setAttribute('aria-expanded', 'false');
  syncPanelWidth();
}
export function hidePreview() {
  $('filePreview').classList.add('hidden');
  $('fpRich').textContent = '';
  $('explorer').classList.remove('preview-open');
  document.body.classList.remove('preview-open');
  collapsePreview();
}
export function fpHighlight(code, ext) {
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
export function fpParseRows(text, delimiter) {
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
export function fpRenderTable(text, delimiter) {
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
export function fpFormatLabel(ext) {
  if (FP_CODE_EXTS.has(ext)) return ext.toUpperCase();
  if (FP_DATA_EXTS.has(ext)) return ext.toUpperCase();
  if (ext === 'csv' || ext === 'tsv') return ext.toUpperCase() + ' 表格';
  return ext ? ext.toUpperCase() : '文本';
}
export async function previewFile(path) {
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
export function fpGutter(count) {
  if (count <= 0) return null;
  const g = el('span', 'fp-gutter');
  g.setAttribute('aria-hidden', 'true');
  g.textContent = Array.from({ length: count }, (_, i) => i + 1).join('\n');
  return g;
}
export function fpSetPlainPre(pre, text) {
  pre.textContent = '';
  const gutter = fpGutter(diffTextLines(text).length);
  if (gutter) pre.appendChild(gutter);
  pre.appendChild(el('code', 'fp-plain', text));
}
export function fpRenderRich(showSource) {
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
export async function runFileSearch() {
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
