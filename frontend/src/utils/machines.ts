// 车间机台清单：注塑机共 64 台（1号机 ~ 64号机），另含流水线、车床
export const MACHINE_COUNT = 64;
export const MACHINES: string[] = [
  ...Array.from({ length: MACHINE_COUNT }, (_, i) => `${i + 1}号机`),
  '流水线',
  '车床',
];