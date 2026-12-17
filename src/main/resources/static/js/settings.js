import { api } from './api.js';
import { row } from './messages.js';
import {
  notificationPermission, notificationStatusText, notifyEnabled,
  requestNotificationPermission, setNotifyEnabled
} from './notify.js';
import { connect } from './sse.js';
import { $, S, authToken, el, setAuthToken } from './state.js';
import { refresh } from './view.js';

/* ── 设置弹窗（对齐原生 SettingsSheet：连接/安全/管理/记忆/关于 + 完成） ── */
const TABS = ['connection', 'security', 'manage', 'memory', 'about'];
let activeTab = 'connection';
let renderSeq = 0;

function settingsNotice(text, isErr) {
  const n = $('settingsNotice');
  if (!n) return;
  n.textContent = text || '';
  n.classList.toggle('err', !!isErr);
}

function paneSection(label) {
  const sec = el('div', 'settings-sec');
  if (label) sec.appendChild(el('div', 'settings-sec-label', label));
  return sec;
}

function formRow(label, node) {
  const r = el('div', 'settings-row');
  r.appendChild(el('span', 'model-flabel', label));
  r.appendChild(node);
  return r;
}

function checkRow(label, input) {
  input.type = 'checkbox';
  const wrap = el('label', 'settings-check');
  wrap.append(input, el('span', null, label));
  return wrap;
}

function spanEmpty(text) { return el('div', 'settings-empty', text); }
function spanNote(text) { return el('div', 'settings-note', text); }

function markTab() {
  document.querySelectorAll('#settingsModal .settings-tab').forEach((b) => {
    const on = b.dataset.tab === activeTab;
    b.classList.toggle('active', on);
    b.setAttribute('aria-selected', String(on));
  });
}

export function openSettings(tab) {
  const m = $('settingsModal');
  if (!m) return;
  if (TABS.includes(tab)) activeTab = tab;
  settingsNotice('');
  m.classList.remove('hidden');
  markTab();
  renderTab(activeTab);
}

export function closeSettings() {
  const m = $('settingsModal');
  if (m) m.classList.add('hidden');
  renderSeq++;
  settingsNotice('');
}

export function selectSettingsTab(tab) {
  if (!TABS.includes(tab)) return;
  activeTab = tab;
  settingsNotice('');
  markTab();
  renderTab(tab);
}

function renderTab(tab) {
  const seq = ++renderSeq;
  const body = $('settingsBody');
  if (!body) return;
  body.textContent = '';
  const pane = el('div', 'settings-pane');
  body.appendChild(pane);
  if (tab === 'connection') renderConnection(pane);
  else if (tab === 'security') renderSecurity(pane);
  else if (tab === 'manage') renderManage(pane, seq);
  else if (tab === 'memory') renderMemory(pane, seq);
  else renderAbout(pane);
}

/* ── 连接 ─────────────────────────────────────── */
function renderConnection(pane) {
  const sec = paneSection('后端');
  const group = el('div', 'settings-group');
  const base = el('input', 'gear-input');
  base.type = 'text';
  base.value = location.origin;
  base.readOnly = true;
  base.title = 'Web 端 Base URL 固定为当前页面来源；换后端请直接访问对应地址';
  const token = el('input', 'gear-input');
  token.type = 'password';
  token.placeholder = '后端启用鉴权后填';
  token.autocomplete = 'off';
  token.spellcheck = false;
  token.value = authToken();
  group.appendChild(formRow('Base URL', base));
  group.appendChild(formRow('访问令牌', token));

  const save = el('button', null, '保存并重连');
  save.type = 'button';
  save.onclick = async () => {
    const prev = authToken();
    const next = token.value.trim();
    setAuthToken(next);
    save.disabled = true;
    try {
      const r = await api('/models');
      S.models = r.models || [];
      settingsNotice('已保存并重连');
      row('system', '设置', '连接凭据已保存并重连');
      if (S.id) connect();
      await refresh();
    } catch (e) {
      setAuthToken(prev);
      token.value = prev;
      settingsNotice('重连失败：' + e.message, true);
      row('error', '连接失败', e.message);
    } finally {
      save.disabled = false;
    }
  };
  group.appendChild(save);
  group.appendChild(spanNote('凭据只存浏览器当前标签页（sessionStorage），不写配置文件、不打日志。'));
  sec.appendChild(group);
  pane.appendChild(sec);

  const nsec = paneSection('通知');
  const ng = el('div', 'settings-group');
  const status = el('span', 'notify-status');
  const refreshStatus = () => {
    const perm = notificationPermission();
    status.textContent = notificationStatusText();
    status.className = 'notify-status ' + (perm === 'granted' ? 'ok' : 'warn');
  };
  const approval = el('input');
  approval.checked = notifyEnabled('approval');
  approval.onchange = async () => {
    setNotifyEnabled('approval', approval.checked);
    if (approval.checked && notificationPermission() === 'default') {
      const perm = await requestNotificationPermission();
      refreshStatus();
      if (perm !== 'granted') {
        settingsNotice('通知未授权：' + notificationStatusText(), true);
        return;
      }
    }
    refreshStatus();
  };
  ng.appendChild(checkRow('待审批推送系统通知（横幅可直接批准/拒绝）', approval));
  const cost = el('input');
  cost.checked = notifyEnabled('cost');
  cost.onchange = () => setNotifyEnabled('cost', cost.checked);
  ng.appendChild(checkRow('跨整元成本提醒推送', cost));
  const stRow = el('div', 'settings-row');
  stRow.appendChild(el('span', 'model-flabel', '授权状态'));
  refreshStatus();
  stRow.appendChild(status);
  ng.appendChild(stRow);
  const grant = el('button', 'ghost mini', '打开系统通知设置');
  grant.type = 'button';
  grant.onclick = async () => {
    const perm = notificationPermission();
    if (perm === 'default') {
      const r = await requestNotificationPermission();
      refreshStatus();
      settingsNotice(r === 'granted' ? '通知已授权' : '通知未授权：' + notificationStatusText(), r !== 'granted');
    } else if (perm === 'denied') {
      settingsNotice('浏览器已拒绝本站通知：请在地址栏站点设置中允许通知后重试', true);
    } else if (perm === 'unsupported') {
      settingsNotice('当前浏览器不支持系统通知', true);
    } else {
      refreshStatus();
      settingsNotice('通知已授权');
    }
  };
  ng.appendChild(grant);
  nsec.appendChild(ng);
  pane.appendChild(nsec);
}

