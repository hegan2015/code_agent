import { api } from './api.js';
import { row } from './messages.js';
import { $, S, closeMenus, el } from './state.js';
import { refresh } from './view.js';
/* ── 设置功能菜单 ───────────────────────────────── */
export async function modelSection(g) {
  const sec = el('div', 'gear-sec');
  sec.appendChild(el('div', 'gear-label', '模型配置（自定义 OpenAI 兼容模型）'));
  let data;
  try { data = await api('/models' + (S.id ? '?session_id=' + encodeURIComponent(S.id) : '')); S.models = data.models || []; }
  catch (e) { sec.appendChild(el('div', 'gear-mini', '模型加载失败：' + e.message)); g.appendChild(sec); return; }
  if (data.auto) {
    const a = data.auto;
    sec.appendChild(el('div', 'gear-mini', 'auto 路由：能力档=' + (a.strong || 'local-stub')
      + ' · 默认=' + (a.default || 'local-stub')
      + (a.spent != null ? ' · 已花 ' + Number(a.spent).toFixed(4) : '')));
    const work = a.work || a.plan;
    if (work) {
      sec.appendChild(el('div', 'gear-mini', '当前选择：' + (work.model || '默认') + ' — ' + (work.reason || '')
        + (work.fallbacks && work.fallbacks.length ? ' · 备选 ' + work.fallbacks.join(' → ') : '')));
    } else if (a.note) {
      sec.appendChild(el('div', 'gear-mini', a.note));
    }
  }

  const listBox = el('div', 'model-list');
  const form = el('div', 'model-form hidden');
  const fName = el('input', 'gear-input'); fName.placeholder = '名称（字母数字 _-）';
  const fUrl = el('input', 'gear-input'); fUrl.placeholder = 'base_url（https://…/v1）';
  const fWin = el('input', 'gear-input'); fWin.type = 'number'; fWin.placeholder = 'context_window（默认 128000）';
  const fEnv = el('input', 'gear-input'); fEnv.placeholder = 'api_key_env（默认 CODEAGENT_API_KEY）';
  const fVis = el('input'); fVis.type = 'checkbox';
  const mkRow = (label, node) => { const r = el('div', 'gear-row'); r.appendChild(el('span', 'gear-mini model-flabel', label)); r.appendChild(node); return r; };
  form.appendChild(mkRow('名称', fName));
  form.appendChild(mkRow('地址', fUrl));
  form.appendChild(mkRow('窗口', fWin));
  form.appendChild(mkRow('Key env', fEnv));
  const visRow = el('div', 'gear-row'); visRow.appendChild(el('span', 'gear-mini model-flabel', '视觉')); visRow.appendChild(fVis);
  form.appendChild(visRow);
  const formBtns = el('div', 'gear-row');
  const save = el('button', 'ghost mini', '保存');
  const cancel = el('button', 'ghost mini', '取消');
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
      S.models = r.models || [];
      form.classList.add('hidden');
      renderList();
      row('system', '模型配置', '已保存模型 ' + body.name);
    } catch (e) { row('error', '模型保存失败', e.message); }
  };

  const renderList = () => {
    listBox.textContent = '';
    if (!S.models.length) listBox.appendChild(el('div', 'gear-mini', '尚未配置模型'));
    S.models.forEach((mo) => {
      const r = el('div', 'gear-row model-row');
      const sym = mo.price_currency === 'USD' ? '$' : '¥';
      const priceBit = mo.input_price != null
        ? ' · ' + sym + mo.input_price + ' / ' + sym + mo.output_price + '（每百万 token）'
        : ' · 未定价';
      const info = el('span', 'model-info', mo.name + ' · ' + (mo.context_window || '?')
        + (mo.vision ? ' · 视觉' : '') + priceBit + (mo.key_configured === false ? ' · 未配Key' : ''));
      info.title = mo.base_url || '';
      r.appendChild(info);
      const ed = el('button', 'ghost mini', '编辑');
      ed.onclick = () => openForm(mo);
      const del = el('button', 'ghost mini', '删除');
      del.onclick = async () => {
        if (!confirm('删除模型 ' + mo.name + '？')) return;
        try {
          const r2 = await api('/models/' + encodeURIComponent(mo.name), { method: 'DELETE' });
          S.models = r2.models || [];
          renderList();
          row('system', '模型配置', '已删除模型 ' + mo.name);
        } catch (e) { row('error', '模型删除失败', e.message); }
      };
      r.append(ed, del);
      listBox.appendChild(r);
    });
  };

  const addBtn = el('button', 'ghost mini', '＋ 添加模型');
  addBtn.onclick = () => openForm(null);
  sec.appendChild(listBox);
  sec.appendChild(addBtn);
  sec.appendChild(form);
  sec.appendChild(el('div', 'gear-mini', '密钥不入界面：写入 ' + (data.key_dir || '~/.config/code-agent')
    + '/<名称>.key（chmod 600）或设置对应环境变量。'));
  g.appendChild(sec);
  renderList();
}

