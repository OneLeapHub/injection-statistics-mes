import { useEffect, useState } from 'react';
import { isH5Route } from './h5Path';

const VIEW_MODE_KEY = 'injection_statistics_mes_view_mode';
const VIEW_MODE_EVENT = 'injection-statistics-mes:view-mode';

export type ViewMode = 'mobile' | 'desktop';

export function getViewMode(): ViewMode | null {
  try {
    const v = localStorage.getItem(VIEW_MODE_KEY);
    return v === 'mobile' || v === 'desktop' ? v : null;
  } catch {
    return null;
  }
}

export function setViewMode(mode: ViewMode | null) {
  try {
    if (mode) localStorage.setItem(VIEW_MODE_KEY, mode);
    else localStorage.removeItem(VIEW_MODE_KEY);
  } catch { /* ignore */ }
  window.dispatchEvent(new Event(VIEW_MODE_EVENT));
}

export function useIsMobile(breakpoint = 820) {
  const query = `(max-width: ${breakpoint}px)`;
  const [mqMobile, setMqMobile] = useState<boolean>(() => (
    typeof window !== 'undefined' && window.matchMedia(query).matches
  ));
  const [forced, setForced] = useState<ViewMode | null>(() => getViewMode());

  useEffect(() => {
    const mq = window.matchMedia(query);
    const onChange = () => setMqMobile(mq.matches);
    const onMode = () => setForced(getViewMode());
    onChange();
    mq.addEventListener('change', onChange);
    window.addEventListener(VIEW_MODE_EVENT, onMode);
    window.addEventListener('storage', onMode);
    return () => {
      mq.removeEventListener('change', onChange);
      window.removeEventListener(VIEW_MODE_EVENT, onMode);
      window.removeEventListener('storage', onMode);
    };
  }, [query]);

  // 只要访问的是 /h5/... 地址，就固定按移动端 H5 渲染（方便电脑上预览/分享 H5 链接）
  if (isH5Route()) return true;
  if (forced === 'mobile') return true;
  if (forced === 'desktop') return false;
  return mqMobile;
}
