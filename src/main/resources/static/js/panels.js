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
/* ── 诊断面板用量段：跨会话聚合，数据来自 /api/usage ── */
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
/* ── 诊断面板：用量 / 运行指标 / auto 路由 / 索引 / 百科 / LSP（顺序与原生 DiagnosticsPane 对齐） ── */
export async function loadUsage() {
  const body = $('usageBody');
  body.textContent = '加载中…';
  const sid = S.id;
  const wsQuery = sid ? '?session_id=' + encodeURIComponent(sid) : '';
  const [usageR, metricsR, modelsR, settingsR, indexR, wikiR, lspR] = await Promise.allSettled([
    api('/usage?days=30'),
    api('/metrics'),
    api('/models' + wsQuery),
    api('/settings'),
    api('/index/status' + wsQuery),
    api('/wiki' + wsQuery),
    api('/lsp/status' + wsQuery),
  ]);
  if (S.id !== sid || $('usage').classList.contains('hidden')) return;
  body.textContent = '';
  const errors = [];
  const reasonOf = (r) => (r.reason && r.reason.message) || String(r.reason);

  const sec = (label) => {
    const s = el('div', 'mon-sec');
    s.appendChild(el('div', 'mon-label', label));
    body.appendChild(s);
    return s;
  };
  const empty = (s, text) => s.appendChild(el('div', 'mon-empty', text));
  const kv = (s, label, value, title) => {
    const r = el('div', 'mon-row');
    const head = el('div', 'mon-head');
    head.appendChild(el('div', 'mon-title', label));
    head.appendChild(el('div', 'mon-sub', value));
    r.appendChild(head);
    if (title) r.title = title;
    s.appendChild(r);
    return r;
  };
  const fmtM = (n) => (Number(n || 0) / 1e6).toFixed(2) + 'M';
  const pct = (hit) => (hit == null ? '-' : (Number(hit) * 100).toFixed(1) + '%');
  const ratio = (v) => String(Number(v));
  const fmtMs = (v) => {
    if (v == null || !Number.isFinite(Number(v))) return '-';
    const d = Number(v);
    return d >= 1000 ? (d / 1000).toFixed(2) + 's' : Math.round(d) + 'ms';
  };
  const fmtUptime = (s) => {
    const v = Number(s || 0);
    if (v >= 3600) return (v / 3600).toFixed(1) + 'h';
    if (v >= 60) return (v / 60).toFixed(1) + 'm';
    return Math.round(v) + 's';
  };
  const fmtBytesDiag = (n) => {
    const v = Number(n || 0);
    if (v >= 1048576) return (v / 1048576).toFixed(1) + ' MB';
    if (v >= 1024) return (v / 1024).toFixed(1) + ' KB';
    return v + ' B';
  };

  /* 1) 用量（近 N 天 + 工具/重复读取 TOP + 会话明细） */
  const u = usageR.status === 'fulfilled' ? usageR.value : null;
  const days = u && u.days != null ? u.days : 30;
  const t = u && u.totals;
  const usec = sec('用量 · 近 ' + days + ' 天' + (t ? ' · ' + (t.sessions || 0) + ' 个会话' : ''));
  if (usageR.status === 'rejected') errors.push('用量：' + reasonOf(usageR));
  if (!t) {
    empty(usec, usageR.status === 'rejected' ? '读取失败：' + reasonOf(usageR) : '暂无用量数据');
  } else {
    kv(usec, '轮次 / 对话', (t.rounds || 0) + ' 轮 · ' + (t.turns || 0) + ' 次提交');
    kv(usec, '输入 / 输出', fmtM(t.prompt_tokens) + ' / ' + fmtM(t.completion_tokens)
      + (t.in_out_ratio != null ? ' · 比 ' + ratio(t.in_out_ratio) + ':1' : ''));
    kv(usec, '缓存命中', pct(t.cache_hit_rate));
    kv(usec, '金额', '¥' + Number(t.cost || 0).toFixed(4) + '（各会话累计值之和'
      + (t.fx_usd_cny != null ? '，USD 按 ' + ratio(t.fx_usd_cny) + ' 折算' : '') + '）');
    if (Number(t.cost_unconverted || 0) > 0) {
      kv(usec, '未折算金额', Number(t.cost_unconverted).toFixed(4) + '（缺分币种明细，未计入上方总额）');
    }
    kv(usec, '工具调用 / 结果字符', (t.tool_calls || 0) + ' 次 · ' + fmtM(t.tool_result_chars) + ' 字符');
    if (t.cost_basis) usec.appendChild(el('div', 'mon-sub', t.cost_basis));

    const tools = u.top_tools || [];
    if (tools.length) {
      usec.appendChild(el('div', 'diag-sub', '工具用量 TOP'));
      tools.forEach((x) => kv(usec, x.name, (x.calls || 0) + ' 次'));
    }
    const reads = u.top_read_files || [];
    if (reads.length) {
      usec.appendChild(el('div', 'diag-sub', '重复读取 TOP（读得越多越值得做摘要/台账）'));
      reads.forEach((x) => kv(usec, x.path, (x.reads || 0) + ' 次', x.path));
    }
    const list = u.sessions || [];
    if (list.length) {
      usec.appendChild(el('div', 'diag-sub', '会话明细（按金额降序）'));
      list.forEach((s) => {
        const r = el('div', 'mon-row');
        const head = el('div', 'mon-head');
        const title = el('span', 'mon-title', s.id);
        title.title = s.id;
        head.append(title, el('span', 'mon-sub', '¥' + Number(s.cost || 0).toFixed(4)));
        r.appendChild(head);
        const bits = [s.rounds + ' 轮', s.turns + ' 提交',
          'in ' + fmtM(s.prompt_tokens), 'out ' + fmtM(s.completion_tokens)];
        if (s.cache_hit_rate != null) bits.push('缓存 ' + pct(s.cache_hit_rate));
        bits.push(s.tool_calls + ' 工具', s.compressions + ' 压缩');
        if (s.subagents) bits.push(s.subagents + ' 子代理');
        r.appendChild(el('div', 'mon-sub', bits.join(' · ')));
        if (s.last_active) r.appendChild(el('div', 'mon-sub', String(s.last_active)));
        usec.appendChild(r);
      });
    }
  }

  /* 2) 运行指标（本进程，/api/metrics） */
  const m = metricsR.status === 'fulfilled' ? metricsR.value : null;
  const msum = m && m.summary;
  const msec = sec('运行指标（本进程，/api/metrics）');
  if (metricsR.status === 'rejected') errors.push('指标：' + reasonOf(metricsR));
  if (!msum) {
    empty(msec, metricsR.status === 'rejected' ? '读取失败：' + reasonOf(metricsR) : '暂无运行指标');
  } else {
    const ll = msum.llm_latency || {};
    const ttft = msum.ttft || {};
    const tl = msum.tool_latency || {};
    kv(msec, '运行时长 / 轮次', fmtUptime(m.uptime_s) + ' · ' + (msum.rounds || 0) + ' 轮');
    kv(msec, '模型调用', (msum.llm_calls || 0) + ' 次 · 均值 ' + fmtMs(ll.avg_ms) + ' · p95 ' + fmtMs(ll.p95_ms));
    kv(msec, '首字延迟 TTFT', '均值 ' + fmtMs(ttft.avg_ms) + ' · p50 ' + fmtMs(ttft.p50_ms)
      + ' · p95 ' + fmtMs(ttft.p95_ms) + ' · p99 ' + fmtMs(ttft.p99_ms));
    kv(msec, 'Token', '输入 ' + fmtM(msum.prompt_tokens) + ' · 输出 ' + fmtM(msum.completion_tokens)
      + ' · 缓存 ' + fmtM(msum.cached_tokens));
    kv(msec, '缓存命中', pct(msum.cache_hit_ratio));
    kv(msec, '工具调用', (msum.tool_calls || 0) + ' 次 · 均值 ' + fmtMs(tl.avg_ms) + ' · p95 ' + fmtMs(tl.p95_ms));
    kv(msec, '压缩 / 无进展', (msum.compactions || 0) + ' 次压缩 · 警告 '
      + (msum.no_progress_warns || 0) + ' · 熔断 ' + (msum.no_progress_blocks || 0));
  }

  /* 3) 模型路由 auto */
  const auto = modelsR.status === 'fulfilled' && modelsR.value ? modelsR.value.auto : null;
  const asec = sec('模型路由 auto' + (sid ? ' · 当前会话' : ' · 进入会话看实际选择'));
  if (modelsR.status === 'rejected') errors.push('路由：' + reasonOf(modelsR));
  if (!auto) {
    empty(asec, modelsR.status === 'rejected' ? '读取失败：' + reasonOf(modelsR) : '暂无路由信息');
  } else {
    const head = el('div', 'model-name', '强模型 ' + (auto.strong || '-') + ' · 默认 ' + (auto.default || '-'));
    asec.appendChild(head);
    [['工作', 'work'], ['计划', 'plan'], ['轻量', 'light']].forEach(([label, key]) => {
      const d = auto[key];
      if (!d || d.model == null) return;
      const r = el('div', 'diag-row');
      const lb = el('span', 'gear-mini', label);
      lb.style.width = '44px';
      lb.style.flex = 'none';
      const mo = el('span', 'diag-model', d.model || '默认');
      const rs = el('span', 'diag-ext', d.reason || '');
      if (d.fallbacks && d.fallbacks.length) rs.title = '备选 ' + d.fallbacks.join(' → ');
      r.append(lb, mo, rs);
      asec.appendChild(r);
    });
    if (auto.note) asec.appendChild(el('div', 'settings-note', auto.note));
  }

  /* 4) 向量索引 / 语义检索（含重建 + 可折叠的 Web 端全局索引配置） */
  const isec = sec('向量索引 / 语义检索');
  const idxSummary = el('div', 'model-name');
  const idxBuilt = el('div', 'gear-mini');
  const idxNote = el('div', 'gear-mini diag-warn');
  const idxActions = el('div', 'diag-actions');
  const rebuild = el('button', 'ghost mini', '重建索引');
  const idxDir = el('span', 'diag-ext');
  const rebuildMsg = el('div', 'gear-mini');
  idxActions.append(rebuild, idxDir);
  isec.append(idxSummary, idxBuilt, idxNote, idxActions, rebuildMsg);
  const paintIdx = (r) => {
    if (!r) {
      idxSummary.textContent = '暂无索引状态';
      idxSummary.className = 'mon-empty';
      idxBuilt.classList.add('hidden');
      idxNote.classList.add('hidden');
      idxDir.classList.add('hidden');
      return;
    }
    idxSummary.className = 'model-name';
    idxSummary.textContent = (r.enabled !== false ? '启用' : '关闭')
      + ' · embedder ' + (r.embedder || '未建')
      + ' · ' + (r.files || 0) + ' 文件 / ' + (r.chunks || 0) + ' chunks';
    idxBuilt.textContent = r.built_at ? '构建 ' + r.built_at : '';
    idxBuilt.classList.toggle('hidden', !r.built_at);
    idxNote.textContent = r.note || '';
    idxNote.classList.toggle('hidden', !r.note);
    idxDir.textContent = r.dir || '';
    idxDir.title = r.dir || '';
    idxDir.classList.toggle('hidden', !r.dir);
  };
  if (indexR.status === 'rejected') errors.push('索引：' + reasonOf(indexR));
  paintIdx(indexR.status === 'fulfilled' ? indexR.value : null);

  const gs = settingsR.status === 'fulfilled' ? settingsR.value : null;
  const idxCfg = (gs && gs.merged && gs.merged.index) || {};
  const idxDetails = el('details', 'raw-details diag-index-config');
  idxDetails.appendChild(el('summary', null, '索引设置（全局 settings.index）'));
  const idxForm = el('div', 'diag-index-form');
  const ien = el('input');
  ien.type = 'checkbox';
  ien.checked = idxCfg.enabled !== false;
  const ienLabel = el('label', 'settings-check');
  ienLabel.append(ien, el('span', null, '启用索引'));
  const emb = el('select', 'gear-select');
  [['auto', 'auto（配了远程用远程，否则本地）'], ['local', 'local（确定性 TF-IDF）'],
   ['remote', 'remote（OpenAI 兼容 embeddings）']].forEach(([v, txt]) => {
    const o = el('option', null, txt);
    o.value = v;
    emb.appendChild(o);
  });
  emb.value = idxCfg.embedder || 'auto';
  emb.style.width = 'auto';
  const saveIdx = el('button', 'ghost mini', '保存索引设置');
  saveIdx.onclick = async () => {
    saveIdx.disabled = true;
    try {
      await api('/settings', { method: 'POST', body: JSON.stringify({ index: { enabled: ien.checked, embedder: emb.value } }) });
      rebuildMsg.className = 'gear-mini';
      rebuildMsg.textContent = '索引设置已保存（下次检索或重建后生效）';
      row('system', '诊断', '索引设置已保存（下次检索生效）');
      const latest = await api('/index/status' + wsQuery);
      if (S.id === sid) paintIdx(latest);
    } catch (e) {
      rebuildMsg.className = 'gear-mini diag-err';
      rebuildMsg.textContent = '索引设置保存失败：' + e.message;
      row('error', '设置失败', e.message);
    } finally {
      saveIdx.disabled = false;
    }
  };
  idxForm.append(ienLabel, emb, saveIdx);
  idxDetails.appendChild(idxForm);
  idxDetails.appendChild(el('div', 'settings-note', '未配远程端点时自动本地 TF-IDF 兜底；检索为向量+字面混合召回。'));
  isec.appendChild(idxDetails);

  rebuild.onclick = async () => {
    rebuild.disabled = true;
    rebuild.textContent = '重建中…';
    rebuildMsg.className = 'gear-mini';
    rebuildMsg.textContent = '索引重建中：远端 embedding 逐批请求，可能需要较长时间，可继续使用其他面板';
    try {
      const r = await api('/index/refresh', { method: 'POST', body: JSON.stringify(sid ? { session_id: sid } : {}) });
      if (S.id !== sid) return;
      paintIdx(r);
      rebuildMsg.textContent = r.note ? '索引重建完成 · ' + r.note : '索引重建完成';
      row('system', '诊断', rebuildMsg.textContent);
    } catch (e) {
      if (S.id !== sid) return;
      rebuildMsg.className = 'gear-mini diag-err';
      rebuildMsg.textContent = '索引重建失败：' + e.message;
      row('error', '索引重建失败', e.message);
    } finally {
      rebuild.disabled = false;
      rebuild.textContent = '重建索引';
    }
  };

  /* 5) 代码库百科 */
  const wsec = sec('代码库百科');
  const w = wikiR.status === 'fulfilled' ? wikiR.value : null;
  if (wikiR.status === 'rejected') errors.push('百科：' + reasonOf(wikiR));
  if (!w) {
    empty(wsec, wikiR.status === 'rejected' ? '读取失败：' + reasonOf(wikiR) : '尚未读取百科状态');
  } else if (w.exists) {
    const line = el('div', 'model-name', fmtBytesDiag(w.bytes) + ' · 更新于 ' + (w.modified_at || ''));
    line.title = w.modified_at || '';
    wsec.appendChild(line);
    if (w.plan_exists) wsec.appendChild(el('span', 'set-badge ok', 'wiki-plan 已配置'));
    if (w.hint) wsec.appendChild(el('div', 'gear-mini', w.hint));
  } else {
    wsec.appendChild(el('div', 'gear-mini', w.hint || '尚未生成'));
  }

  /* 6) LSP 生效服务 */
  const l = lspR.status === 'fulfilled' ? lspR.value : null;
  const lservers = l && Array.isArray(l.servers) ? l.servers : [];
  const lsec = sec('LSP 生效服务' + (lservers.length ? ' · ' + lservers.length : ''));
  if (lspR.status === 'rejected') errors.push('LSP：' + reasonOf(lspR));
  if (!l) {
    empty(lsec, lspR.status === 'rejected' ? '读取失败：' + reasonOf(lspR) : '暂无 LSP 状态');
  } else if (!lservers.length) {
    empty(lsec, l.hint || '未配置且 PATH 未发现语言服务');
  } else {
    lservers.forEach((sv) => {
      const r = el('div', 'diag-row');
      const dot = el('span', 'diag-dot' + (sv.running ? ' on' : ''));
      dot.title = sv.running ? '运行中' : '未运行';
      r.appendChild(dot);
      r.appendChild(el('span', 'model-name', sv.name || ''));
      r.appendChild(el('span', 'diag-ext', (sv.extensions || []).join(',')));
      const badge = el('span', 'set-badge', sv.source === 'detected' ? 'PATH 发现' : '配置');
      badge.style.marginLeft = 'auto';
      r.appendChild(badge);
      lsec.appendChild(r);
    });
  }

  if (errors.length) {
    const errEl = el('div', 'diag-err', errors.join('；'));
    errEl.title = errEl.textContent;
    body.appendChild(errEl);
  }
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