/* ── MCP 服务器管理（界面化增删改 + 热加载） ─────── */
export async function mcpSection(g, gs) {
  const sec = el('div', 'gear-sec');
  sec.appendChild(el('div', 'gear-label', 'MCP 服务器'));
  let st;
  try { st = await api('/mcp'); }
  catch (e) { sec.appendChild(el('div', 'gear-mini', 'MCP 加载失败：' + e.message)); g.appendChild(sec); return; }
  const userCfg = (gs && gs.user && gs.user.mcpServers) || {};
  const listBox = el('div', 'model-list');
  const form = el('div', 'model-form hidden');
  const fName = el('input', 'gear-input'); fName.placeholder = '名称（字母数字 _-）';
  const fCmd = el('input', 'gear-input'); fCmd.placeholder = 'command（stdio 必填，与 url 二选一）';
  const fArgs = el('textarea', 'gear-ta'); fArgs.rows = 2; fArgs.placeholder = 'args：每行一个';
  const fUrl = el('input', 'gear-input'); fUrl.placeholder = 'url（streamable-http 必填）';
  const fEnv = el('textarea', 'gear-ta'); fEnv.rows = 2; fEnv.placeholder = 'env：JSON 对象，可空';
  const fDis = el('input'); fDis.type = 'checkbox';
  const mkRow = (label, node) => { const r = el('div', 'gear-row'); r.appendChild(el('span', 'gear-mini model-flabel', label)); r.appendChild(node); return r; };
  form.appendChild(mkRow('名称', fName));
  form.appendChild(mkRow('command', fCmd));
  form.appendChild(mkRow('args', fArgs));
  form.appendChild(mkRow('url', fUrl));
  form.appendChild(mkRow('env', fEnv));
  const disRow = el('div', 'gear-row'); disRow.appendChild(el('span', 'gear-mini model-flabel', '禁用')); disRow.appendChild(fDis);
  form.appendChild(disRow);
  const btns = el('div', 'gear-row');
  const save = el('button', 'ghost mini', '保存并连接');
  const cancel = el('button', 'ghost mini', '取消');
  btns.append(save, cancel);
  form.appendChild(btns);
  cancel.onclick = () => form.classList.add('hidden');

  const renderList = () => {
    listBox.textContent = '';
    const servers = st.servers || [];
    const connected = servers.filter((sv) => sv.state === 'connected').length;
    const summary = listBox.appendChild(el('div', 'gear-mini',
      '已连接 ' + connected + '/' + servers.length + ' · 工具 ' + (st.tool_count != null ? st.tool_count : '?')
      + ' · 懒加载 ' + (st.lazy ? '开' : '关')));
    summary.title = (st.warnings || []).join('；');
    if (!servers.length) listBox.appendChild(el('div', 'gear-mini', '尚未配置 MCP server'));
    servers.forEach((sv) => {
      const name = sv.name || sv.server;
      const r = el('div', 'gear-row model-row');
      const info = el('span', 'model-info', name + ' · ' + (sv.state || '?') + ' · 工具 ' + (sv.tools != null ? sv.tools : '?'));
      info.title = sv.error || '';
      r.appendChild(info);
      const rc = el('button', 'ghost mini', '重连');
      rc.onclick = async () => {
        try { await api('/mcp/' + encodeURIComponent(name) + '/reconnect', { method: 'POST' }); st = await api('/mcp'); renderList(); }
        catch (e) { row('error', '重连失败', e.message); }
      };
      const ed = el('button', 'ghost mini', '编辑');
      ed.onclick = () => openForm(name);
      const del = el('button', 'ghost mini', '删除');
      if (!userCfg[name]) { del.disabled = true; del.title = '项目级配置不可在界面删除'; }
      del.onclick = async () => {
        if (!confirm('删除 MCP server ' + name + '？')) return;
        try {
          await api('/mcp/' + encodeURIComponent(name), { method: 'DELETE' });
          st = await api('/mcp');
          delete userCfg[name];
          renderList();
          row('system', 'MCP', '已删除 ' + name);
        } catch (e) { row('error', 'MCP 删除失败', e.message); }
      };
      r.append(rc, ed, del);
      listBox.appendChild(r);
    });
  };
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
      row('error', 'MCP 保存失败', 'command 与 url 必填其一'); return;
    }
    if (fEnv.value.trim()) {
      try { config.env = JSON.parse(fEnv.value); }
      catch (e) { row('error', 'MCP 保存失败', 'env 不是合法 JSON'); return; }
    }
    if (fDis.checked) config.disabled = true;
    try {
      const r = await api('/mcp', { method: 'POST', body: JSON.stringify({ name, config }) });
      userCfg[name] = config;
      st = await api('/mcp');
      form.classList.add('hidden');
      renderList();
      row('system', 'MCP', '已保存 ' + name + ' · ' + r.state + (r.error ? ' · ' + r.error : ' · 工具 ' + r.tool_count));
    } catch (e) { row('error', 'MCP 保存失败', e.message); }
  };
  const addBtn = el('button', 'ghost mini', '＋ 添加 server');
  addBtn.onclick = () => openForm(null);
  sec.appendChild(listBox);
  sec.appendChild(addBtn);
  sec.appendChild(form);
  sec.appendChild(el('div', 'gear-mini', '写入用户级 settings.json 的 mcpServers 段并热加载；stdio 用 command，远程用 url（streamable-http）。'));
  g.appendChild(sec);
  renderList();
}

