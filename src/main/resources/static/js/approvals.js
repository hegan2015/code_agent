import { api } from './api.js';
import { row } from './messages.js';
import { webNotify } from './notify.js';
import { $, RT, S, el, pageHidden } from './state.js';
import { push, scrollStick } from './timeline.js';
/* ── 审批 ─────────────────────────────────────────── */

export function addApproval(p) {
  if (S.approvals[p.request_id]) return;
  S.pendingApprovals.add(p.request_id);
  const box = el('div', 'approval');
  box.appendChild(el('div', 'title', '需要审批：' + p.tool));
  box.appendChild(el('div', 'detail', (p.reason || '') + (p.detail ? '\n' + p.detail : '')));
  box.appendChild(el('pre', null, JSON.stringify(p.args, null, 2)));
  const acts = el('div', 'acts');
  const y = el('button', 'y', '允许 (y)');
  const n = el('button', 'n', '拒绝 (n)');
  const scope = el('select');
  const scopes = [['once', '仅本次'], ['session', '本会话内']];
  if (p.allow_directory) scopes.push(['session_dir', '会话期间允许此目录']);
  scopes.push(['always', '永久允许（写入项目配置）']);
  scopes.forEach(([v, t]) => {
    const o = el('option', null, t); o.value = v; scope.appendChild(o);
  });
  if (p.allow_directory) scope.title = '本会话允许此目录：' + p.allow_directory;
  const reason = el('input');
  reason.placeholder = '拒绝理由（可选）';
  y.onclick = () => resolve(p.request_id, 'allow', scope.value, null);
  n.onclick = () => resolve(p.request_id, 'deny', 'once', reason.value || null);
  acts.append(y, n, scope, reason);
  box.appendChild(acts);
  const total = p.timeout_ms || 0;
  const cd = el('div', 'countdown');
  const bar = el('div', 'cdbar');
  const fill = el('div', 'cdfill');
  bar.appendChild(fill);
  const label = el('span', 'cdlabel');
  cd.append(bar, label);
  box.appendChild(cd);
  const deadline = p.expires_at ? Number(p.expires_at) : Date.now() + total;
  const tick = () => {
    if (pageHidden()) return;
    const left = Math.max(0, deadline - Date.now());
    const pct = total ? (left / total) * 100 : 0;
    fill.style.width = pct.toFixed(1) + '%';
    fill.className = 'cdfill' + (pct < 20 ? ' err' : pct < 50 ? ' warn' : '');
    label.textContent = '超时 ' + Math.ceil(left / 1000) + 's 自动拒绝';
    if (left <= 0) clearInterval(timer);
  };
  const timer = setInterval(tick, 1000);
  tick();
  $('approvals').appendChild(box);
  S.approvals[p.request_id] = { box: box, timer: timer };
  y.focus();
  if (!p.replayed) {
    const body = [p.reason, p.detail].filter(Boolean).join('\n') || JSON.stringify(p.args || {});
    webNotify('approval', '待审批 · ' + p.tool, body, null, 'approval-' + p.request_id);
  }
}
export function removeApproval(id) {
  const a = S.approvals[id];
  if (a) { clearInterval(a.timer); a.box.remove(); delete S.approvals[id]; }
}
export async function resolve(id, decision, scope, reason) {
  try {
    await api('/sessions/' + S.id + '/approvals/' + id, { method: 'POST', body: JSON.stringify({ decision, scope, reason }) });
    removeApproval(id);
  } catch (e) { row('error', '审批失败', e.message); }
}
export function firstApproval() {
  const keys = Object.keys(S.approvals);
  return keys.length ? keys[0] : null;
}

/* ── 提问卡（AskUserQuestion）──────────────────────
   对话内选择卡，不走底部审批托盘：单题单选点一下就提交，
   多题或多选需要点「提交」；作答结果原地回显。 */
export function syncQuestions(ids) {
  S.pendingQuestions = new Set(ids || []);
  Object.keys(S.questions).forEach((id) => {
    const rec = S.questions[id];
    if (!rec) return;
    if (S.pendingQuestions.has(id)) {
      if (rec.state === 'closed') setQuestionState(rec, 'pending');
    } else if (rec.state === 'pending') {
      setQuestionState(rec, 'closed', '已结束，等待结果…');
    }
  });
}

