import type { WorkLogOrder } from '../types';

/** 读取一行报工记录上的派工单列表；旧数据只有单个 woNo/hubPgNo 时自动兼容为一条 */
export function rowOrders(row: { orders?: WorkLogOrder[]; woNo?: string; hubPgNo?: string; productName?: string }): WorkLogOrder[] {
  const list = Array.isArray(row.orders) ? row.orders.map((o) => ({ ...o })) : [];
  if (list.length > 0) return list;
  if (row.woNo || row.hubPgNo) {
    return [{ hubPgNo: row.hubPgNo || '', woNo: row.woNo || '', productName: row.productName || '' }];
  }
  return [];
}

export function displayOrders(row: { orders?: WorkLogOrder[]; woNo?: string; hubPgNo?: string; productName?: string }): WorkLogOrder[] {
  const list = rowOrders(row);
  return list.length > 0 ? list : [{ hubPgNo: '', woNo: '', productName: '' }];
}

export function primaryFromOrders(orders: WorkLogOrder[]) {
  const first = orders.find((o) => (o.hubPgNo || o.woNo || '').trim());
  return {
    orders,
    hubPgNo: first?.hubPgNo || '',
    woNo: first?.woNo || '',
    productName: first?.productName || '',
  };
}

export function cleanOrders(orders: WorkLogOrder[] | undefined): WorkLogOrder[] {
  const seen = new Set<string>();
  const result: WorkLogOrder[] = [];
  for (const o of orders || []) {
    const hubPgNo = String(o.hubPgNo || '').trim();
    const woNo = String(o.woNo || '').trim();
    if (!hubPgNo && !woNo) continue;
    const key = `${woNo}|${hubPgNo}`;
    if (seen.has(key)) continue;
    seen.add(key);
    result.push({ hubPgNo, woNo, productName: String(o.productName || '').trim() });
  }
  return result;
}

export function rowProducts(row: { orders?: WorkLogOrder[]; productName?: string }): string {
  const names = Array.from(new Set((row.orders || []).map((o) => String(o.productName || '').trim()).filter(Boolean)));
  return names.length ? names.join('、') : (row.productName || '');
}

export function rowOrderNos(row: { orders?: WorkLogOrder[]; woNo?: string }): string {
  const list = Array.from(new Set((row.orders || []).map((o) => String(o.woNo || '').trim()).filter(Boolean)));
  return list.length ? list.join('、') : (row.woNo || '');
}

export function rowHubPgNos(row: { orders?: WorkLogOrder[]; hubPgNo?: string }): string {
  const list = Array.from(new Set((row.orders || []).map((o) => String(o.hubPgNo || o.woNo || '').trim()).filter(Boolean)));
  return list.length ? list.join('、') : (row.hubPgNo || '');
}