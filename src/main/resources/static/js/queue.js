import { api } from './api.js';
import { removeApproval } from './approvals.js';
import { clipReceipt, row } from './messages.js';
import { $, S, el } from './state.js';
export function syncApprovals(ids) {
  S.pendingApprovals = new Set(ids || []);
  Object.keys(S.approvals).forEach((id) => {
    if (!S.pendingApprovals.has(id)) removeApproval(id);
  });
}

export function renderQueue(items) {
  S.queue = items;
  const ids = new Set(items.map((item) => item.id));
  S.queueDrafts.forEach((_, id) => { if (!ids.has(id)) S.queueDrafts.delete(id); });
  if (!ids.has(S.queueEditing)) S.queueEditing = null;
  const box = $('messageQueue');
  box.replaceChildren();
  if (!items.length) {
    box.classList.add('hidden');
    $('queueHint').textContent = '';
    return;
  }
  const head = el('div', 'queue-head', '待发送');
  const count = el('span', 'queue-count', items.length + ' 条');
  head.appendChild(count);
  box.appendChild(head);
  items.forEach((item) => {
    const row = el('div', 'queue-item');
    row.dataset.id = item.id;
    const order = el('span', 'queue-order', String(item.position).padStart(2, '0'));
    if (item.internal) {
      // 子代理回执由宿主自动送达，正文是结构化 JSON，不提供编辑/插队
      const text = el('span', 'queue-text', clipReceipt(item.text));
      text.title = item.text;
      const status = el('span', 'queue-status high', '轮次边界自动送达');
      const actions = el('div', 'queue-actions');
      const remove = el('button', 'queue-remove', '移除');
      remove.type = 'button';
      remove.onclick = () => removeQueued(item.id, remove);
      actions.append(remove);
      row.append(order, text, status, actions);
      box.appendChild(row);
      return;
    }
    const text = el('span', 'queue-text', item.text);
    text.title = item.text;
    const status = el('span', 'queue-status' + (item.priority === 'HIGH' ? ' high' : ''),
      item.priority === 'HIGH' ? '轮次边界插入' : '当前轮结束后');
    const actions = el('div', 'queue-actions');
    const edit = el('button', 'queue-edit', '编辑');
    edit.type = 'button';
    edit.title = '编辑待发送消息';
    edit.setAttribute('aria-label', '编辑待发送消息：' + item.text);
    edit.onclick = () => beginQueueEdit(item, row);
    const remove = el('button', 'queue-remove', '移除');
    remove.type = 'button';
    remove.title = '从待发送队列移除';
    remove.setAttribute('aria-label', '移除待发送消息：' + item.text);
    remove.onclick = () => removeQueued(item.id, remove);
    if (item.priority === 'HIGH') {
      actions.append(edit, remove);
    } else {
      const promote = el('button', 'queue-promote', '插队');
      promote.type = 'button';
      promote.title = '在下一轮次边界提前执行';
      promote.setAttribute('aria-label', '插队提前执行：' + item.text);
      promote.onclick = () => promoteQueued(item.id, promote);
      actions.append(promote, edit, remove);
    }
    row.append(order, text, status, actions);
    box.appendChild(row);
    if (S.queueEditing === item.id) beginQueueEdit(item, row);
  });
  box.classList.remove('hidden');
  $('queueHint').textContent = items.length + ' 条待发送';
}

export function beginQueueEdit(item, row) {
  if (S.queueEditing && S.queueEditing !== item.id) S.queueDrafts.delete(S.queueEditing);
  if (!S.queueDrafts.has(item.id)) S.queueDrafts.set(item.id, item.text);
  S.queueEditing = item.id;
  row.classList.add('editing');
  const editor = el('textarea', 'queue-editor');
  editor.value = S.queueDrafts.get(item.id);
  editor.rows = 2;
  editor.setAttribute('aria-label', '编辑待发送消息');
  row.querySelector('.queue-text').replaceWith(editor);
  const actions = row.querySelector('.queue-actions');
  const save = el('button', 'queue-save', '保存');
  save.type = 'button';
  const cancel = el('button', 'queue-cancel', '取消');
  cancel.type = 'button';
  actions.replaceChildren(save, cancel);
  editor.oninput = () => {
    S.queueDrafts.set(item.id, editor.value);
    save.disabled = !editor.value.trim();
  };
  editor.onkeydown = (event) => {
    if (event.key === 'Enter' && !event.shiftKey) {
      event.preventDefault();
      event.stopPropagation();
      save.click();
    } else if (event.key === 'Escape') {
      event.preventDefault();
      event.stopPropagation();
      cancel.click();
    }
  };
  save.onclick = () => saveQueueEdit(item.id, save);
  cancel.onclick = () => {
    S.queueDrafts.delete(item.id);
    S.queueEditing = null;
    renderQueue(S.queue);
  };
  requestAnimationFrame(() => {
    editor.focus();
    editor.setSelectionRange(editor.value.length, editor.value.length);
  });
}

export async function saveQueueEdit(queueId, button) {
  if (!S.id || !queueId) return;
  const text = S.queueDrafts.get(queueId);
  if (!text || !text.trim()) return;
  button.disabled = true;
  try {
    const result = await api('/sessions/' + S.id + '/queue/' + encodeURIComponent(queueId),
      { method: 'PATCH', body: JSON.stringify({ text }) });
    S.queueDrafts.delete(queueId);
    S.queueEditing = null;
    if (!result.updated) row('warn', '消息已出队', '该消息已开始执行或已被移除，编辑未生效。');
    renderQueue(result.queued_messages || S.queue);
  } catch (e) {
    button.disabled = false;
    row('error', '编辑失败', e.message);
  }
}

export async function promoteQueued(queueId, button) {
  if (!S.id || !queueId) return;
  button.disabled = true;
  try {
    const result = await api('/sessions/' + S.id + '/queue/' + encodeURIComponent(queueId) + '/promote',
      { method: 'POST' });
    if (!result.promoted) row('warn', '消息已出队', '该消息已开始执行或已被移除，插队未生效。');
    renderQueue(result.queued_messages || S.queue);
  } catch (e) {
    button.disabled = false;
    row('error', '插队失败', e.message);
  }
}

export async function removeQueued(queueId, button) {
  if (!S.id || !queueId) return;
  button.disabled = true;
  try {
    await api('/sessions/' + S.id + '/queue/' + encodeURIComponent(queueId), { method: 'DELETE' });
  } catch (e) {
    button.disabled = false;
    row('error', '移除失败', e.message);
  }
}