export function addQuestion(p) {
  if (S.questions[p.request_id]) return;
  S.pendingQuestions.add(p.request_id);
  const card = buildQuestionCard(p);
  if (!card) return;
  push(card);
  scrollStick();
}

/** 构建提问卡但不挂载：v2 由对话块渲染器嵌进 question 块，旧路径 addQuestion 复用同一套交互。 */
export function buildQuestionCard(p) {
  if (S.questions[p.request_id]) return S.questions[p.request_id].card;
  const qs = Array.isArray(p.questions) ? p.questions : [];
  if (!qs.length) return null;
  const card = el('div', 'card ask-card');
  card.dataset.qid = p.request_id;
  const head = el('div', 'ask-head');
  head.append(el('span', 'ask-kicker', '需要你拍板'), el('span', 'ask-badge', qs.length + ' 个问题'));
  card.appendChild(head);
  const rec = {
    card, payload: p, state: 'pending', submitted: false,
    picks: qs.map(() => new Set()),
    other: qs.map(() => ''),
    optEls: qs.map(() => []),
    qEls: [], submit: null, note: null
  };
  qs.forEach((q, i) => {
    const block = el('div', 'ask-q');
    const title = el('div', 'ask-q-title');
    title.appendChild(el('span', 'ask-q-no', String(i + 1)));
    title.appendChild(el('span', 'ask-q-text', q.question || ''));
    if (q.multi_select) title.appendChild(el('span', 'ask-q-mode', '可多选'));
    block.appendChild(title);
    const opts = el('div', 'ask-opts');
    (q.options || []).forEach((o) => {
      const btn = el('button', 'ask-opt');
      btn.type = 'button';
      btn.dataset.label = o.label;
      btn.appendChild(el('span', 'ask-opt-label', o.label));
      if (o.description) btn.appendChild(el('span', 'ask-opt-desc', o.description));
      btn.onclick = () => toggleQuestionOption(rec, i, o.label);
      opts.appendChild(btn);
      rec.optEls[i].push(btn);
    });
    block.appendChild(opts);
    const other = el('input', 'ask-other');
    other.type = 'text';
    other.placeholder = '其他（可选，填了就按自定义答案提交）';
    other.oninput = () => { rec.other[i] = other.value; updateQuestionCard(rec); };
    other.onkeydown = (ev) => {
      if (ev.key === 'Enter' && !ev.isComposing) {
        ev.preventDefault();
        submitQuestion(rec);
      }
    };
    block.appendChild(other);
    rec.qEls.push({ block, other });
    card.appendChild(block);
  });
  const foot = el('div', 'ask-actions');
  const submit = el('button', 'ask-submit', '提交选择');
  submit.type = 'button';
  submit.onclick = () => submitQuestion(rec);
  const note = el('span', 'ask-note');
  foot.append(submit, note);
  card.appendChild(foot);
  rec.submit = submit;
  rec.note = note;
  S.questions[p.request_id] = rec;
  if (p.replayed && !S.pendingQuestions.has(p.request_id)) setQuestionState(rec, 'closed', '已结束，等待结果…');
  else if (!S.pendingQuestions.has(p.request_id) && p.state !== 'pending') setQuestionState(rec, 'closed', '已结束，等待结果…');
  else updateQuestionCard(rec);
  return card;
}

export function toggleQuestionOption(rec, i, label) {
  if (rec.state !== 'pending' || rec.submitted) return;
  const q = rec.payload.questions[i];
  const set = rec.picks[i];
  if (q.multi_select) {
    if (set.has(label)) set.delete(label); else set.add(label);
  } else {
    set.clear();
    set.add(label);
    rec.qEls[i].other.value = '';
    rec.other[i] = '';
  }
  rec.optEls[i].forEach((b) => b.classList.toggle('picked', set.has(b.dataset.label)));
  updateQuestionCard(rec);
  if (rec.payload.questions.length === 1 && !q.multi_select) submitQuestion(rec);
}

export function questionAnswers(rec) {
  const out = [];
  for (let i = 0; i < rec.payload.questions.length; i++) {
    const selected = [...rec.picks[i]];
    const other = (rec.other[i] || '').trim();
    if (!selected.length && !other) return null;
    const a = { question: rec.payload.questions[i].question, selected };
    if (other) a.other = other;
    out.push(a);
  }
  return out;
}