/* ── 安全 ─────────────────────────────────────── */
function renderSecurity(pane) {
  const sec = paneSection('浏览器凭据条目');
  const group = el('div', 'settings-group');
  const token = authToken();
  if (!token) {
    group.appendChild(spanEmpty('（空）'));
  } else {
    const r = el('div', 'settings-row');
    r.appendChild(el('span', 'model-bits gear-mini', '访问令牌（sessionStorage）'));
    const del = el('button', 'ghost mini danger', '删除');
    del.type = 'button';
    del.onclick = () => {
      setAuthToken('');
      settingsNotice('已删除 访问令牌');
      renderTab('security');
    };
    r.appendChild(del);
    group.appendChild(r);
  }
  sec.appendChild(group);
  sec.appendChild(spanNote('Web 端不使用系统 Keychain：访问令牌只保存在当前标签页 sessionStorage，关闭标签页即失效。'));
  pane.appendChild(sec);
}

/* ── 管理（模型 → 压缩 → embedding → MCP → Skills，顺序对齐原生） ── */
function modelBits(mo) {
  const sym = mo.price_currency === 'USD' ? '$' : '¥';
  const win = Number(mo.context_window || 0);
  let s = win >= 1000 ? Math.floor(win / 1000) + 'k' : String(win);
  if (mo.vision) s += ' · 视觉';
  s += (mo.input_price != null && mo.input_price !== '')
    ? ' · ' + sym + mo.input_price + '/' + sym + mo.output_price + ' 每百万token'
    : ' · 未定价';
  if (mo.key_configured === false) s += ' · 未配Key';
  return s;
}

function mcpBits(sv) {
  const st = sv.state || '?';
  const tools = sv.tools != null ? sv.tools : '?';
  return st + ' · 工具 ' + tools + (sv.error ? ' · ' + sv.error : '');
}

function memoryBits(e) {
  const bits = [];
  if (e.type) bits.push(e.type);
  if (e.written_at) bits.push('更新 ' + e.written_at);
  if (e.name) bits.push(e.name + '.md');
  bits.push((e.size || 0) + 'B');
  return bits.join(' · ');
}

const sidQuery = () => (S.id ? '?session_id=' + encodeURIComponent(S.id) : '');

async function renderManage(pane, seq) {
  pane.appendChild(spanEmpty('读取中…'));
  const skillsReq = S.id ? api('/skills' + sidQuery()) : Promise.resolve(null);
  const [modelsR, mcpR, gsR, skillsR] = await Promise.allSettled([
    api('/models' + sidQuery()), api('/mcp'), api('/settings'), skillsReq
  ]);
  if (seq !== renderSeq || activeTab !== 'manage') return;
  pane.textContent = '';
  const gs = gsR.status === 'fulfilled' ? gsR.value : null;
  renderModelsSection(pane, modelsR);
  renderCompactSection(pane, gs);
  renderEmbeddingSection(pane, gs);
  renderMcpSection(pane, mcpR, gs, seq);
  renderSkillsSection(pane, skillsR);
}