/* ── Skills 技能管理（用户级增删改 + 热加载） ─────────── */
export async function skillsSection(g) {
  const sec = el('div', 'gear-sec');
  sec.appendChild(el('div', 'gear-label', 'Skills 技能'));
  const listBox = el('div', 'model-list');
  const form = el('div', 'model-form hidden');
  const fName = el('input', 'gear-input'); fName.placeholder = '名称（小写字母/数字/连字符，如 code-review）';
  const fDesc = el('input', 'gear-input'); fDesc.placeholder = 'description（触发描述：做什么、何时用）';
  const fBody = el('textarea', 'gear-ta'); fBody.rows = 8; fBody.placeholder = '技能正文（Markdown）：步骤、检查项、反模式…';
  form.appendChild(mkRow2('名称', fName));
  form.appendChild(mkRow2('描述', fDesc));
  form.appendChild(el('div', 'gear-mini', '正文'));
  form.appendChild(fBody);
  const btns = el('div', 'gear-row');
  const save = el('button', 'ghost mini', '保存技能');
  const cancel = el('button', 'ghost mini', '取消');
  btns.append(save, cancel);
  form.appendChild(btns);
  cancel.onclick = () => form.classList.add('hidden');

  let skillsList = [];
  const query = () => '/skills' + (S.id ? '?session_id=' + encodeURIComponent(S.id) : '');
  const load = async () => {
    const data = await api(query());
    skillsList = data.skills || [];
  };
  const projectNote = '项目级技能请在项目 .codeagent/skills 目录中管理';
  const renderList = () => {
    listBox.textContent = '';
    const loaded = skillsList.filter((sk) => sk.loaded).length;
    listBox.appendChild(el('div', 'gear-mini', '共 ' + skillsList.length + ' 项 · 本轮已加载 ' + loaded + ' · 用户级目录 ~/.codeagent/skills'));
    if (!skillsList.length) listBox.appendChild(el('div', 'gear-mini', '尚未配置技能'));
    skillsList.forEach((sk) => {
      const name = sk.name || '';
      const scope = sk.scope === 'project' ? '项目级' : '用户级';
      const bits = [scope];
      if (sk.loaded) bits.push('已加载');
      if (sk.provides_tools) bits.push('自带工具');
      const r = el('div', 'gear-row model-row');
      const info = el('span', 'model-info', name + ' · ' + bits.join(' · ') + (sk.description ? ' — ' + sk.description : ''));
      info.title = (sk.description || '')
        + ((sk.allowed_tools || []).length ? '\nallowed-tools: ' + sk.allowed_tools.join(', ') : '')
        + ((sk.resources || []).length ? '\nreferences: ' + sk.resources.join(', ') : '');
      r.appendChild(info);
      const ed = el('button', 'ghost mini', '编辑');
      if (sk.scope !== 'user') { ed.disabled = true; ed.title = projectNote; }
      ed.onclick = () => openForm(sk);
      const del = el('button', 'ghost mini', '删除');
      if (sk.scope !== 'user') { del.disabled = true; del.title = projectNote; }
      del.onclick = async () => {
        if (!confirm('删除技能 ' + name + '？将删除 ~/.codeagent/skills/' + name + ' 目录。')) return;
        try {
          await api('/skills/' + encodeURIComponent(name), { method: 'DELETE' });
          await load(); renderList();
          row('system', 'Skills', '已删除 ' + name);
        } catch (e) { row('error', 'Skills 删除失败', e.message); }
      };
      r.append(ed, del);
      listBox.appendChild(r);
    });
  };
  const openForm = async (sk) => {
    form.classList.remove('hidden');
    if (!sk) {
      fName.value = ''; fName.disabled = false; fDesc.value = ''; fBody.value = '';
      fName.focus();
      return;
    }
    fName.value = sk.name; fName.disabled = true;
    fDesc.value = sk.description || '';
    fBody.value = '';
    try {
      const d = await api('/skills/' + encodeURIComponent(sk.name) + (S.id ? '?session_id=' + encodeURIComponent(S.id) : ''));
      fDesc.value = d.description || '';
      fBody.value = d.body || '';
      fBody.focus();
    } catch (e) { row('error', 'Skills 读取失败', e.message); }
  };
  save.onclick = async () => {
    const name = fName.value.trim();
    const description = fDesc.value.trim();
    const body = fBody.value.trim();
    if (!name || !description || !body) { row('error', 'Skills 保存失败', '名称、描述、正文均为必填'); return; }
    try {
      const r = await api('/skills', { method: 'POST', body: JSON.stringify({ name, description, body }) });
      await load();
      form.classList.add('hidden');
      renderList();
      row('system', 'Skills', '已保存 ' + r.name + '（' + r.scope + '）');
    } catch (e) { row('error', 'Skills 保存失败', e.message); }
  };
  const addBtn = el('button', 'ghost mini', '＋ 添加技能');
  addBtn.onclick = () => openForm(null);
  sec.appendChild(listBox);
  sec.appendChild(addBtn);
  sec.appendChild(form);
  sec.appendChild(el('div', 'gear-mini', '写入用户级 ~/.codeagent/skills/<name>/SKILL.md 并热加载；name/description 进 L1 常驻，正文由 LoadSkill 按需加载，references/ 走 L3。'));
  g.appendChild(sec);
  try {
    await load();
    renderList();
  } catch (e) {
    listBox.textContent = '';
    listBox.appendChild(el('div', 'gear-mini', 'Skills 加载失败：' + e.message));
  }
}

