import { resolve } from './approvals.js';
import { restoreBlocksCache } from './blocks.js';
import { send } from './compose.js';
import { mdBody, row } from './messages.js';
import { openPersisted, switchLive } from './sessions.js';
import { RT, S, __PROBE, authToken, cacheLoad, cacheRecord, el, input } from './state.js';
import { finishReplay, markReplay, scrollStick, thinkSnippet } from './timeline.js';
import { handle } from './sse-handlers.js';
/* SSE 自建重连：浏览器 EventSource 自动重连会沿用打开时的 URL（含旧 f<seq>），
   服务端优先 query 续传点，会从打开时重放已渲染事件。这里关掉自动重连，自己退避重连。 */
export let sseAttempt = 0;
/* 非活跃会话的 /events 会一直 400：探测到就停止自动重连，挂常驻提示等用户点加载 */
export let ssePausedToast = null;
export let ssePausedSid = '';

/* 逐帧重放缓存：分块走 rAF，首屏几百毫秒内先出一批行，同时避免长任务 */
export function cacheReplay(list, tok) {
  return new Promise((resolve) => {
    RT.replaying = true;
    clearTimeout(RT.replayIdleTimer);
    RT.replayIdleTimer = 0;
    let i = 0;
    const step = () => {
      if (tok !== RT.cacheEpoch) { resolve(); return; }
      const t0 = __PROBE ? performance.now() : 0;
      const end = Math.min(i + 600, list.length);
      for (; i < end; i++) {
        const n = list[i][0];
        const p = list[i][1];
        S.replayClock = p && p.ts ? Date.parse(p.ts) : null;
        handle(n, p);
      }
      if (__PROBE) {
        const st = window.__stats;
        st.cacheReplay += performance.now() - t0;
        st.cacheItems = list.length;
      }
      if (i < list.length) requestAnimationFrame(step); else resolve();
    };
    requestAnimationFrame(step);
  });
}

/* 打开会话事件流：有缓存先上屏，再让服务端只补尾段；无缓存走原整段回放。
   缓存重放期间 SSE 立刻连上，尾段帧先压进 RT.cacheHold，重放完按序补渲——
   后台页签 rAF 被节流也不会拖慢连接，服务端环形缓冲更不会因此丢帧。 */
export async function openSessionEvents() {
  const id = S.id;
  const tok = ++RT.cacheEpoch;
  const t0 = performance.now();
  S.lastEventId = 0;
  S.lastFileSeq = 0;
  RT.cacheHold = null;
  let rec = null;
  try { rec = await cacheLoad(id); } catch (e) { rec = null; }
  if (tok !== RT.cacheEpoch || S.id !== id) return;
  if (rec && rec.v === 2 && Array.isArray(rec.blocks) && rec.blocks.length) {
    RT.cacheState.v2 = true;
    RT.cacheState.painted = true;
    if (rec.last) S.lastEventId = rec.last;
    S.lastFileSeq = rec.seq || 0;
    restoreBlocksCache(rec);
    if (__PROBE) window.__stats.cacheLoadMs = Math.round(performance.now() - t0);
    if (!S.es) connect();
    return;
  }
  if (rec && rec.v === 1 && Array.isArray(rec.events) && rec.events.length) {
    RT.cacheState.events = rec.events;
    RT.cacheState.painted = true;
    S.lastEventId = rec.last || 0;
    if (__PROBE) window.__stats.cacheLoadMs = Math.round(performance.now() - t0);
    const hold = [];
    RT.cacheHold = hold;
    const rep = cacheReplay(rec.events, tok);
    connect();
    await rep;
    if (RT.cacheHold === hold) RT.cacheHold = null;
    if (tok !== RT.cacheEpoch || S.id !== id) return;
    finishReplay();
    if (hold.length) {
      RT.replaying = true;
      for (let j = 0; j < hold.length; j++) {
        const n = hold[j][0];
        const p = hold[j][1];
        S.replayClock = p && p.replayed && p.ts ? Date.parse(p.ts) : null;
        handle(n, p);
        cacheRecord(n, p);
      }
      finishReplay();
    }
  } else if (__PROBE) {
    window.__stats.cacheLoadMs = Math.round(performance.now() - t0);
  }
  if (!S.es) connect();
}

