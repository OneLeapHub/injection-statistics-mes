// 车间机台清单：注塑机 1号机 ~ 30号机、35号机 ~ 69号机（无 31~34号机），另含生产线、车床
export const MACHINE_NUMBERS: number[] = [
  ...Array.from({ length: 30 }, (_, i) => i + 1),
  ...Array.from({ length: 35 }, (_, i) => i + 35),
];
export const MACHINE_COUNT = MACHINE_NUMBERS.length;
export const MACHINES: string[] = [
  ...MACHINE_NUMBERS.map((n) => `${n}号机`),
  '生产线',
  '车床',
];

/** 把各种机台写法统一展示为「数字+号机」：Z-01-R(注塑机) -> 1号机，生产线/车床原样返回 */
export function machineDisplayName(v: any): string {
  const s = String(v ?? '').trim();
  if (!s) return '—';
  if (s.includes('生产线') || s.includes('流水线') || s.includes('车床')) return s;
  const m = s.match(/\d+/);
  return m ? `${Number(m[0])}号机` : s;
}