function renderModelsSection(pane, modelsR) {
  const sec = paneSection('模型配置（自定义 OpenAI 兼容模型）');
  let models = [];
  let keyDir = '~/.config/code-agent';
  let loadErr = '';
  if (modelsR.status === 'fulfilled') {
    models = modelsR.value.models || [];
    keyDir = modelsR.value.key_dir || keyDir;
  } else {
    loadErr = '模型加载失败：' + (modelsR.reason && modelsR.reason.message || modelsR.reason);
  }
  const listBox = el('div', 'model-list');
  const form = el('div', 'model-form hidden');
  const fName = el('input', 'gear-input'); fName.placeholder = '字母数字 _-';
  const fUrl = el('input', 'gear-input'); fUrl.placeholder = 'https://…/v1';
  const fWin = el('input', 'gear-input'); fWin.type = 'number'; fWin.placeholder = 'context_window（默认 128000）';
  const fEnv = el('input', 'gear-input'); fEnv.placeholder = '默认 CODEAGENT_API_KEY';
  const fVis = el('input');
  form.appendChild(formRow('名称', fName));
  form.appendChild(formRow('地址', fUrl));
  form.appendChild(formRow('窗口', fWin));
  form.appendChild(formRow('Key env', fEnv));
  form.appendChild(checkRow('视觉', fVis));
  const formBtns = el('div', 'settings-actions');
  const save = el('button', null, '保存'); save.type = 'button';
  const cancel = el('button', 'ghost', '取消'); cancel.type = 'button';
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
      models = r.models || [];
      S.models = models;
      form.classList.add('hidden');
      renderList();
      settingsNotice('已保存模型 ' + body.name);
      row('system', '模型配置', '已保存模型 ' + body.name);
    } catch (e) {
      settingsNotice('模型保存失败：' + e.message, true);
      row('error', '模型保存失败', e.message);
    }
  };

  const renderList = () => {
    listBox.textContent = '';
    if (!models.length) listBox.appendChild(spanEmpty(loadErr || '尚未配置模型'));
    models.forEach((mo) => {
      const r = el('div', 'settings-row model-row');
      const wrap = el('div', 'model-info-wrap');
      wrap.appendChild(el('div', 'model-name', mo.name));
      wrap.appendChild(el('div', 'model-bits gear-mini', modelBits(mo)));
      wrap.title = mo.base_url || '';
      r.appendChild(wrap);
      const ed = el('button', 'ghost mini', '编辑'); ed.type = 'button';
      ed.onclick = () => openForm(mo);
      const del = el('button', 'ghost mini danger', '删除'); del.type = 'button';
      del.onclick = async () => {
        if (!confirm('删除模型 ' + mo.name + '？\n仅删除连接配置；Key 文件不会被改动。')) return;
        try {
          const r2 = await api('/models/' + encodeURIComponent(mo.name), { method: 'DELETE' });
          models = r2.models || [];
          S.models = models;
          renderList();
          settingsNotice('已删除模型 ' + mo.name);
          row('system', '模型配置', '已删除模型 ' + mo.name);
        } catch (e) {
          settingsNotice('模型删除失败：' + e.message, true);
          row('error', '模型删除失败', e.message);
        }
      };
      r.append(ed, del);
      listBox.appendChild(r);
    });
  };

  const addBtn = el('button', 'ghost mini', '+ 添加模型'); addBtn.type = 'button';
  addBtn.onclick = () => openForm(null);
  sec.appendChild(listBox);
  sec.appendChild(form);
  sec.appendChild(addBtn);
  sec.appendChild(spanNote('密钥不入界面：写入 ' + keyDir + '/<名称>.key（chmod 600）或设置对应环境变量。'));
  pane.appendChild(sec);
  renderList();
}

function renderCompactSection(pane, gs) {
  const compact = ((gs && gs.merged && gs.merged.compact) || {});
  const sec = paneSection('上下文压缩（全局 settings.compact）');
  const en = el('input'); en.checked = compact.enabled !== false;
  sec.appendChild(checkRow('自动压缩（关闭后手动 /compact 仍执行）', en));
  const ad = el('input'); ad.checked = compact.adaptive !== false;
  sec.appendChild(checkRow('阈值自适应（按缓存命中率/窗口压力/累计花费微调）', ad));
  const ev = el('input', 'gear-input');
  ev.placeholder = 'evict_ratio 0.5~0.95（留空用默认）';
  ev.value = compact.evict_ratio != null ? String(compact.evict_ratio) : '';
  const su = el('input', 'gear-input');
  su.placeholder = 'summary_ratio 0.5~0.95（留空用默认）';
  su.value = compact.summary_ratio != null ? String(compact.summary_ratio) : '';
  sec.appendChild(formRow('驱逐', ev));
  sec.appendChild(formRow('摘要', su));
  const save = el('button', 'ghost mini', '保存压缩设置'); save.type = 'button';
  save.onclick = async () => {
    const c = { enabled: en.checked, adaptive: ad.checked };
    const evText = ev.value.trim();
    const suText = su.value.trim();
    if (evText) {
      const evNum = Number(evText);
      if (!Number.isFinite(evNum)) {
        settingsNotice('压缩设置保存失败：evict_ratio 不是数字', true);
        return;
      }
      c.evict_ratio = evNum;
    }
    if (suText) {
      const suNum = Number(suText);
      if (!Number.isFinite(suNum)) {
        settingsNotice('压缩设置保存失败：summary_ratio 不是数字', true);
        return;
      }
      c.summary_ratio = suNum;
    }
    if (c.evict_ratio != null && c.summary_ratio != null && c.evict_ratio >= c.summary_ratio) {
      settingsNotice('压缩设置保存失败：evict_ratio 须小于 summary_ratio', true);
      return;
    }
    try {
      await api('/settings', { method: 'POST', body: JSON.stringify({ compact: c }) });
      settingsNotice('压缩设置已保存（手动 /compact 不受开关影响）');
      row('system', '设置', '压缩设置已保存（手动 /compact 不受开关影响）');
    } catch (e) {
      settingsNotice('压缩设置保存失败：' + e.message, true);
      row('error', '设置失败', e.message);
    }
  };
  sec.appendChild(save);
  sec.appendChild(spanNote('阈值留空用默认（evict 0.55 / summary 0.85），且 evict_ratio 须小于 summary_ratio；增量摘要自动合并上一轮摘要；自适应开启后暖缓存推迟驱逐、冷缓存提前驱逐。'));
  pane.appendChild(sec);
}

