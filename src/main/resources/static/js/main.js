import { api, modelDisplay } from './api.js';
import { firstApproval, resolve } from './approvals.js';
import { closeChangesPanel, commitChanges, fmtElapsed, openChangesPanel, renderChangesPanel, syncChgMode, turnElapsedMs } from './changes.js';
import { PASTE_TOKEN, applySuggest, clearPaste, hideSuggest, moveSuggest, readImageFile, send, triggerSuggest } from './compose.js';
import { closeFileDiff, renderFileDiff } from './diff.js';
import { toggleModeMenu, toggleModelMenu, toggleWtMenu } from './menus.js';
import { row } from './messages.js';
import { closeExplorer, closeMonitor, closeUsage, collapseWholeTree, expandWholeTree, fpRenderRich, fpState, hidePreview, loadTree, loadUsage, refreshMonitor, runFileSearch, setTreeCollapsed, toggleExplorer, toggleMonitor, toggleUsage } from './panels.js';
import { closeDrawer, closeDrawerIfOverlay, loadSessions, openDrawer, openNeedsInbox, openPersisted, panelMode, renderSessionList, setDrawer, setupPanelResizer, startFresh, switchLive, syncPanelWidth, wideScreen } from './sessions.js';
import { closeSessionSettings, closeSettings, openSessionSettings, openSettings } from './settings.js';
import { RT, $, S, autoGrow, closeMenus, el, flushCacheSave, hideWelcome, input, pageHidden, showWelcome } from './state.js';
import { closeTurnSummary, toggleAllSteps, toggleTurnSummary } from './timeline.js';
import { refresh } from './view.js';
import { bindRefresh } from './blocks.js';
bindRefresh(refresh);
document.addEventListener('visibilitychange', () => {
  if (pageHidden()) { flushCacheSave(); return; }
  resumePageTimers();
});
/* ── 输入事件 ───────────────────────────────────── */
input.addEventListener('input', () => { autoGrow(); triggerSuggest(); });
input.addEventListener('keydown', (ev) => {
  // 输入法组合中的 Enter/Esc 是候选确认与取消，不能当作发送/中断
  if (ev.isComposing || ev.keyCode === 229) return;
  if (!$('settingsModal').classList.contains('hidden') || !$('sessionSettingsModal').classList.contains('hidden')) return;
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
  if (!$('settingsModal').classList.contains('hidden')) {
    if (ev.key === 'Escape') { ev.preventDefault(); closeSettings(); }
    return;
  }
  if (!$('sessionSettingsModal').classList.contains('hidden')) {
    if (ev.key === 'Escape') { ev.preventDefault(); closeSessionSettings(); }
    return;
  }
  if (!$('changesModal').classList.contains('hidden') && ev.key === 'Escape') {
    ev.preventDefault(); closeChangesPanel(); return;
  }
  if (!$('diffModal').classList.contains('hidden') && ev.key === 'Escape') {
    ev.preventDefault(); closeFileDiff(); return;
  }
  if (!$('turnSummaryPopover').classList.contains('hidden') && ev.key === 'Escape') {
    ev.preventDefault(); closeTurnSummary(); return;
  }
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
  if (!ev.target.closest('#turnSummary')) closeTurnSummary();
});

export async function interrupt() {
  if (!S.id) return;
  try {
    await api('/sessions/' + S.id + '/interrupt', { method: 'POST' });
    row('warn', '中断', '已请求中断（Esc）；后台进程需销毁会话才强杀');
  } catch (e) { row('error', '中断失败', e.message); }
}

