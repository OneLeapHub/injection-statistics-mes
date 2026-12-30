import { useEffect, useRef } from 'react';

const CHANNEL_NAME = 'iqsm-data-refresh';
const STORAGE_KEY = 'iqsm_data_changed_at';

/** 任意设备/页面保存数据后，通知同浏览器其它标签页立即刷新；跨设备依靠聚焦与定时刷新 */
export function notifyDataChanged() {
  try {
    const bc = new BroadcastChannel(CHANNEL_NAME);
    bc.postMessage({ at: Date.now() });
    bc.close();
  } catch { /* ignore */ }
  try {
    localStorage.setItem(STORAGE_KEY, String(Date.now()));
  } catch { /* ignore */ }
  try {
    window.dispatchEvent(new CustomEvent('iqsm-data-refresh'));
  } catch { /* ignore */ }
}

/**
 * PC 端与移动端数据联动：
 * 1. 页面重新获得焦点 / 切回前台时刷新；
 * 2. 同浏览器其它标签页保存数据时立即刷新；
 * 3. 页面可见时每 intervalMs 自动拉取一次，确保另一台设备上的改动也能同步过来。
 */
export function useAutoRefresh(callback: () => void | Promise<void>, enabled = true, intervalMs = 10000) {
  const cbRef = useRef(callback);
  cbRef.current = callback;
  const enabledRef = useRef(enabled);
  enabledRef.current = enabled;

  useEffect(() => {
    let lastRun = 0;
    const run = (force = false) => {
      if (!enabledRef.current || document.hidden) return;
      const now = Date.now();
      if (!force && now - lastRun < 800) return;
      lastRun = now;
      try {
        const result = cbRef.current();
        if (result && typeof (result as Promise<void>).catch === 'function') {
          (result as Promise<void>).catch(() => {});
        }
      } catch { /* ignore */ }
    };
    const onVisibility = () => { if (!document.hidden) run(); };
    const onStorage = (e: StorageEvent) => { if (e.key === STORAGE_KEY) run(true); };
    const onCustom = () => run(true);

    let channel: BroadcastChannel | null = null;
    try {
      channel = new BroadcastChannel(CHANNEL_NAME);
      channel.onmessage = () => run(true);
    } catch { /* ignore */ }

    window.addEventListener('focus', onVisibility);
    document.addEventListener('visibilitychange', onVisibility);
    window.addEventListener('storage', onStorage);
    window.addEventListener('iqsm-data-refresh', onCustom as EventListener);
    const timer = window.setInterval(() => run(), intervalMs);
    return () => {
      window.removeEventListener('focus', onVisibility);
      document.removeEventListener('visibilitychange', onVisibility);
      window.removeEventListener('storage', onStorage);
      window.removeEventListener('iqsm-data-refresh', onCustom as EventListener);
      window.clearInterval(timer);
      try { channel?.close(); } catch { /* ignore */ }
    };
  }, [intervalMs]);
}