export const H5_PREFIX = '/h5';
const VIEW_MODE_KEY = 'injection_statistics_mes_view_mode';

export function isH5Pathname(pathname: string): boolean {
  return pathname === H5_PREFIX || pathname.startsWith(`${H5_PREFIX}/`);
}

export function isH5Route(): boolean {
  return typeof window !== 'undefined' && isH5Pathname(window.location.pathname);
}

/**
 * 手机访问旧地址时，自动切到 /h5 前缀的 H5 地址；
 * 例如 /worklogs → /h5/worklogs，保留查询参数和 hash 票据。
 */
export function normalizeInitialH5Location(): void {
  if (typeof window === 'undefined') return;
  const { pathname, search, hash } = window.location;
  if (isH5Pathname(pathname)) return;
  let saved: string | null = null;
  try { saved = localStorage.getItem(VIEW_MODE_KEY); } catch { /* ignore */ }
  const narrow = window.matchMedia('(max-width: 820px)').matches;
  const shouldUseH5 = saved === 'mobile' || (saved !== 'desktop' && narrow);
  if (!shouldUseH5) return;
  if (pathname.startsWith('/api/') || pathname.startsWith('/assets/')) return;
  const nextPath = pathname === '/' ? H5_PREFIX : `${H5_PREFIX}${pathname}`;
  window.history.replaceState(null, '', `${nextPath}${search}${hash}`);
}

export function getH5Basename(): string | undefined {
  return isH5Route() ? H5_PREFIX : undefined;
}

export function h5Href(path: string): string {
  if (isH5Pathname(path)) return path;
  const normalized = path.startsWith('/') ? path : `/${path}`;
  return `${H5_PREFIX}${normalized}`;
}

/** 当前页面切到 H5 地址（用于电脑端点击“移动端”） */
export function currentH5Href(): string {
  const { pathname, search, hash } = window.location;
  return `${h5Href(pathname)}${search}${hash}`;
}

/** 当前 H5 页面切回普通地址（用于移动端点击“电脑端”） */
export function desktopHrefFromH5(): string {
  const { pathname, search, hash } = window.location;
  let next = pathname;
  if (isH5Pathname(pathname)) {
    next = pathname === H5_PREFIX ? '/' : pathname.slice(H5_PREFIX.length) || '/';
  }
  return `${next}${search}${hash}`;
}

/** 当前处于 H5 路由时给站内地址补上 /h5 前缀，否则保持原样 */
export function toH5AwareHref(path: string): string {
  return isH5Route() ? h5Href(path) : path;
}