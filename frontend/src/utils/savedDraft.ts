import type { PlanItem } from '../types';

export interface SavedPlanDraft {
  date: string;
  planNo: string;
  revokedNo: string;
  savedAt: string;
  items: PlanItem[];
  qtyChanges?: any[];
}

const keyOf = (date: string) => `injection_statistics_mes_plan_draft_${date}`;

export function savePlanDraft(date: string, planNo: string, revokedNo: string, items: PlanItem[], qtyChanges?: any[]) {
  try {
    const payload: SavedPlanDraft = {
      date,
      planNo: planNo || '',
      revokedNo: revokedNo || '',
      savedAt: new Date().toISOString(),
      items: items.map((it) => ({ ...it, planStatus: '草稿' })),
      qtyChanges: qtyChanges || [],
    };
    localStorage.setItem(keyOf(date), JSON.stringify(payload));
    return payload.savedAt;
  } catch {
    return '';
  }
}

export function readPlanDraft(date: string): SavedPlanDraft | null {
  try {
    const raw = localStorage.getItem(keyOf(date));
    if (!raw) return null;
    const data = JSON.parse(raw) as SavedPlanDraft;
    if (!data || !Array.isArray(data.items) || data.items.length === 0) return null;
    return data;
  } catch {
    return null;
  }
}

export function clearPlanDraft(date: string) {
  try {
    localStorage.removeItem(keyOf(date));
  } catch {
    // ignore
  }
}