/* ── 按钮装配 ───────────────────────────────────── */
$('btnSend').onclick = send;
$('diffClose').onclick = closeFileDiff;
$('diffModal').onclick = (ev) => { if (ev.target === $('diffModal')) closeFileDiff(); };
$('btnChanges').onclick = (ev) => {
  ev.stopPropagation();
  if ($('changesModal').classList.contains('hidden')) { S.chg.scope = 'current'; openChangesPanel(); } else closeChangesPanel();
};
$('chgClose').onclick = closeChangesPanel;
$('changesModal').onclick = (ev) => { if (ev.target === $('changesModal')) closeChangesPanel(); };
$('chgModeFull').onclick = () => { S.chg.mode = 'full'; syncChgMode(); renderChangesPanel(); };
$('chgModeDiff').onclick = () => { S.chg.mode = 'diff'; syncChgMode(); renderChangesPanel(); };
$('chgScope').onchange = () => {
  S.chg.scope = $('chgScope').value;
  S.chg.selected = null;
  S.chg.follow = false;
  renderChangesPanel();
};
$('diffModeFull').onclick = () => { S.fileDiff.mode = 'full'; renderFileDiff(); };
$('diffModeDiff').onclick = () => { S.fileDiff.mode = 'diff'; renderFileDiff(); };
$('chgCommit').onclick = () => commitChanges(false);
$('chgCommitPush').onclick = () => commitChanges(true);
$('chgMsg').addEventListener('keydown', (ev) => {
  if (ev.key === 'Enter' && !ev.isComposing) { ev.preventDefault(); commitChanges(false); }
});
$('turnChangesOpen').onclick = () => { closeTurnSummary(); S.chg.scope = 'current'; openChangesPanel(); };
$('btnInterrupt').onclick = interrupt;
$('btnSessions').onclick = () => { $('drawer').classList.contains('hidden') ? openDrawer() : closeDrawer(); };
$('btnDrawerClose').onclick = closeDrawer;
$('btnDrawerNew').onclick = () => { closeDrawerIfOverlay(); startFresh(); };
$('scrim').onclick = () => { closeDrawer(); closeMonitor(); closeExplorer(); };
/* 宽带停靠时侧栏本来就在：点击仍需把「待审批」分组滚进视野并高亮，否则看起来像点不开。 */
$('btnNeeds').onclick = (ev) => { ev.stopPropagation(); openNeedsInbox(); };
$('btnFiles').onclick = (ev) => { ev.stopPropagation(); toggleExplorer(); };
$('btnExplorerClose').onclick = closeExplorer;
$('btnExplorerRefresh').onclick = () => { $('fileSearch').value = ''; loadTree('', true); };
$('fpClose').onclick = hidePreview;
$('fpExpand').onclick = () => {
  const expanded = $('explorer').classList.toggle('preview-expanded');
  document.body.classList.toggle('preview-expanded', expanded);
  $('fpExpand').textContent = expanded ? '收起' : '展开';
  $('fpExpand').title = expanded ? '收起预览' : '展开预览';
  $('fpExpand').setAttribute('aria-expanded', String(expanded));
  syncPanelWidth();
};
$('btnTreeToggle').onclick = () => setTreeCollapsed(!$('explorer').classList.contains('tree-collapsed'));
$('btnTreeExpandAll').onclick = expandWholeTree;
$('btnTreeCollapseAll').onclick = collapseWholeTree;
setupPanelResizer('explorerResize', () => panelMode() === 'monitor' ? null : panelMode());
setupPanelResizer('monitorResize', () => panelMode() === 'monitor' ? 'monitor' : null);
$('fpToggle').onclick = () => { if (fpState && fpState.content != null) fpRenderRich(!fpState.showSource); };
$('fileSearch').addEventListener('input', () => {
  clearTimeout(RT.fileSearchTimer);
  RT.fileSearchTimer = setTimeout(runFileSearch, 250);
});
$('btnMonitor').onclick = (ev) => { ev.stopPropagation(); toggleMonitor(); };
$('btnUsage').onclick = (ev) => { ev.stopPropagation(); toggleUsage(); };
$('btnUsageRefresh').onclick = loadUsage;
$('btnUsageClose').onclick = closeUsage;
$('btnMonitorRefresh').onclick = refreshMonitor;
$('btnMonitorClose').onclick = closeMonitor;
$('turnSummaryToggle').onclick = toggleTurnSummary;
$('turnStepsToggle').onclick = toggleAllSteps;
$('sessSearch').addEventListener('input', renderSessionList);
$('modelBtn').onclick = (ev) => { ev.stopPropagation(); toggleModelMenu(); };
$('modeBtn').onclick = (ev) => { ev.stopPropagation(); toggleModeMenu(); };
$('wtBtn').onclick = (ev) => { ev.stopPropagation(); toggleWtMenu(); };
$('btnSideSettings').onclick = (ev) => { ev.stopPropagation(); openSettings(); };
$('settingsDone').onclick = closeSettings;
$('settingsModal').onclick = (ev) => { if (ev.target === $('settingsModal')) closeSettings(); };
$('btnSessionSettings').onclick = (ev) => { ev.stopPropagation(); openSessionSettings(); };
$('sessionSettingsClose').onclick = closeSessionSettings;
$('sessionSettingsDone').onclick = closeSessionSettings;
$('sessionSettingsModal').onclick = (ev) => { if (ev.target === $('sessionSettingsModal')) closeSessionSettings(); };
$('btnAttach').onclick = () => $('fileInput').click();
$('fileInput').onchange = (e) => { [...e.target.files].forEach(readImageFile); e.target.value = ''; };
document.querySelectorAll('.starter').forEach((b) => {
  b.onclick = () => { input.value = b.dataset.text; autoGrow(); input.focus(); hideWelcome(); };
});

/* ── 启动 ───────────────────────────────────────── */
export let mainTickBusy = false;
/* 合并刷新：会话快照与侧栏列表同一 tick 串行，后台标签页不做无意义轮询。 */
export async function mainTick() {
  if (pageHidden() || mainTickBusy) return;
  mainTickBusy = true;
  try {
    await Promise.all([refresh(), loadSessions()]);
  } finally {
    mainTickBusy = false;
  }
}
/* 从后台切回：立即补一次刷新，并同步当前打开面板的即时显示。 */
export function resumePageTimers() {
  mainTick();
  if (S.chg.open) {
    const elp = $('chgElapsed');
    if (elp && !S.turnFinished && (S.hasTools || S.turnStartedAt)) elp.textContent = fmtElapsed(turnElapsedMs());
  }
  if (!$('monitor').classList.contains('hidden')) refreshMonitor();
}
(async function boot() {
  try {
    const h = await api('/health');
    S.pendingModel = h.default_model;
    try { S.models = (await api('/models')).models || []; } catch (e) { S.models = []; }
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
    // 默认只进用户会话：子代理 task_*、团队成员 team_* 不作为首页入口；候选=进行中+已暂停+已归档
    const all = (list.live || []).filter((s) => !s.parent_id && !s.team_id).map((s) => Object.assign({ live: true }, s))
      .concat((list.persisted || []).filter((s) => String(s.session_id).startsWith('s_')).map((s) => Object.assign({ live: false }, s)))
      .concat((list.archived || []).filter((s) => String(s.session_id).startsWith('s_')).map((s) => Object.assign({ live: false }, s)));
    all.sort((a, b) => ts(b) - ts(a));
    // 对齐 Qoder：启动回到最近一次会话（进行中/历史均可）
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
    syncPanelWidth();
  });
  input.focus();
  setInterval(mainTick, 5000);

})();
