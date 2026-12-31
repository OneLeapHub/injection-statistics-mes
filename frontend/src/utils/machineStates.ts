/** 机台状态基础选项（报工记录 / 生产计划共用） */
export const MACHINE_STATES = ['生产', '流水线', '待调机', '待换模', '待换状态', '待计划', '待人', '修模', '修模堵孔飞边', '修模前膜热流道'];

const STORAGE_KEY = 'zhisu:custom-machine-states';

export function getCustomMachineStates(): string[] {
  try {
    const raw = window.localStorage.getItem(STORAGE_KEY);
    if (!raw) return [];
    const arr = JSON.parse(raw);
    return Array.isArray(arr) ? arr.filter((x): x is string => typeof x === 'string' && x.trim().length > 0) : [];
  } catch {
    return [];
  }
}

/** 基础选项 + 本地手动添加过的状态 + 当前行已保存的状态（避免历史值显示不出来） */
export function machineStateOptions(current?: string): string[] {
  const list: string[] = [...MACHINE_STATES];
  for (const s of getCustomMachineStates()) if (!list.includes(s)) list.push(s);
  const cur = (current || '').trim();
  if (cur && !list.includes(cur)) list.push(cur);
  return list;
}

/** 记住手动输入的新状态，下次下拉可直接选 */
export function rememberMachineState(value?: string) {
  const s = (value || '').trim();
  if (!s || MACHINE_STATES.includes(s)) return;
  try {
    const arr = getCustomMachineStates();
    if (!arr.includes(s)) {
      arr.push(s);
      window.localStorage.setItem(STORAGE_KEY, JSON.stringify(arr));
    }
  } catch {
    /* ignore quota / privacy mode */
  }
}