function renderEmbeddingSection(pane, gs) {
  const embedding = ((gs && gs.user && gs.user.embedding) || {});
  const sec = paneSection('语义检索 embedding（OpenAI 兼容 /embeddings，可空）');
  const em = el('input', 'gear-input'); em.placeholder = '如 text-embedding-v4';
  em.value = embedding.model || '';
  const eu = el('input', 'gear-input'); eu.placeholder = 'https://…/compatible-mode/v1';
  eu.value = embedding.base_url || '';
  const ek = el('input', 'gear-input'); ek.placeholder = '如 DASHSCOPE_API_KEY（默认 DASHSCOPE_API_KEY）';
  ek.value = embedding.api_key_env || '';
  const eb = el('input', 'gear-input'); eb.placeholder = '默认 64；DashScope 上限 10';
  eb.value = embedding.batch_size == null ? '' : String(embedding.batch_size);
  sec.appendChild(formRow('model', em));
  sec.appendChild(formRow('base_url', eu));
  sec.appendChild(formRow('Key env', ek));
  sec.appendChild(formRow('batch', eb));
  const save = el('button', 'ghost mini', '保存 embedding'); save.type = 'button';
  save.onclick = async () => {
    const model = em.value.trim();
    const base = eu.value.trim();
    if (!model || !base) {
      settingsNotice('embedding 保存失败：model 与 base_url 必填', true);
      return;
    }
    const secBody = { model: model, base_url: base };
    const env = ek.value.trim();
    secBody.api_key_env = env || 'DASHSCOPE_API_KEY';
    const bt = eb.value.trim();
    if (bt) {
      const n = Number(bt);
      if (Number.isInteger(n)) secBody.batch_size = Math.max(1, Math.min(256, n));
    }
    try {
      await api('/settings', { method: 'POST', body: JSON.stringify({ embedding: secBody }) });
      settingsNotice('embedding 设置已保存（重建索引后生效）');
      row('system', '设置', 'embedding 设置已保存（重建索引后生效）');
    } catch (e) {
      settingsNotice('embedding 保存失败：' + e.message, true);
      row('error', '设置失败', e.message);
    }
  };
  sec.appendChild(save);
  sec.appendChild(spanNote('不配则用本地 TF-IDF；批量被服务端拒绝会自动对半拆分。保存后到「诊断」面板重建索引生效；Key 同样只从环境变量或 ~/.config/code-agent/<model>.key 读取。'));
  pane.appendChild(sec);
}

function renderMcpSection(pane, mcpR, gs, seq) {
  let st = { servers: [], warnings: [], lazy: false, tool_count: null };
  let loadErr = '';
  if (mcpR.status === 'fulfilled') st = mcpR.value || st;
  else loadErr = 'MCP 加载失败：' + (mcpR.reason && mcpR.reason.message || mcpR.reason);
  const userCfg = (gs && gs.user && gs.user.mcpServers) || {};
  const meta = () => (st.tool_count != null ? '工具 ' + st.tool_count + ' · 懒加载 ' + (st.lazy ? '开' : '关') : '');
  const sec = paneSection('MCP 服务器' + (meta() ? ' · ' + meta() : ''));
  const listBox = el('div', 'model-list');
  const form = el('div', 'model-form hidden');
  const fName = el('input', 'gear-input'); fName.placeholder = '字母数字 _-';
  const fCmd = el('input', 'gear-input'); fCmd.placeholder = 'stdio 必填，与 url 二选一';
  const fArgs = el('textarea', 'gear-ta'); fArgs.rows = 2; fArgs.placeholder = '每行一个';
  const fUrl = el('input', 'gear-input'); fUrl.placeholder = 'streamable-http 必填';
  const fEnv = el('textarea', 'gear-ta'); fEnv.rows = 2; fEnv.placeholder = 'JSON 对象，可空';
  const fDis = el('input');
  form.appendChild(formRow('名称', fName));
  form.appendChild(formRow('command', fCmd));
  form.appendChild(formRow('args', fArgs));
  form.appendChild(formRow('url', fUrl));
  form.appendChild(formRow('env', fEnv));
  form.appendChild(checkRow('禁用', fDis));
  const btns = el('div', 'settings-actions');
  const save = el('button', null, '保存并连接'); save.type = 'button';
  const cancel = el('button', 'ghost', '取消'); cancel.type = 'button';
  btns.append(save, cancel);
  form.appendChild(btns);
  cancel.onclick = () => form.classList.add('hidden');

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

  const renderList = () => {
    listBox.textContent = '';
    const label = sec.querySelector('.settings-sec-label');
    if (label) label.textContent = 'MCP 服务器' + (meta() ? ' · ' + meta() : '');
    if (loadErr) { listBox.appendChild(spanEmpty(loadErr)); return; }
    const servers = st.servers || [];
    if (!servers.length) listBox.appendChild(spanEmpty('尚未配置 MCP server'));
    servers.forEach((sv) => {
      const name = sv.name || sv.server;
      const r = el('div', 'settings-row model-row');
      const wrap = el('div', 'model-info-wrap');
      wrap.appendChild(el('div', 'model-name', name));
      wrap.appendChild(el('div', 'model-bits gear-mini', mcpBits(sv)));
      wrap.title = sv.error || '';
      r.appendChild(wrap);
      const rc = el('button', 'ghost mini', '重连'); rc.type = 'button';
      rc.onclick = async () => {
        try {
          await api('/mcp/' + encodeURIComponent(name) + '/reconnect', { method: 'POST' });
          const latest = await api('/mcp');
          if (seq === renderSeq && activeTab === 'manage') {
            st = latest || st;
            renderList();
            settingsNotice('已重连 ' + name);
            row('system', 'MCP', '已重连 ' + name);
          }
        } catch (e) {
          settingsNotice('重连失败：' + e.message, true);
          row('error', '重连失败', e.message);
        }
      };
      const ed = el('button', 'ghost mini', '编辑'); ed.type = 'button';
      ed.onclick = () => openForm(name);
      const del = el('button', 'ghost mini danger', '删除'); del.type = 'button';
      del.onclick = async () => {
        if (!confirm('删除 MCP server ' + name + '？\n将从用户级 settings.json 移除并断开连接。')) return;
        try {
          await api('/mcp/' + encodeURIComponent(name), { method: 'DELETE' });
          const latest = await api('/mcp');
          delete userCfg[name];
          if (seq === renderSeq && activeTab === 'manage') {
            st = latest || st;
            renderList();
            settingsNotice('已删除 ' + name);
            row('system', 'MCP', '已删除 ' + name);
          }
        } catch (e) {
          settingsNotice('MCP 删除失败：' + e.message, true);
          row('error', 'MCP 删除失败', e.message);
        }
      };
      r.append(rc, ed, del);
      listBox.appendChild(r);
    });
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
      settingsNotice('MCP 保存失败：command 与 url 必填其一', true);
      return;
    }
    if (fEnv.value.trim()) {
      try {
        const parsed = JSON.parse(fEnv.value);
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error('not object');
        config.env = parsed;
      } catch (e) {
        settingsNotice('MCP 保存失败：env 不是合法 JSON', true);
        return;
      }
    }
    if (fDis.checked) config.disabled = true;
    try {
      const r = await api('/mcp', { method: 'POST', body: JSON.stringify({ name, config }) });
      userCfg[name] = config;
      const latest = await api('/mcp');
      if (seq === renderSeq && activeTab === 'manage') {
        st = latest || st;
        form.classList.add('hidden');
        renderList();
        settingsNotice('MCP 已保存 ' + name + (r && r.state ? ' · ' + r.state : ''));
        row('system', 'MCP', '已保存 ' + name + (r && r.state ? ' · ' + r.state : ''));
      }
    } catch (e) {
      settingsNotice('MCP 保存失败：' + e.message, true);
      row('error', 'MCP 保存失败', e.message);
    }
  };

  const addBtn = el('button', 'ghost mini', '+ 添加 server'); addBtn.type = 'button';
  addBtn.onclick = () => openForm(null);
  sec.appendChild(listBox);
  sec.appendChild(form);
  sec.appendChild(addBtn);
  sec.appendChild(spanNote('写入用户级 settings.json 的 mcpServers 段并热加载；stdio 用 command，远程用 url（streamable-http）。'));
  pane.appendChild(sec);
  renderList();
}

