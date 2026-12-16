import { api } from './api.js';
import { row } from './messages.js';
import { loadCommands, newSession } from './sessions.js';
import { $, RT, S, autoGrow, el, hideWelcome, input, suggest } from './state.js';
import { stickBottom } from './timeline.js';
import { refresh } from './view.js';
/* ── 命令派发（选择器复用） ───────────────────────── */
export async function runCommand(text) {
  if (!S.id) await newSession();
  try {
    await api('/sessions/' + S.id + '/commands', { method: 'POST', body: JSON.stringify({ input: text }) });
  } catch (e) {
    row('error', '命令失败', e.message);
  }
  await refresh();
}

/* ── 发送 / 附件 ────────────────────────────────── */
export async function send() {
  if (S.continueBtn) { S.continueBtn.remove(); S.continueBtn = null; }
  S.turnRounds = 0;
  input.placeholder = '给 code-agent 发消息…';
  const raw = input.value;
  const text = S.paste ? raw.replace(PASTE_TOKEN, S.paste) : raw;
  if (!text.trim() && !S.images.length) return;
  S.history.push(text);
  S.histIdx = S.history.length;
  const imgs = S.images.map((i) => i.dataUrl);
  input.value = '';
  clearPaste();
  clearImages();
  autoGrow();
  hideSuggest();
  hideWelcome();
  stickBottom(true);
  if (!S.id) await newSession();
  try {
    if (text.startsWith('/')) {
      const body = { input: text };
      if (RT.pendingConfirm && text.trim() === '/' + RT.pendingConfirm) { body.confirm = true; RT.pendingConfirm = null; }
      await api('/sessions/' + S.id + '/commands', { method: 'POST', body: JSON.stringify(body) });
      loadCommands();
    } else {
      await api('/sessions/' + S.id + '/message', {
        method: 'POST',
        body: JSON.stringify({ text: text || '（见附图）', priority: $('steer').checked ? 'HIGH' : 'NORMAL', images: imgs })
      });
    }
  } catch (e) { row('error', '提交失败', e.message); }
}

export const PASTE_TOKEN = '[[PASTED]]';
export function clearPaste() {
  S.paste = null;
  $('pendingPaste').className = 'paste hidden';
  $('pendingPaste').textContent = '';
}
export function clearImages() {
  S.images = [];
  $('pendingImages').className = 'images hidden';
  $('pendingImages').textContent = '';
}
export function addImage(name, dataUrl) {
  S.images.push({ name: name, dataUrl: dataUrl });
  const box = $('pendingImages');
  box.className = 'images';
  const chip = el('div', 'imgchip');
  const img = el('img'); img.src = dataUrl; img.alt = name;
  chip.appendChild(img);
  chip.appendChild(el('span', null, name));
  const x = el('button', 'ghost mini', '移除');
  x.onclick = () => {
    S.images = S.images.filter((i) => i.dataUrl !== dataUrl);
    chip.remove();
    if (!S.images.length) box.className = 'images hidden';
  };
  chip.appendChild(x);
  box.appendChild(chip);
}
export function readImageFile(file) {
  const reader = new FileReader();
  reader.onload = () => addImage(file.name, String(reader.result));
  reader.readAsDataURL(file);
}
/* ── 补全 ───────────────────────────────────────── */
export function hideSuggest() {
  suggest.className = 'suggest hidden';
  suggest.textContent = '';
  S.sugItems = [];
  S.sugKind = null;
}
export function showSuggest(kind, items) {
  S.sugKind = kind;
  S.sugItems = items;
  S.sugIdx = 0;
  suggest.textContent = '';
  items.forEach((it, i) => {
    const n = el('div', 'item' + (i === 0 ? ' sel' : ''));
    n.appendChild(el('span', 'k', it.key));
    n.appendChild(el('span', 'd', it.desc || ''));
    n.onmousedown = (ev) => { ev.preventDefault(); S.sugIdx = i; applySuggest(); };
    suggest.appendChild(n);
  });
  suggest.className = 'suggest';
}
export function moveSuggest(d) {
  if (!S.sugItems.length) return;
  S.sugIdx = (S.sugIdx + d + S.sugItems.length) % S.sugItems.length;
  [...suggest.children].forEach((c, i) => c.className = 'item' + (i === S.sugIdx ? ' sel' : ''));
  suggest.children[S.sugIdx].scrollIntoView({ block: 'nearest' });
}
export function applySuggest() {
  const it = S.sugItems[S.sugIdx];
  if (!it) return;
  const v = input.value;
  if (S.sugKind === 'slash') {
    input.value = '/' + it.key + (it.hint ? ' ' : '');
  } else {
    const at = v.lastIndexOf('@');
    input.value = v.slice(0, at + 1) + it.key + (it.key.endsWith('/') ? '' : ' ');
  }
  hideSuggest();
  autoGrow();
  input.focus();
  if (S.sugKind === 'at' && it.key.endsWith('/')) triggerSuggest();
}
export async function triggerSuggest() {
  const v = input.value;
  if (v.startsWith('/') && !v.includes(' ')) {
    const q = v.slice(1);
    const items = S.commands.filter((c) => c.name.startsWith(q)).map((c) => ({
      key: c.name, desc: c.description + '（' + (c.kind === 'CONTROL' ? '控制类' : '提示类') + '）',
      hint: c.argument_hint
    }));
    items.length ? showSuggest('slash', items) : hideSuggest();
    return;
  }
  const at = v.lastIndexOf('@');
  if (at >= 0 && !/\s/.test(v.slice(at + 1))) {
    const prefix = v.slice(at + 1);
    try {
      const r = await api('/files?session_id=' + S.id + '&prefix=' + encodeURIComponent(prefix));
      const items = (r.entries || []).slice(0, 40).map((e) => ({ key: e, desc: '' }));
      items.length ? showSuggest('at', items) : hideSuggest();
    } catch (e) { hideSuggest(); }
    return;
  }
  hideSuggest();
}
