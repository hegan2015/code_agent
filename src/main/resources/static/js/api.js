import { $, S } from './state.js';
/* ── API / 顶栏 ───────────────────────────────────── */
export async function api(path, opts) {
  const res = await fetch('/api' + path, Object.assign({ headers: { 'Content-Type': 'application/json' } }, opts));
  const txt = await res.text();
  let data = null;
  try { data = txt ? JSON.parse(txt) : null; } catch (e) { data = { message: txt }; }
  if (!res.ok) {
    const err = new Error((data && (data.code ? data.code + ': ' : '') + (data.message || res.statusText)) || res.statusText);
    err.data = data;
    throw err;
  }
  return data;
}
export function setChip(id, text) { $(id).textContent = text; }
/* 内置 local-stub 仅作内部兜底，界面不展示系统默认模型名。 */
export function modelDisplay(name) {
  if (!name || name === 'local-stub') return '未配置模型';
  const mo = (S.models || []).find((x) => x.name === name);
  return mo && mo.key_configured === false ? name + ' · 未配 Key' : name;
}
export function fmtCompact(n) {
  const v = Number(n) || 0;
  if (v >= 1000000) return (v / 1000000).toFixed(1).replace(/\.0$/, '') + 'm';
  if (v >= 1000) return (v / 1000).toFixed(1).replace(/\.0$/, '') + 'k';
  return String(Math.round(v));
}