function renderSkillsSection(pane, skillsR) {
  let skills = [];
  let resident = '';
  let loadErr = '';
  if (!S.id) {
    resident = '进入会话后可查看 Skills 目录';
  } else if (skillsR.status === 'fulfilled' && skillsR.value) {
    skills = skillsR.value.skills || [];
    resident = skillsR.value.resident || '';
  } else if (skillsR.status === 'rejected') {
    loadErr = skillsR.reason && skillsR.reason.message || String(skillsR.reason);
    resident = loadErr;
  }
  const sec = paneSection('Skills 目录 ' + skills.length + ' 项');
  if (loadErr) {
    sec.appendChild(spanEmpty('Skills 加载失败：' + loadErr));
  } else if (!skills.length) {
    sec.appendChild(spanEmpty(resident || '无技能（进入会话后可查看）'));
  }
  skills.forEach((sk) => {
    const r = el('div', 'skill-row');
    r.appendChild(el('span', 'skill-name', sk.name || ''));
    if (sk.loaded) r.appendChild(el('span', 'set-badge ok', '已加载'));
    r.appendChild(el('span', 'set-badge', sk.scope || 'workspace'));
    const desc = el('span', 'skill-desc', sk.description || '');
    desc.title = sk.description || '';
    r.appendChild(desc);
    sec.appendChild(r);
  });
  pane.appendChild(sec);
}