export function connect() {
  if (RT.sseRetryTimer) { clearTimeout(RT.sseRetryTimer); RT.sseRetryTimer = 0; }
  if (S.es) S.es.close();
  const tok = authToken();
  const url = '/api/sessions/' + S.id + '/events' + (S.lastEventId ? '?last_event_id=' + S.lastEventId : '')
    + (tok ? (S.lastEventId ? '&' : '?') + 'token=' + encodeURIComponent(tok) : '');
  const es = new EventSource(url);
  S.es = es;
  es.onopen = () => { sseAttempt = 0; clearSsePaused(); };
  es.onerror = () => {
    if (S.es !== es) return;
    // 关掉 EventSource 的自动重连（它不更新 URL），按最新 S.lastEventId 自己连：
    // 服务端只补发真缺口，不会把本次打开以来的事件再发一遍造成时间线重复。
    es.close();
    S.es = null;
    const sid = S.id;
    if (!sid) return;
    // EventSource 拿不到 HTTP 状态码：主动探测会话是否还在后端内存。
    // 后端重启/归档后 /events 恒 400，盲重试只是空转；此时停下并提示点击加载。
    fetch('/api/sessions/' + encodeURIComponent(sid), { cache: 'no-store' })
      .then((r) => {
        if (S.id !== sid || S.es) return;
        if (r.status === 400 || r.status === 404) { showSsePaused(sid); return; }
        scheduleSseReconnect(sid);
      })
      .catch(() => { if (S.id === sid && !S.es) scheduleSseReconnect(sid); });
  };
  // 后端明确回 session_gone（会话已不在内存）时立即提示，不等连接错误
  es.addEventListener('session_gone', () => showSsePaused(S.id));
  const names = ['hello', 'replay_notice', 'session_start', 'phase', 'queue_changed', 'user_message', 'token', 'thinking',
    'message', 'budget', 'compacting', 'compressed', 'workspace_lock', 'tool_call', 'tool_result', 'permission_ask', 'permission_result',
    'question_ask', 'question_result', 'timeline', 'model_switch', 'cost_notice', 'cost_estimate',
    'error', 'result', 'command_result', 'subagent_start', 'subagent_progress', 'subagent_done',
    'failure_hint', 'spec_card', 'verify_run', 'verify_nudge', 'pollution', 'citation_warning',
    'todos', 'tasks', 'plan_approved', 'checkpoint_reverted', 'worktree'];
  names.forEach((n) => es.addEventListener(n, (ev) => {
    // 只记"f<轨迹序号>"型 id：跨后端重启稳定；实时帧的环形序号交给 EventSource 自己重连用，
    // 不拿来当续传点（后端重启后序号失效，会造成整段回放闪屏）
    if (ev.lastEventId && ev.lastEventId[0] === 'f') S.lastEventId = ev.lastEventId;
    let p = {};
    const tParse = __PROBE ? performance.now() : 0;
    try { p = JSON.parse(ev.data); } catch (e) { p = { raw: ev.data }; }
    // 实时帧带轨迹序号 _seq：把续传点钉成 f<seq>（缓存下次打开只补尾段）。渲染用不到，取完剔掉
    if (p && p._seq) { S.lastFileSeq = p._seq; S.lastEventId = 'f' + p._seq; delete p._seq; }
    // 缓存重放中：尾段帧先压住，重放结束后按序补渲，避免与历史行交错
    if (RT.cacheHold) { RT.cacheHold.push([n, p]); return; }
    if (__PROBE) {
      const st = window.__stats;
      const t1 = performance.now();
      st.parse += t1 - tParse;
      st.byEvent.__parse = (st.byEvent.__parse || 0) + (t1 - tParse);
      if (!st.firstEventAt) st.firstEventAt = Math.round(t1);
      /* 轨迹补发的事件带落盘 ts：耗时按事件时间还原；实时事件无 ts，用墙钟。 */
      S.replayClock = p && p.replayed && p.ts ? Date.parse(p.ts) : null;
      markReplay(p);
      const t2 = performance.now();
      try { handle(n, p); cacheRecord(n, p); } finally {
        const t3 = performance.now();
        st.handle += t3 - t2;
        st.byEvent[n] = (st.byEvent[n] || 0) + (t3 - t2);
        st.cnt[n] = (st.cnt[n] || 0) + 1;
        st.n++;
        if (p.replayed) st.lastReplayAt = Math.round(t3);
        else if (st.lastReplayAt) st.liveAfter++;
      }
      return;
    }
    /* 轨迹补发的事件带落盘 ts：耗时按事件时间还原；实时事件无 ts，用墙钟。 */
    S.replayClock = p && p.replayed && p.ts ? Date.parse(p.ts) : null;
    markReplay(p);
    handle(n, p);
    cacheRecord(n, p);
  }));
}

