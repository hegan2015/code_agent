import { api } from './api.js';
import { runCommand } from './compose.js';
import { row } from './messages.js';
import { openSettings } from './settings.js';
import { $, S, closeMenus, el } from './state.js';
/* ── 隔离工作树 ───────────────────────────────────── */
export async function toggleWtMenu() {
  const m = $('wtMenu');
  const willOpen = m.classList.contains('hidden');
  closeMenus();
  if (!willOpen) return;
  m.textContent = '';
  let info = null;
  try { info = await api('/sessions/' + S.id + '/worktree'); } catch (e) { /* 读取失败只显示占位 */ }
  m.appendChild(el('div', 'gear-title', '隔离工作树'));
  const enabled = info && info.enabled;
  const note = !enabled ? '当前会话未启用隔离'
    : '分支 ' + info.branch + ' · ' + (info.dirty ? '有未提交改动' : '无未提交改动')
      + ' · 未合并提交 ' + (info.unmerged_commits == null ? '?' : info.unmerged_commits);
  m.appendChild(el('div', 'gear-note', note));
  if (enabled) {
    const merge = el('button', 'pick-item');
    merge.appendChild(el('span', 'pick-name', '合并到主工作区'));
    merge.onclick = () => { closeMenus(); worktreeMerge(); };
    const discard = el('button', 'pick-item');
    discard.appendChild(el('span', 'pick-name', '丢弃工作树…'));
    discard.onclick = () => { closeMenus(); worktreeDiscard(); };
    m.appendChild(merge);
    m.appendChild(discard);
  }
  m.classList.remove('hidden');
}

export async function worktreeMerge() {
  try {
    const r = await api('/sessions/' + S.id + '/worktree/merge', {
      method: 'POST', body: JSON.stringify({ message: 'codeagent: 会话 ' + S.id + ' 变更' })
    });
    const extra = r.conflicts && r.conflicts.length ? ' 冲突文件：' + r.conflicts.join(', ') : '';
    row(r.ok ? 'ok' : 'warn', '工作树合并', (r.message || '') + extra);
  } catch (e) { row('error', '工作树合并失败', e.message); }
}

export async function worktreeDiscard() {
  let info = null;
  try { info = await api('/sessions/' + S.id + '/worktree'); } catch (e) { /* 保持二次确认 */ }
  const risky = info && (info.dirty || (info.unmerged_commits || 0) > 0);
  if (risky && !confirm('工作树有未提交改动或未合并提交，丢弃后不可恢复。确认丢弃？')) return;
  try {
    const r = await api('/sessions/' + S.id + '/worktree/discard', {
      method: 'POST', body: JSON.stringify({ force: true })
    });
    row(r.ok ? 'ok' : 'warn', '工作树丢弃', r.message || '');
    $('wtBtn').classList.add('hidden');
    S.isolated = false;
  } catch (e) { row('error', '工作树丢弃失败', e.message); }
}
export async function toggleModelMenu() {
  const m = $('modelMenu');
  const willOpen = m.classList.contains('hidden');
  closeMenus();
  if (!willOpen) return;
  m.textContent = '';
  try {
    const r = await api('/models');
    S.models = r.models || [];
  } catch (e) { S.models = []; }
  const autoItem = el('button', 'pick-item' + (S.pendingModel === 'auto' ? ' active' : ''));
  autoItem.appendChild(el('span', 'pick-name', 'auto'));
  autoItem.appendChild(el('span', 'pick-tag', '自动路由 · 按任务成本与能力选型'));
  autoItem.onclick = () => { closeMenus(); runCommand('/model auto'); };
  m.appendChild(autoItem);
  if (!S.models.length) m.appendChild(el('div', 'pick-empty', '尚未配置模型 · 请在侧栏 ⚙ 设置中添加'));
  S.models.forEach((mo) => {
    const unavailable = mo.key_configured === false;
    const it = el('button', 'pick-item' + (mo.name === S.pendingModel ? ' active' : '')
      + (unavailable ? ' is-unavailable' : ''));
    it.appendChild(el('span', 'pick-name', mo.name));
    const tags = [];
    if (mo.vision) tags.push('视觉');
    if (unavailable) tags.push('未配 Key · 不可用');
    if (tags.length) it.appendChild(el('span', 'pick-tag', tags.join(' · ')));
    if (unavailable) {
      it.disabled = true;
      it.title = '未配置 API Key，暂不可用；请到侧栏 ⚙ 设置→管理里配置 Key 或改选其他模型';
    } else {
      it.onclick = () => { closeMenus(); runCommand('/model ' + mo.name); };
    }
    m.appendChild(it);
  });
  const manage = el('button', 'pick-item pick-manage');
  manage.appendChild(el('span', 'pick-name', '⚙ 管理模型…'));
  manage.onclick = () => { closeMenus(); openSettings('manage'); };
  m.appendChild(manage);
  m.classList.remove('hidden');
}
export function toggleModeMenu() {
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