export function updateQuestionCard(rec) {
  if (!rec.submit) return;
  if (rec.state !== 'pending' || rec.submitted) {
    rec.submit.disabled = true;
    return;
  }
  const answers = questionAnswers(rec);
  const missing = [];
  rec.payload.questions.forEach((_, i) => {
    if (!rec.picks[i].size && !(rec.other[i] || '').trim()) missing.push(i + 1);
  });
  rec.submit.disabled = !answers;
  const single = rec.payload.questions.length === 1 && !rec.payload.questions[0].multi_select;
  const waitSec = Math.max(1, Math.round((rec.payload.timeout_ms || 90000) / 1000));
  rec.note.textContent = missing.length
    ? '请作答第 ' + missing.join('、') + ' 题'
    : (single ? '选中即提交，也可以填「其他」' : '答案会直接回传给 Agent 继续执行')
      + ' · ' + waitSec + 's 未答按首选项继续';
}

export async function submitQuestion(rec) {
  if (rec.state !== 'pending' || rec.submitted) return;
  const answers = questionAnswers(rec);
  if (!answers) return;
  rec.submitted = true;
  setQuestionState(rec, 'submitting', '已提交，等待 Agent 继续…');
  try {
    await api('/sessions/' + S.id + '/questions/' + rec.payload.request_id, {
      method: 'POST', body: JSON.stringify({ answers })
    });
    S.pendingQuestions.delete(rec.payload.request_id);
    setQuestionState(rec, 'submitted', '已提交，等待 Agent 继续…');
  } catch (e) {
    rec.submitted = false;
    setQuestionState(rec, 'pending', '');
    row('error', '提问提交失败', e.message);
  }
}

export function setQuestionState(rec, state, note) {
  rec.state = state;
  rec.card.dataset.state = state;
  const controls = rec.card.querySelectorAll('button, input');
  for (const n of controls) {
    n.disabled = state !== 'pending';
  }
  if (note !== undefined && rec.note) rec.note.textContent = note;
  if (state === 'pending') {
    rec.submitted = false;
    updateQuestionCard(rec);
  } else if (rec.submit) {
    rec.submit.disabled = true;
  }
}

export function applyQuestionResult(p) {
  S.pendingQuestions.delete(p.request_id);
  const rec = S.questions[p.request_id];
  const answers = Array.isArray(p.answers) ? p.answers : [];
  const status = p.status || 'answered';
  const labels = { answered: '已作答', timeout: '超时·按首选项继续', interrupted: '已中断', error: '提问失败' };
  const label = labels[status] || status;
  if (!rec) {
    if (!RT.v2 && answers.length) {
      const text = answers.map((a) => {
        const parts = [...(a.selected || [])];
        if (a.other) parts.push('其他：' + a.other);
        return a.question + ' → ' + (parts.join('、') || '（未选择）');
      }).join('\n');
      row(status === 'answered' ? 'system' : 'warn', '用户选择', text);
    }
    return;
  }
  rec.submitted = true;
  setQuestionState(rec, status, '');
  answers.forEach((a, i) => {
    const selected = new Set(a.selected || []);
    (rec.optEls[i] || []).forEach((b) => b.classList.toggle('picked', selected.has(b.dataset.label)));
  });
  const badge = rec.card.querySelector('.ask-badge');
  if (badge) {
    badge.textContent = label;
    badge.dataset.state = status === 'answered' ? 'ok' : 'warn';
  }
  if (rec.card.querySelector('.ask-result')) return;
  const res = el('div', 'ask-result');
  if (answers.length) {
    res.appendChild(el('div', 'ask-result-head', label));
    answers.forEach((a) => {
      const line = el('div', 'ask-result-line');
      line.appendChild(el('span', 'ask-result-q', a.question || ''));
      const parts = [...(a.selected || [])];
      if (a.other) parts.push('其他：' + a.other);
      line.appendChild(el('span', 'ask-result-a', parts.join('、') || '（未选择）'));
      res.appendChild(line);
    });
  } else {
    res.textContent = label + (p.note ? '：' + p.note : '');
  }
  rec.card.appendChild(res);
  scrollStick();
}