/* ── 压缩 / 向量索引 全局设置 ───────────────────── */
export async function tuningSection(g, gs) {
  const merged = (gs && gs.merged) || {};
  const compact = merged.compact || {};
  const index = merged.index || {};
  const embedding = merged.embedding || {};
  const sec = el('div', 'gear-sec');
  sec.appendChild(el('div', 'gear-label', '上下文压缩'));
  const en = el('input'); en.type = 'checkbox'; en.checked = compact.enabled !== false;
  const enRow = el('div', 'gear-row');
  enRow.append(el('span', 'gear-mini', '自动压缩'), en);
  sec.appendChild(enRow);
  const ad = el('input'); ad.type = 'checkbox'; ad.checked = compact.adaptive !== false;
  const adRow = el('div', 'gear-row');
  adRow.append(el('span', 'gear-mini', '阈值自适应（按缓存命中率/窗口压力/累计花费微调）'), ad);
  sec.appendChild(adRow);
  const ev = el('input', 'gear-input'); ev.type = 'number'; ev.step = '0.05'; ev.placeholder = 'evict_ratio 0.5~0.95';
  ev.value = compact.evict_ratio != null ? compact.evict_ratio : '';
  const su = el('input', 'gear-input'); su.type = 'number'; su.step = '0.05'; su.placeholder = 'summary_ratio 0.5~0.95';
  su.value = compact.summary_ratio != null ? compact.summary_ratio : '';
  const r2 = el('div', 'gear-row');
  r2.append(el('span', 'gear-mini', '驱逐'), ev, el('span', 'gear-mini', '摘要'), su);
  sec.appendChild(r2);
  const saveC = el('button', 'ghost mini', '保存压缩设置');
  saveC.onclick = async () => {
    const c = { enabled: en.checked, adaptive: ad.checked };
    if (ev.value !== '') c.evict_ratio = Number(ev.value);
    if (su.value !== '') c.summary_ratio = Number(su.value);
    try {
      await api('/settings', { method: 'POST', body: JSON.stringify({ compact: c }) });
      row('system', '设置', '压缩设置已更新（手动 /compact 不受开关影响）');
    } catch (e) { row('error', '设置失败', e.message); }
  };
  sec.appendChild(saveC);
  sec.appendChild(el('div', 'gear-mini', '阈值留空用默认；增量摘要自动合并上一轮摘要；自适应开启后暖缓存推迟驱逐、冷缓存提前驱逐。'));
  g.appendChild(sec);

  const sec2 = el('div', 'gear-sec');
  sec2.appendChild(el('div', 'gear-label', '向量索引 / 语义检索'));
  const ien = el('input'); ien.type = 'checkbox'; ien.checked = index.enabled !== false;
  const iRow = el('div', 'gear-row');
  iRow.append(el('span', 'gear-mini', '启用索引'), ien);
  sec2.appendChild(iRow);
  const emb = el('select', 'gear-select');
  [['auto', 'auto（配了远程用远程，否则本地）'], ['local', 'local（确定性 TF-IDF）'], ['remote', 'remote（OpenAI 兼容 embeddings）']]
    .forEach(([v, t]) => { const o = el('option', null, t); o.value = v; emb.appendChild(o); });
  emb.value = index.embedder || 'auto';
  sec2.appendChild(mkRow2('embedder', emb));
  const em = el('input', 'gear-input'); em.placeholder = 'embedding model（如 text-embedding-3-small）';
  em.value = embedding.model || '';
  const eu = el('input', 'gear-input'); eu.placeholder = 'embedding base_url（https://…/v1）';
  eu.value = embedding.base_url || '';
  const ek = el('input', 'gear-input'); ek.placeholder = 'api_key_env（默认 OPENAI_API_KEY）';
  ek.value = embedding.api_key_env || '';
  const eb = el('input', 'gear-input'); eb.placeholder = 'batch_size（默认 64；DashScope 上限 10）';
  eb.value = embedding.batch_size == null ? '' : String(embedding.batch_size);
  sec2.appendChild(mkRow2('model', em));
  sec2.appendChild(mkRow2('base_url', eu));
  sec2.appendChild(mkRow2('key env', ek));
  sec2.appendChild(mkRow2('batch_size', eb));
  const saveI = el('button', 'ghost mini', '保存索引设置');
  saveI.onclick = async () => {
    const body = { index: { enabled: ien.checked, embedder: emb.value } };
    const e = {};
    if (em.value.trim()) e.model = em.value.trim();
    if (eu.value.trim()) e.base_url = eu.value.trim();
    if (ek.value.trim()) e.api_key_env = ek.value.trim();
    const bn = Number(eb.value.trim());
    if (eb.value.trim() && Number.isFinite(bn) && bn >= 1) e.batch_size = Math.min(256, Math.round(bn));
    if (Object.keys(e).length) body.embedding = e;
    try {
      await api('/settings', { method: 'POST', body: JSON.stringify(body) });
      row('system', '设置', '索引设置已更新（下次检索生效）');
      loadIdx();
    } catch (e2) { row('error', '设置失败', e2.message); }
  };
  sec2.appendChild(saveI);
  const idxLine = el('div', 'gear-mini', '索引状态：读取中…');
  const rebuild = el('button', 'ghost mini', '立即重建索引');
  const idxRow = el('div', 'gear-row');
  idxRow.appendChild(rebuild);
  sec2.appendChild(idxRow);
  sec2.appendChild(idxLine);
  const wsQuery = () => (S.id ? '?session_id=' + encodeURIComponent(S.id) : '');
  const idxText = (r, prefix) => prefix + (r.enabled ? '启用' : '关闭')
    + ' · embedder=' + (r.embedder || '未建')
    + ' · ' + (r.files || 0) + ' 文件 / ' + (r.chunks || 0) + ' chunks'
    + (r.built_at ? ' · 构建 ' + r.built_at : '')
    + (r.note ? ' · ' + r.note : '');
  async function loadIdx() {
    try { idxLine.textContent = idxText(await api('/index/status' + wsQuery()), '索引状态：'); }
    catch (e) { idxLine.textContent = '索引状态读取失败：' + e.message; }
  }
  rebuild.onclick = async () => {
    rebuild.disabled = true;
    idxLine.textContent = '重建中…（大仓库可能需要几十秒）';
    try {
      const r = await api('/index/refresh', { method: 'POST', body: JSON.stringify(S.id ? { session_id: S.id } : {}) });
      idxLine.textContent = idxText(r, '索引已刷新：');
    } catch (e) { idxLine.textContent = '重建失败：' + e.message; }
    rebuild.disabled = false;
  };
  loadIdx();
  sec2.appendChild(el('div', 'gear-mini', '未配远程端点时自动本地 TF-IDF 兜底；检索为向量+字面混合召回。'));
  g.appendChild(sec2);

  const secWiki = el('div', 'gear-sec');
  secWiki.appendChild(el('div', 'gear-label', '代码库百科 / LSP'));
  const wikiLine = el('div', 'gear-mini', '百科：读取中…');
  const lspLine = el('div', 'gear-mini', 'LSP：读取中…');
  secWiki.append(wikiLine, lspLine);
  g.appendChild(secWiki);
  (async () => {
    try {
      const w = await api('/wiki' + wsQuery());
      wikiLine.textContent = '百科：' + (w.exists
        ? '已生成 · ' + (w.bytes || 0) + ' 字节 · ' + (w.age_hours != null ? w.age_hours + ' 小时前' : '')
        : '未生成') + (w.plan_exists ? ' · 有 wiki-plan' : '') + (w.hint ? ' · ' + w.hint : '');
    } catch (e) { wikiLine.textContent = '百科状态读取失败：' + e.message; }
    try {
      const l = await api('/lsp/status' + wsQuery());
      lspLine.textContent = 'LSP：' + ((l.servers || []).length
        ? l.servers.map((s) => s.name + '(' + s.source + (s.running ? '·运行中' : '') + ')').join('、')
        : (l.hint || '无可用服务'));
    } catch (e) { lspLine.textContent = 'LSP 状态读取失败：' + e.message; }
  })();
}
/* ── 记忆治理（用户级 + 项目级：查看 / 编辑 / 新建 / 删除） ── */
export async function memorySection(g) {
  const sec = el('div', 'gear-sec');
  sec.appendChild(el('div', 'gear-label', '记忆（跨会话，用户级 + 项目级）'));
  const meta = el('div', 'gear-mini', '读取中…');
  const bar = el('div', 'gear-row');
  const scopeSel = el('select', 'gear-select');
  [['', '全部'], ['user', '用户级'], ['project', '项目级']].forEach(([v, t]) => {
    const o = el('option', null, t); o.value = v; scopeSel.appendChild(o);
  });
  const qInput = el('input', 'gear-input'); qInput.placeholder = '搜索标题/正文';
  bar.append(scopeSel, qInput);
  const listBox = el('div', 'model-list');
  const form = el('div', 'model-form hidden');
  const fScope = el('select', 'gear-select');
  [['project', '项目级'], ['user', '用户级']].forEach(([v, t]) => {
    const o = el('option', null, t); o.value = v; fScope.appendChild(o);
  });
  const fTitle = el('input', 'gear-input'); fTitle.placeholder = '标题（如：构建命令约定）';
  const fType = el('input', 'gear-input'); fType.placeholder = 'type（如 经验 / 约束 / user / note）';
  const fBody = el('textarea', 'gear-ta'); fBody.rows = 6; fBody.placeholder = '记忆正文（Markdown）；改动下一轮注入生效';
  form.appendChild(mkRow2('层级', fScope));
  form.appendChild(mkRow2('标题', fTitle));
  form.appendChild(mkRow2('类型', fType));
  form.appendChild(el('div', 'gear-mini', '正文'));
  form.appendChild(fBody);
  const btns = el('div', 'gear-row');
  const save = el('button', 'ghost mini', '保存记忆');
  const cancel = el('button', 'ghost mini', '取消');
  btns.append(save, cancel);
  form.appendChild(btns);
  cancel.onclick = () => form.classList.add('hidden');

  let entries = [];
  let editing = null;
  const query = () => {
    const p = new URLSearchParams();
    if (S.id) p.set('session_id', S.id);
    if (scopeSel.value) p.set('scope', scopeSel.value);
    if (qInput.value.trim()) p.set('q', qInput.value.trim());
    const qs = p.toString();
    return '/memory' + (qs ? '?' + qs : '');
  };
  const load = async () => {
    const data = await api(query());
    entries = data.entries || [];
    meta.textContent = '共 ' + entries.length + ' 条 · 用户级 ' + (data.user_dir || '')
      + ' · 项目级 ' + (data.project_dir || '');
  };
  const renderList = () => {
    listBox.textContent = '';
    if (!entries.length) listBox.appendChild(el('div', 'gear-mini', '暂无记忆（模型可用 Remember 写入，或点下方新建）'));
    entries.forEach((e) => {
      const r = el('div', 'gear-row model-row');
      const info = el('span', 'model-info', (e.scope === 'user' ? '[用户] ' : '[项目] ') + e.title
        + (e.type ? ' · ' + e.type : '') + (e.written_at ? ' · ' + e.written_at : '')
        + ' · ' + e.name + '.md · ' + (e.size || 0) + 'B');
      info.title = e.name + '.md';
      r.appendChild(info);
      const ed = el('button', 'ghost mini', '编辑');
      ed.onclick = () => openForm(e);
      const del = el('button', 'ghost mini', '删除');
      del.onclick = async () => {
        if (!confirm('删除记忆 ' + e.name + '（' + (e.scope === 'user' ? '用户级' : '项目级') + '）？')) return;
        try {
          const p = new URLSearchParams();
          if (S.id) p.set('session_id', S.id);
          const qs = p.toString();
          await api('/memory/' + e.scope + '/' + encodeURIComponent(e.name + '.md') + (qs ? '?' + qs : ''), { method: 'DELETE' });
          await load(); renderList();
          row('system', '记忆', '已删除 ' + e.name);
        } catch (err) { row('error', '记忆删除失败', err.message); }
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
    fTitle.value = e.title || '';
    fTitle.disabled = false;
    fType.value = e.type || '';
    fBody.value = '';
    try {
      const p = new URLSearchParams();
      if (S.id) p.set('session_id', S.id);
      const qs = p.toString();
      const d = await api('/memory/' + e.scope + '/' + encodeURIComponent(e.name + '.md') + (qs ? '?' + qs : ''));
      fTitle.value = d.title || '';
      fType.value = d.type || '';
      fBody.value = d.body || '';
      fBody.focus();
    } catch (err) { row('error', '记忆读取失败', err.message); }
  };
  save.onclick = async () => {
    const title = fTitle.value.trim();
    const type = fType.value.trim();
    const body = fBody.value.trim();
    if (!title || !body) { row('error', '记忆保存失败', '标题与正文均为必填'); return; }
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
      renderList();
      row('system', '记忆', '已保存：' + title);
    } catch (err) { row('error', '记忆保存失败', err.message); }
  };
  const addBtn = el('button', 'ghost mini', '＋ 新建记忆');
  addBtn.onclick = () => openForm(null);
  scopeSel.onchange = async () => { try { await load(); renderList(); } catch (e) { row('error', '记忆加载失败', e.message); } };
  let qTimer = null;
  qInput.oninput = () => { clearTimeout(qTimer); qTimer = setTimeout(async () => { try { await load(); renderList(); } catch (e) { /* ignore */ } }, 250); };
  sec.append(meta, bar, listBox, addBtn, form);
  sec.appendChild(el('div', 'gear-mini', '记忆与 MemoryService 注入同源：总览每轮注入，正文由 MemorySearch 按需检索；编辑/删除下一轮生效。'));
  g.appendChild(sec);
  try { await load(); renderList(); }
  catch (e) { meta.textContent = '记忆加载失败：' + e.message; }
}

export function mkRow2(label, node) {
  const r = el('div', 'gear-row');
  r.appendChild(el('span', 'gear-mini model-flabel', label));
  r.appendChild(node);
  return r;
}

export async function toggleGear() {
  const g = $('gearMenu');
  const willOpen = g.classList.contains('hidden');
  closeMenus();
  if (!willOpen) return;
  g.textContent = '';
  g.appendChild(el('div', 'gear-title', '设置'));
  const loading = el('div', 'gear-mini', '加载中…');
  g.appendChild(loading);
  g.classList.remove('hidden');
  let gs = null;
  try { gs = await api('/settings'); } catch (e) { /* 全局设置读取失败不阻断其余段 */ }
  await mcpSection(g, gs);
  await skillsSection(g);
  loading.remove();
  await modelSection(g);
  await tuningSection(g, gs);
  await memorySection(g);
  if (!S.id) {
    g.appendChild(el('div', 'gear-note', '会话设置需先开始会话。'));
    return;
  }
  let cfg;
  try { cfg = await api('/sessions/' + S.id + '/settings'); }
  catch (e) { g.appendChild(el('div', 'pick-empty', '设置加载失败：' + e.message)); return; }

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

  const secRounds = el('div', 'gear-sec');
  secRounds.appendChild(el('div', 'gear-label', '本轮轮次上限' + (cfg.max_rounds_overridden ? '（已覆盖）' : '（默认）')));
  const rounds = el('input', 'gear-input');
  rounds.type = 'number'; rounds.min = '20'; rounds.max = '1000'; rounds.step = '1'; rounds.value = cfg.max_rounds;
  const roundsRow = el('div', 'gear-row');
  roundsRow.append(el('span', 'gear-mini', '轮'), rounds, el('span', 'gear-mini', '20–1000'));
  secRounds.appendChild(roundsRow);
  const saveRounds = el('button', 'ghost mini', '保存轮次上限');
  saveRounds.onclick = async () => {
    const value = Number(rounds.value);
    if (!Number.isInteger(value) || value < 20 || value > 1000) {
      row('error', '设置失败', '轮次上限需为 20–1000 的整数');
      return;
    }
    try {
      await api('/sessions/' + S.id + '/settings', { method: 'POST', body: JSON.stringify({ max_rounds: value }) });
      row('system', '设置', '轮次上限已更新为 ' + value + '（下一轮生效，70% 预警）');
    } catch (e) { row('error', '设置失败', e.message); }
  };
  const resetRounds = el('button', 'ghost mini', '恢复默认');
  resetRounds.onclick = async () => {
    try {
      const r = await api('/sessions/' + S.id + '/settings', { method: 'POST', body: JSON.stringify({ max_rounds: null }) });
      rounds.value = r.max_rounds;
      row('system', '设置', '轮次上限已恢复默认 ' + r.max_rounds + '（下一轮生效）');
    } catch (e) { row('error', '设置失败', e.message); }
  };
  const roundsActions = el('div', 'gear-row');
  roundsActions.append(saveRounds, resetRounds);
  secRounds.appendChild(roundsActions);
  secRounds.appendChild(el('div', 'gear-mini', '默认 ' + cfg.max_rounds_default + ' 轮；达到 70% 提前预警，连续失败熔断与金额提醒/时间硬闸不受影响。'));
  g.appendChild(secRounds);

  // 金额：整元提醒 + 可选硬闸
  const sec2 = el('div', 'gear-sec');
  sec2.appendChild(el('div', 'gear-label', '金额（每满 ¥1 自动提醒，不中断；硬闸 0 = 关闭）'));
  const hard = el('input', 'gear-input'); hard.type = 'number'; hard.step = '0.0001'; hard.value = cfg.hard_cost;
  const row2 = el('div', 'gear-row');
  row2.append(el('span', 'gear-mini', '硬闸'), hard);
  sec2.appendChild(row2);
  const saveCost = el('button', 'ghost mini', '保存硬闸');
  saveCost.onclick = async () => {
    try {
      await api('/sessions/' + S.id + '/settings', { method: 'POST', body: JSON.stringify({ hard_cost: Number(hard.value) }) });
      row('system', '设置', '金额硬闸已更新（0 = 关闭）'); refresh();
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
}