export function scheduleSseReconnect(sid) {
  sseAttempt += 1;
  const delay = Math.min(20000, 1000 * Math.pow(2, Math.min(sseAttempt - 1, 4)));
  RT.sseRetryTimer = setTimeout(() => {
    RT.sseRetryTimer = 0;
    if (S.id === sid) connect();
  }, delay);
}

/* 会话已不在后端内存（重启/归档）：常驻提示，点击重新加载；加载成功后 onopen 自动撤掉 */
export function showSsePaused(sid) {
  if (ssePausedToast && document.body.contains(ssePausedToast) && ssePausedSid === sid) return;
  if (ssePausedToast) ssePausedToast.remove();
  let wrap = document.getElementById('toasts');
  if (!wrap) {
    wrap = el('div');
    wrap.id = 'toasts';
    wrap.className = 'toast-wrap';
    document.body.appendChild(wrap);
  }
  const t = el('div', 'toast');
  t.appendChild(el('div', 't-title', '事件流已断开'));
  t.appendChild(el('div', 't-body', '会话已暂停（后端可能重启过），点击此提示重新加载。'));
  t.onclick = () => {
    t.remove();
    ssePausedToast = null;
    ssePausedSid = '';
    if (S.sessData.live.some((s) => s.session_id === sid)) switchLive(sid);
    else openPersisted(sid);
  };
  wrap.appendChild(t);
  ssePausedToast = t;
  ssePausedSid = sid;
  sseAttempt = 0;
}

export function clearSsePaused() {
  if (ssePausedToast) ssePausedToast.remove();
  ssePausedToast = null;
  ssePausedSid = '';
}

export function scheduleRender(live) {
  if (live.raf) return;
  live.raf = requestAnimationFrame(() => {
    live.raf = 0;
    mdBody(live.body, live.raw);
    scrollStick();
  });
}

export function scheduleThinkRender(t) {
  if (t.raf) return;
  t.raf = requestAnimationFrame(() => {
    t.raf = 0;
    t.pre.textContent = t.raw;
    t.snippet = thinkSnippet(t.raw);
    scrollStick();
  });
}

export function flushThink(t) {
  if (t.raf) { cancelAnimationFrame(t.raf); t.raf = 0; }
  t.pre.textContent = t.raw;
  t.snippet = thinkSnippet(t.raw);
}

export function continueCurrentTurn(go) {
  if (S.busy || go.disabled) return;
  go.disabled = true;
  input.value = '继续当前会话，保留已有上下文，从上次收敛交代的遗留项接着做';
  send();
}
export function ensureContinueAction() {
  if (S.busy || S.continueBtn) return;
  const body = row('warn', '本轮已达上限', '可在当前会话继续；历史、工作区和任务进度都会保留，工具将自动恢复。');
  const go = el('button', 'ghost mini loop-continue', '继续当前会话（恢复工具）');
  go.title = '开启新一轮并恢复工具，不新建会话';
  go.onclick = () => continueCurrentTurn(go);
  S.continueBtn = go;
  body.parentElement.appendChild(go);
  input.placeholder = '本轮已达上限，点「继续当前会话」或直接发送消息；无需新建会话';
}