/* ── 记忆（与原生记忆页签同布局同文案） ───────────── */
async function renderMemory(pane, seq) {
  const sec = paneSection('记忆（跨会话，用户级 + 项目级）');
  const meta = el('div', 'model-bits gear-mini', '读取中…');
  const bar = el('div', 'memory-bar');
  const scopeSel = el('select', 'gear-select');
  [['', '全部'], ['user', '用户级'], ['project', '项目级']].forEach(([v, t]) => {
    const o = el('option', null, t); o.value = v; scopeSel.appendChild(o);
  });
  const qInput = el('input', 'gear-input'); qInput.placeholder = '搜索标题/正文';
  const searchBtn = el('button', 'ghost mini', '搜索'); searchBtn.type = 'button';
  const addBtn = el('button', 'ghost mini', '+ 新建记忆'); addBtn.type = 'button';
  bar.append(scopeSel, qInput, searchBtn, addBtn);

  const listBox = el('div', 'model-list');
  const form = el('div', 'model-form hidden');
  const fScope = el('select', 'gear-select');
  [['project', '项目级'], ['user', '用户级']].forEach(([v, t]) => {
    const o = el('option', null, t); o.value = v; fScope.appendChild(o);
  });
  const fTitle = el('input', 'gear-input'); fTitle.placeholder = '标题（如：构建命令约定）';
  const fType = el('input', 'gear-input'); fType.placeholder = 'type（如 经验 / 约束 / user / note）';
  const fBody = el('textarea', 'gear-ta'); fBody.rows = 6;
  form.appendChild(formRow('层级', fScope));
  form.appendChild(formRow('标题', fTitle));
  form.appendChild(formRow('类型', fType));
  form.appendChild(el('div', 'gear-mini', '正文（Markdown，改动下一轮注入生效）'));
  form.appendChild(fBody);
  const btns = el('div', 'settings-actions');
  const save = el('button', null, '保存记忆'); save.type = 'button';
  const cancel = el('button', 'ghost', '取消'); cancel.type = 'button';
  btns.append(save, cancel);
  form.appendChild(btns);
  cancel.onclick = () => form.classList.add('hidden');

  let entries = [];
  let editing = null;
  let loading = false;
  const stale = () => seq !== renderSeq || activeTab !== 'memory';
  const query = () => {
    const p = new URLSearchParams();
    if (S.id) p.set('session_id', S.id);
    if (scopeSel.value) p.set('scope', scopeSel.value);
    if (qInput.value.trim()) p.set('q', qInput.value.trim());
    const qs = p.toString();
    return '/memory' + (qs ? '?' + qs : '');
  };
  const load = async () => {
    if (stale()) return;
    loading = true;
    meta.textContent = '读取中…';
    try {
      const data = await api(query());
      if (stale()) return;
      entries = data.entries || [];
      meta.textContent = '共 ' + entries.length + ' 条 · 用户级 ' + (data.user_dir || '-')
        + ' · 项目级 ' + (data.project_dir || '-');
    } catch (e) {
      if (stale()) return;
      entries = [];
      meta.textContent = '读取失败：' + e.message;
    } finally {
      loading = false;
    }
    if (!stale()) renderList();
  };
  const renderList = () => {
    listBox.textContent = '';
    if (loading) return;
    if (!entries.length) listBox.appendChild(spanEmpty('暂无记忆（模型可用 Remember 写入，或点「新建记忆」）'));
    entries.forEach((e) => {
      const r = el('div', 'settings-row model-row');
      const wrap = el('div', 'model-info-wrap');
      const titleRow = el('div', 'memory-title-row');
      titleRow.appendChild(el('span', 'set-badge ' + (e.scope === 'user' ? 'scope-user' : 'scope-project'),
        e.scope === 'user' ? '用户级' : '项目级'));
      titleRow.appendChild(el('span', 'memory-title', e.title || e.name || ''));
      wrap.appendChild(titleRow);
      wrap.appendChild(el('div', 'model-bits gear-mini', memoryBits(e)));
      r.appendChild(wrap);
      const ed = el('button', 'ghost mini', '编辑'); ed.type = 'button';
      ed.onclick = () => openForm(e);
      const del = el('button', 'ghost mini danger', '删除'); del.type = 'button';
      del.onclick = async () => {
        const scopeText = e.scope === 'user' ? '用户级' : '项目级';
        if (!confirm('删除记忆 ' + e.name + '（' + scopeText + '）？\n将永久删除该记忆的 Markdown 文件，下一轮起不再注入。')) return;
        try {
          const p = new URLSearchParams();
          if (S.id) p.set('session_id', S.id);
          const qs = p.toString();
          await api('/memory/' + e.scope + '/' + encodeURIComponent(e.name + '.md') + (qs ? '?' + qs : ''), { method: 'DELETE' });
          if (editing && editing.name === e.name && editing.scope === e.scope) {
            editing = null;
            form.classList.add('hidden');
          }
          settingsNotice('已删除记忆 ' + e.name);
          row('system', '记忆', '已删除 ' + e.name);
          await load();
        } catch (err) {
          settingsNotice('记忆删除失败：' + err.message, true);
          row('error', '记忆删除失败', err.message);
        }
      };
      r.append(ed, del);
      listBox.appendChild(r);
    });
  };
  const openForm = async (e) => {
    editing = e || null;
    form.classList.remove('hidden');
    if (!e) {
      fScope.disabled = false;
      fScope.value = scopeSel.value === 'user' ? 'user' : 'project';
      fTitle.value = ''; fTitle.disabled = false; fType.value = ''; fBody.value = '';
      fTitle.focus();
      return;
    }
    fScope.disabled = true;
    fScope.value = e.scope;
    fTitle.value = e.title || e.name || '';
    fTitle.disabled = false;
    fType.value = e.type || '';
    fBody.value = '';
    const wantName = e.name;
    const wantScope = e.scope;
    try {
      const p = new URLSearchParams();
      if (S.id) p.set('session_id', S.id);
      const qs = p.toString();
      const d = await api('/memory/' + wantScope + '/' + encodeURIComponent(wantName + '.md') + (qs ? '?' + qs : ''));
      if (!editing || editing.name !== wantName || editing.scope !== wantScope) return;
      fTitle.value = d.title || fTitle.value;
      fType.value = d.type || '';
      fBody.value = d.body || '';
      fBody.focus();
    } catch (err) {
      settingsNotice('记忆读取失败：' + err.message, true);
      row('error', '记忆读取失败', err.message);
    }
  };
  save.onclick = async () => {
    const title = fTitle.value.trim();
    const type = fType.value.trim();
    const body = fBody.value.trim();
    if (!title || !body) {
      settingsNotice('记忆保存失败：标题与正文均为必填', true);
      return;
    }
    try {
      if (editing) {
        const p = new URLSearchParams();
        if (S.id) p.set('session_id', S.id);
        const qs = p.toString();
        await api('/memory/' + editing.scope + '/' + encodeURIComponent(editing.name + '.md') + (qs ? '?' + qs : ''), {
          method: 'PUT',
          body: JSON.stringify({ title, type, body, session_id: S.id || null }),
        });
      } else {
        await api('/memory', {
          method: 'POST',
          body: JSON.stringify({ scope: fScope.value, title, type, body, session_id: S.id || null }),
        });
      }
      await load();
      form.classList.add('hidden');
      editing = null;
      if (stale()) return;
      renderList();
      settingsNotice('已保存记忆：' + title);
      row('system', '记忆', '已保存：' + title);
    } catch (err) {
      settingsNotice('记忆保存失败：' + err.message, true);
      row('error', '记忆保存失败', err.message);
    }
  };
  scopeSel.onchange = () => { load(); };
  searchBtn.onclick = () => { load(); };
  qInput.onkeydown = (ev) => {
    if (ev.key === 'Enter' && !ev.isComposing) { ev.preventDefault(); load(); }
  };
  addBtn.onclick = () => openForm(null);
  sec.append(meta, bar, listBox, form);
  sec.appendChild(spanNote('记忆以 Markdown 存于项目 memory/ 或用户记忆目录，改动下一轮注入生效；写入/删除均即时落盘。'));
  pane.appendChild(sec);
  await load();
}

