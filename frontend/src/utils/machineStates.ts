const STORAGE_KEY = 'zhisu:custom-machine-states';

/** 读取本机手动添加过的机台状态选项 */
export function loadCustomMachineStates(): string[] {
  try {
    const raw = window.localStorage.getItem(STORAGE_KEY);
    if (!raw) return [];
    const arr = JSON.parse(raw);
    return Array.isArray(arr) ? arr.filter((x): x is string => typeof x === 'string' && x.trim().length > 0) : [];
  } catch {
    return [];
  }
}

/** 保存本机手动添加的机台状态选项 */
export function saveCustomMachineStates(list: string[]) {
  try {
    window.localStorage.setItem(STORAGE_KEY, JSON.stringify(list));
  } catch {
    /* ignore quota / privacy mode */
  }
}
