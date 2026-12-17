/* 浏览器通知：偏好存 localStorage，只有页面获得通知授权且开关开启时推送（对齐原生 Notifier 的审批/成本提醒）。 */
const PREF_KEY = { approval: 'codeagent_notify_approval', cost: 'codeagent_notify_cost' };

export function notifyEnabled(kind) {
  try { return localStorage.getItem(PREF_KEY[kind]) !== '0'; } catch (e) { return true; }
}

export function setNotifyEnabled(kind, on) {
  try { localStorage.setItem(PREF_KEY[kind], on ? '1' : '0'); } catch (e) { /* 隐私模式/禁用存储时忽略 */ }
}

export function notificationPermission() {
  if (typeof Notification === 'undefined') return 'unsupported';
  return Notification.permission || 'default';
}

export function notificationStatusText() {
  const p = notificationPermission();
  if (p === 'granted') return '已授权';
  if (p === 'denied') return '已拒绝';
  if (p === 'unsupported') return '浏览器不支持';
  return '未授权';
}

export async function requestNotificationPermission() {
  if (typeof Notification === 'undefined') return 'unsupported';
  try { return await Notification.requestPermission(); } catch (e) { return Notification.permission || 'denied'; }
}

export function webNotify(kind, title, body, onClick, tag) {
  if (!notifyEnabled(kind)) return;
  if (notificationPermission() !== 'granted') return;
  try {
    const n = new Notification(title, { body: body || '', tag: tag || ('codeagent-' + kind) });
    n.onclick = () => {
      try {
        window.focus();
        if (onClick) onClick();
      } finally {
        n.close();
      }
    };
  } catch (e) { /* 部分浏览器/移动端不支持构造系统通知，静默降级为页内 toast */ }
}