/* ── 关于 ─────────────────────────────────────── */
function renderAbout(pane) {
  const head = el('div', 'about-head');
  head.appendChild(el('div', 'about-logo', '>_'));
  const hw = el('div');
  hw.appendChild(el('div', 'about-title', 'code-agent Web 客户端'));
  hw.appendChild(el('div', 'about-url', location.origin));
  head.appendChild(hw);
  pane.appendChild(head);
  pane.appendChild(el('div', 'about-divider'));
  [
    ['≋', '事件流：SSE + Last-Event-ID 断线补发'],
    ['✋', '审批：卡片/横幅按钮点击即生效，不验指纹'],
    ['⌘', '快捷键：⌘↵ 发送 · Esc 中断'],
    ['⚿', '凭据：浏览器 sessionStorage（当前标签页），关闭标签页即失效'],
  ].forEach(([ico, text]) => {
    const r = el('div', 'about-row');
    r.appendChild(el('span', 'about-ico', ico));
    r.appendChild(el('span', null, text));
    pane.appendChild(r);
  });
}

/* ── 会话设置（原设置下拉里的会话覆盖项，独立弹窗保留全部功能） ── */
function sessionNotice(text, isErr) {
  const n = $('sessionSettingsNotice');
  if (!n) return;
  n.textContent = text || '审批超时 / 轮次上限 / 金额硬闸 / 权限规则仅影响当前会话';
  n.classList.toggle('err', !!isErr);
}

export function openSessionSettings() {
  const m = $('sessionSettingsModal');
  if (!m) return;
  sessionNotice('');
  m.classList.remove('hidden');
  renderSessionSettings();
}

export function closeSessionSettings() {
  const m = $('sessionSettingsModal');
  if (m) m.classList.add('hidden');
  sessionNotice('');
}

