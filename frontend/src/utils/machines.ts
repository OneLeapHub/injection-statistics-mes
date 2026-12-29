// 车间机台清单：注塑机共 69 台（1号机 ~ 69号机），另含生产线、车床
export const MACHINE_COUNT = 69;
export const MACHINES: string[] = [
  ...Array.from({ length: MACHINE_COUNT }, (_, i) => `${i + 1}号机`),
  '生产线',
  '车床',
];