async function renderSessionSettings() {
  const body = $('sessionSettingsBody');
  if (!body) return;
  body.textContent = '';
  if (!S.id) {
    body.appendChild(spanEmpty('会话设置需先开始会话。'));
    return;
  }
  body.appendChild(spanEmpty('读取中…'));
  let cfg;
  try { cfg = await api('/sessions/' + S.id + '/settings'); }
  catch (e) {
    body.textContent = '';
    body.appendChild(spanEmpty('设置加载失败：' + e.message));
    return;
  }
  if ($('sessionSettingsModal').classList.contains('hidden')) return;
  body.textContent = '';

  const sec1 = el('div', 'gear-sec');
  sec1.appendChild(el('div', 'gear-label', '审批超时' + (cfg.approval_timeout_overridden ? '（已覆盖）' : '（默认）')));
  const sel = el('select', 'gear-select');
  const presets = [[cfg.approval_timeout_default_ms, '默认 ' + Math.round(cfg.approval_timeout_default_ms / 1000) + 's'],
    [30000, '30s'], [60000, '60s'], [120000, '120s'], [300000, '300s'], [600000, '600s']];
  presets.forEach(([v, t]) => { const o = el('option', null, t); o.value = v; sel.appendChild(o); });
  if (!presets.some(([v]) => String(v) === String(cfg.approval_timeout_ms))) {
    const o = el('option', null, Math.round(cfg.approval_timeout_ms / 1000) + 's（当前）');
    o.value = cfg.approval_timeout_ms;
    sel.appendChild(o);
  }
  sel.value = String(cfg.approval_timeout_ms);
  sel.onchange = async () => {
    const v = Number(sel.value);
    const patch = { approval_timeout_ms: v === cfg.approval_timeout_default_ms ? null : v };
    try {
      const r = await api('/sessions/' + S.id + '/settings', { method: 'POST', body: JSON.stringify(patch) });
      cfg = Object.assign({}, cfg, r);
      sessionNotice('审批超时已更新');
      row('system', '会话设置', '审批超时已更新');
    } catch (e) {
      sessionNotice('设置失败：' + e.message, true);
      row('error', '设置失败', e.message);
    }
  };
  sec1.appendChild(sel);
  body.appendChild(sec1);

  const secRounds = el('div', 'gear-sec');
  secRounds.appendChild(el('div', 'gear-label', '轮次上限' + (cfg.max_rounds_overridden ? '（已覆盖）' : '（默认）')));
  const rounds = el('input', 'gear-input');
  rounds.type = 'number'; rounds.min = '20'; rounds.max = '1000'; rounds.step = '1'; rounds.value = cfg.max_rounds;
  const roundsRow = el('div', 'gear-row');
  roundsRow.append(el('span', 'gear-mini', '轮'), rounds, el('span', 'gear-mini', '20–1000'));
  secRounds.appendChild(roundsRow);
  const saveRounds = el('button', 'ghost mini', '保存轮次上限');
  saveRounds.onclick = async () => {
    const value = Number(rounds.value);
    if (!Number.isInteger(value) || value < 20 || value > 1000) {
      sessionNotice('设置失败：轮次上限需为 20–1000 的整数', true);
      return;
    }
    try {
      const r = await api('/sessions/' + S.id + '/settings', { method: 'POST', body: JSON.stringify({ max_rounds: value }) });
      cfg = Object.assign({}, cfg, r);
      sessionNotice('轮次上限已更新为 ' + value + '（下一轮生效，70% 预警）');
      row('system', '会话设置', '轮次上限已更新为 ' + value + '（下一轮生效，70% 预警）');
      secRounds.querySelector('.gear-label').textContent = '轮次上限（已覆盖）';
    } catch (e) { sessionNotice('设置失败：' + e.message, true); row('error', '设置失败', e.message); }
  };
  const resetRounds = el('button', 'ghost mini', '恢复默认');
  resetRounds.onclick = async () => {
    try {
      const r = await api('/sessions/' + S.id + '/settings', { method: 'POST', body: JSON.stringify({ max_rounds: null }) });
      cfg = Object.assign({}, cfg, r);
      rounds.value = r.max_rounds;
      secRounds.querySelector('.gear-label').textContent = '轮次上限（默认）';
      sessionNotice('轮次上限已恢复默认 ' + r.max_rounds + '（下一轮生效）');
      row('system', '会话设置', '轮次上限已恢复默认 ' + r.max_rounds + '（下一轮生效）');
    } catch (e) { sessionNotice('设置失败：' + e.message, true); row('error', '设置失败', e.message); }
  };
  const roundsActions = el('div', 'gear-row');
  roundsActions.append(saveRounds, resetRounds);
  secRounds.appendChild(roundsActions);
  secRounds.appendChild(el('div', 'gear-mini', '默认 ' + cfg.max_rounds_default + ' 轮；达到 70% 提前预警，连续失败熔断与金额提醒/时间硬闸不受影响。'));
  body.appendChild(secRounds);

  const sec2 = el('div', 'gear-sec');
  sec2.appendChild(el('div', 'gear-label', '金额（每满 ¥1 自动提醒，不中断；硬闸 0 = 关闭）'));
  const hard = el('input', 'gear-input'); hard.type = 'number'; hard.step = '0.0001'; hard.value = cfg.hard_cost;
  const hardRow = el('div', 'gear-row');
  hardRow.append(el('span', 'gear-mini', '硬闸'), hard);
  sec2.appendChild(hardRow);
  const saveCost = el('button', 'ghost mini', '保存硬闸');
  saveCost.onclick = async () => {
    try {
      const r = await api('/sessions/' + S.id + '/settings', { method: 'POST', body: JSON.stringify({ hard_cost: Number(hard.value) }) });
      cfg = Object.assign({}, cfg, r);
      sessionNotice('金额硬闸已更新（0 = 关闭）');
      row('system', '会话设置', '金额硬闸已更新（0 = 关闭）');
      refresh();
    } catch (e) { sessionNotice('设置失败：' + e.message, true); row('error', '设置失败', e.message); }
  };
  sec2.appendChild(saveCost);
  body.appendChild(sec2);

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
      const r = await api('/sessions/' + S.id + '/settings', {
        method: 'POST',
        body: JSON.stringify({ allow_rules: lines(allow), ask_rules: lines(ask), deny_rules: lines(deny) })
      });
      cfg = Object.assign({}, cfg, r);
      sessionNotice('权限规则已更新（本会话生效）');
      row('system', '会话设置', '权限规则已更新（本会话生效）');
    } catch (e) { sessionNotice('设置失败：' + e.message, true); row('error', '设置失败', e.message); }
  };
  sec3.appendChild(saveRules);
  body.appendChild(sec3);

  body.appendChild(el('div', 'gear-note', '模型与权限模式用输入区下拉切换（模式升权需审批）。headless=' + cfg.headless + '。'));
}

/* 页签点击：弹窗由 main.js 绑定打开/关闭/快捷键。 */
document.querySelectorAll('#settingsModal .settings-tab').forEach((b) => {
  b.onclick = () => selectSettingsTab(b.dataset.tab);
});
