import * as XLSX from 'xlsx';
import dayjs from 'dayjs';
import type { AttendanceCellData } from '../types';
import { num } from './format';

export type AttendanceGroup = 'mgmt' | 'worker';

export interface AttendanceImportCell {
  workerGroup: AttendanceGroup;
  empId: string;
  empName: string;
  date: string;
  status: string;
  hours: number;
  report: number;
  remark: string;
  orders: any[];
  manual: boolean;
}

export interface AttendanceImportRow {
  key: string;
  date: string;
  empId: string;
  empName: string;
  workerGroup: AttendanceGroup;
  statusLabel: string;
  hours: number;
  report: number;
  remark: string;
  valid: boolean;
  issue: string;
  anomaly: string;
}

export interface AttendanceImportPreview {
  fileName: string;
  headers: string[];
  rows: AttendanceImportRow[];
  cells: AttendanceImportCell[];
  rawRowCount: number;
  validCount: number;
  errorCount: number;
  anomalyCount: number;
  employees: number;
  dates: number;
}

interface ParseContext {
  month: string;
  defaultGroup: AttendanceGroup;
  names: Record<string, string>;
  existingGroups: Record<string, AttendanceGroup>;
  getExistingCell: (group: AttendanceGroup, empId: string, date: string) => AttendanceCellData;
  getStd: (empId: string) => number;
}

const STATUS_TEXT: Record<string, string> = {
  present: '出勤', rest: '休息', away: '外出', official: '公出', personal: '事假', sick: '病假',
  late: '迟到', early: '早退', off: '脱岗', absent: '旷工', empty: '未填',
};

const STATUS_ALIASES: Record<string, string> = {
  present: 'present', '正常': 'present', '出勤': 'present', '已出勤': 'present', '√': 'present', '✓': 'present', '✔': 'present',
  rest: 'rest', '休': 'rest', '休息': 'rest', '休班': 'rest',
  away: 'away', '外': 'away', '外出': 'away',
  official: 'official', '市': 'official', '公出': 'official', '出差': 'official',
  personal: 'personal', '事': 'personal', '事假': 'personal',
  sick: 'sick', '病': 'sick', '病假': 'sick',
  late: 'late', '迟': 'late', '迟到': 'late',
  early: 'early', '早': 'early', '早退': 'early',
  off: 'off', '脱': 'off', '脱岗': 'off', '未报工': 'off',
  absent: 'absent', '旷': 'absent', '旷工': 'absent',
  empty: 'empty', '未填': 'empty', '空': 'empty', '—': 'empty', '-': 'empty',
};

const COLUMN_ALIASES: Record<string, string[]> = {
  date: ['日期', '考勤日期', '出勤日期', '报工日期', '时间', '统计日期'],
  empId: ['工号', '员工工号', '员工编号', '人员编码', '员工编码', '工号id', '编号'],
  empName: ['姓名', '员工姓名', '名字', '员工名称'],
  group: ['考勤组', '组别', '班组', '分组', '岗位类别', '员工类型', '部门'],
  status: ['考勤状态', '状态', '出勤状态', '考勤结果', '结果'],
  hours: ['出勤工时', '工时', '考勤工时', '工作时长', '工作时数'],
  report: ['报工工时', '报工', '报工小时', '报工时长', '飞书报工', '报工小时数'],
  remark: ['备注', '考勤备注', '说明'],
  orderNo: ['工单号', '报工单号', '工单编号'],
  product: ['产品名称', '产品', '品名', '工单产品'],
};

function normHeader(v: any): string {
  return String(v ?? '')
    .replace(/^\ufeff/, '')
    .replace(/\s+/g, '')
    .replace(/[*＊]/g, '')
    .replace(/[（(].*?[)）]/g, '')
    .replace(/[:：]/g, '')
    .toLowerCase();
}

function pad(n: number): string {
  return String(n).padStart(2, '0');
}

function formatDateParts(y: number, m: number, d: number): string | null {
  if (!y || !m || !d) return null;
  const dt = dayjs(`${y}-${pad(m)}-${pad(d)}`);
  if (!dt.isValid()) return null;
  return `${y}-${pad(m)}-${pad(d)}`;
}

function parseDate(raw: any): string | null {
  if (raw === null || raw === undefined || raw === '') return null;
  if (raw instanceof Date && !Number.isNaN(raw.getTime())) {
    return formatDateParts(raw.getFullYear(), raw.getMonth() + 1, raw.getDate());
  }
  if (typeof raw === 'number' && raw > 59 && raw < 60000) {
    try {
      const p = XLSX.SSF.parse_date_code(raw);
      if (p) return formatDateParts(p.y, p.m, p.d);
    } catch {
      // ignore and fall through
    }
  }
  let s = String(raw).trim();
  if (!s) return null;
  s = s.replace(/年|月/g, '-').replace(/日/g, '').replace(/[./]/g, '-').replace(/\s+/g, ' ');
  const datePart = s.split(' ')[0];
  const m = datePart.match(/^(\d{4})-(\d{1,2})-(\d{1,2})$/);
  if (m) return formatDateParts(Number(m[1]), Number(m[2]), Number(m[3]));
  const compact = datePart.match(/^(\d{4})(\d{2})(\d{2})$/);
  if (compact) return formatDateParts(Number(compact[1]), Number(compact[2]), Number(compact[3]));
  const dt = dayjs(datePart);
  if (dt.isValid() && /^\d{4}[-/]/.test(datePart)) return dt.format('YYYY-MM-DD');
  return null;
}

function parseStatus(raw: any): string | null | undefined {
  const s = String(raw ?? '').trim();
  if (!s) return undefined;
  const lower = s.toLowerCase();
  if (STATUS_ALIASES[lower]) return STATUS_ALIASES[lower];
  if (STATUS_ALIASES[s]) return STATUS_ALIASES[s];
  const noHours = s.replace(/\s*\d+(\.\d+)?\s*[hH小时]*$/, '').trim();
  if (STATUS_ALIASES[noHours]) return STATUS_ALIASES[noHours];
  return null;
}

function parseNumber(raw: any): { value?: number; error?: string } {
  if (raw === null || raw === undefined) return {};
  const s = String(raw).trim();
  if (!s || s === '—' || s === '-' || s === '/') return {};
  const cleaned = s.replace(/小时|h|H/g, '').trim();
  if (!cleaned) return {};
  if (!/^-?\d+(\.\d+)?$/.test(cleaned)) return { error: `不是有效数字` };
  const value = Number(cleaned);
  if (!Number.isFinite(value) || value < 0 || value > 24) return { error: '必须在 0~24 之间' };
  return { value };
}

function classifyGroup(raw: any, fallback: AttendanceGroup): AttendanceGroup {
  const s = String(raw ?? '').trim().toLowerCase();
  if (!s) return fallback;
  if (s === 'mgmt' || s === 'worker') return s;
  if (/管理|技术|支持|办公|职员|管技|后勤/.test(s)) return 'mgmt';
  if (/注塑|打击|操作|生产|工人|车间|一部|二部/.test(s)) return 'worker';
  return fallback;
}

function findHeaderRow(aoa: any[][]): number {
  for (let i = 0; i < Math.min(aoa.length, 15); i++) {
    const row = aoa[i] || [];
    const headers = row.map(normHeader);
    const hits = Object.values(COLUMN_ALIASES).filter((aliases) => aliases.some((a) => headers.includes(normHeader(a)))).length;
    if (hits >= 3) return i;
  }
  return -1;
}

function buildColumnMap(headerRow: any[]): Record<string, number> {
  const map: Record<string, number> = {};
  headerRow.forEach((cell, idx) => {
    const h = normHeader(cell);
    if (!h) return;
    for (const [key, aliases] of Object.entries(COLUMN_ALIASES)) {
      if (map[key] !== undefined) continue;
      if (aliases.some((a) => normHeader(a) === h)) map[key] = idx;
    }
  });
  return map;
}

function getVal(row: any[], colMap: Record<string, number>, key: string): any {
  const idx = colMap[key];
  return idx === undefined ? '' : row[idx];
}

function isRowBlank(row: any[]): boolean {
  return !row || row.every((c) => c === null || c === undefined || String(c).trim() === '');
}

export async function parseAttendanceWorkbook(file: File, ctx: ParseContext): Promise<AttendanceImportPreview> {
  let wb: XLSX.WorkBook;
  if (/\.csv$/i.test(file.name)) {
    const text = (await file.text()).replace(/^\ufeff/, '');
    wb = XLSX.read(text, { type: 'string' });
  } else {
    const buf = await file.arrayBuffer();
    wb = XLSX.read(buf, { type: 'array', cellDates: true });
  }
  const sheetName = wb.SheetNames[0];
  if (!sheetName) throw new Error('Excel 文件里没有工作表');
  const ws = wb.Sheets[sheetName];
  const aoa = XLSX.utils.sheet_to_json<any[]>(ws, { header: 1, defval: '', raw: true });
  const headerIdx = findHeaderRow(aoa);
  if (headerIdx < 0) throw new Error('未找到有效表头，请使用模板或确保包含：日期、工号、姓名、考勤组、考勤状态、出勤工时、报工工时、备注');
  const headers = (aoa[headerIdx] || []).map((c) => String(c ?? '').trim()).filter(Boolean);
  const colMap = buildColumnMap(aoa[headerIdx] || []);
  if (colMap.date === undefined) throw new Error('未找到“日期”列，请使用模板或确保表头包含日期、工号、姓名');
  if (colMap.empId === undefined && colMap.empName === undefined) throw new Error('未找到“工号”或“姓名”列，请使用模板或检查表头');

  const nameToId: Record<string, string> = {};
  Object.entries(ctx.names || {}).forEach(([id, name]) => {
    if (name) nameToId[String(name).trim()] = id;
  });

  interface Agg {
    key: string;
    date: string;
    empId: string;
    empName: string;
    workerGroup: AttendanceGroup;
    hasStatus: boolean;
    status?: string;
    hasHours: boolean;
    hours?: number;
    hasReport: boolean;
    report?: number;
    hasRemark: boolean;
    remark?: string;
    orders: any[];
    issues: string[];
    rawCount: number;
  }

  const aggs = new Map<string, Agg>();
  const badRows: AttendanceImportRow[] = [];
  let rawRowCount = 0;

  for (let r = headerIdx + 1; r < aoa.length; r++) {
    const row = aoa[r] || [];
    if (isRowBlank(row)) continue;
    rawRowCount++;
    const rawDate = getVal(row, colMap, 'date');
    const date = parseDate(rawDate);
    let empId = String(getVal(row, colMap, 'empId') ?? '').trim();
    let empName = String(getVal(row, colMap, 'empName') ?? '').trim();
    if (!empId && empName && nameToId[empName]) empId = nameToId[empName];
    if (!empName && empId) empName = ctx.names[empId] || '';

    const issues: string[] = [];
    if (!date) issues.push(rawDate ? `日期无法识别：${rawDate}` : '缺少日期');
    else if (!date.startsWith(ctx.month)) issues.push(`日期 ${date} 不在 ${ctx.month} 月内`);
    if (!empId) issues.push('缺少工号');
    if (!empId && !empName) issues.push('缺少姓名');

    const rawStatus = getVal(row, colMap, 'status');
    const status = parseStatus(rawStatus);
    if (status === null) issues.push(`考勤状态无法识别：${rawStatus}`);

    const rawHours = getVal(row, colMap, 'hours');
    const parsedHours = parseNumber(rawHours);
    if (parsedHours.error) issues.push(`出勤工时${parsedHours.error}${rawHours !== '' ? `：${rawHours}` : ''}`);
    const rawReport = getVal(row, colMap, 'report');
    const parsedReport = parseNumber(rawReport);
    if (parsedReport.error) issues.push(`报工工时${parsedReport.error}${rawReport !== '' ? `：${rawReport}` : ''}`);

    if (issues.length || !date || !empId) {
      badRows.push({
        key: `bad-${r}`,
        date: date || String(rawDate || ''),
        empId: empId || '—',
        empName: empName || '—',
        workerGroup: classifyGroup(getVal(row, colMap, 'group'), ctx.existingGroups[empId] || ctx.defaultGroup),
        statusLabel: status ? (STATUS_TEXT[status] || status) : '—',
        hours: parsedHours.value ?? 0,
        report: parsedReport.value ?? 0,
        remark: String(getVal(row, colMap, 'remark') ?? '').trim(),
        valid: false,
        issue: issues.join('；'),
        anomaly: '',
      });
      continue;
    }

    const workerGroup = classifyGroup(getVal(row, colMap, 'group'), ctx.existingGroups[empId] || ctx.defaultGroup);
    const key = `${empId}|${date}`;
    let agg = aggs.get(key);
    if (!agg) {
      agg = {
        key, date, empId, empName,
        workerGroup,
        hasStatus: false, hasHours: false, hasReport: false, hasRemark: false,
        orders: [], issues: [], rawCount: 0,
      };
      aggs.set(key, agg);
    }
    agg.rawCount++;
    if (!agg.empName && empName) agg.empName = empName;
    if (status && status !== undefined) { agg.hasStatus = true; agg.status = status; }
    if (parsedHours.value !== undefined) { agg.hasHours = true; agg.hours = parsedHours.value; }
    if (parsedReport.value !== undefined) {
      agg.hasReport = true;
      agg.report = Number(((agg.report || 0) + parsedReport.value).toFixed(2));
    }
    const rawRemark = getVal(row, colMap, 'remark');
    if (String(rawRemark ?? '').trim() !== '') { agg.hasRemark = true; agg.remark = String(rawRemark).trim(); }
    const orderNo = String(getVal(row, colMap, 'orderNo') ?? '').trim();
    const product = String(getVal(row, colMap, 'product') ?? '').trim();
    if (orderNo || product) {
      agg.orders.push({ no: orderNo, product, hours: parsedReport.value ?? 0 });
    }
  }

  const rows: AttendanceImportRow[] = [...badRows];
  const cells: AttendanceImportCell[] = [];
  const empSet = new Set<string>();
  const dateSet = new Set<string>();

  for (const agg of aggs.values()) {
    const existing = ctx.getExistingCell(agg.workerGroup, agg.empId, agg.date);
    const effectiveStatus = agg.hasStatus ? (agg.status || 'empty') : (existing.status || 'empty');
    const effectiveHours = agg.hasHours ? (agg.hours ?? 0) : num(existing.hours);
    const effectiveReport = agg.hasReport ? (agg.report ?? 0) : num(existing.report);
    const effectiveRemark = agg.hasRemark ? (agg.remark || '') : (existing.remark || '');
    const effectiveOrders = agg.orders.length ? agg.orders : (existing.orders || []);

    let anomaly = '';
    if (['present', 'late', 'early', 'off'].includes(effectiveStatus)) {
      const std = ctx.getStd(agg.empId);
      if (effectiveReport <= 0) anomaly = '应报未报';
      else if (effectiveReport < std) anomaly = '工时不足';
      else if (effectiveReport > std) anomaly = '超额报工';
    }

    const unknown = !ctx.existingGroups[agg.empId] && !ctx.names[agg.empId];
    let issue = '';
    if (unknown && !agg.empName) issue = '工号不在当前考勤名单且缺少姓名';

    const valid = !issue;
    rows.push({
      key: agg.key,
      date: agg.date,
      empId: agg.empId,
      empName: agg.empName || ctx.names[agg.empId] || agg.empId,
      workerGroup: agg.workerGroup,
      statusLabel: STATUS_TEXT[effectiveStatus] || effectiveStatus,
      hours: effectiveHours,
      report: effectiveReport,
      remark: effectiveRemark,
      valid,
      issue,
      anomaly,
    });
    if (valid) {
      cells.push({
        workerGroup: agg.workerGroup,
        empId: agg.empId,
        empName: agg.empName || ctx.names[agg.empId] || agg.empId,
        date: agg.date,
        status: effectiveStatus,
        hours: effectiveHours,
        report: effectiveReport,
        remark: effectiveRemark,
        orders: effectiveOrders,
        manual: false,
      });
      empSet.add(agg.empId);
      dateSet.add(agg.date);
    }
  }

  rows.sort((a, b) => (a.date === b.date ? a.empId.localeCompare(b.empId) : a.date.localeCompare(b.date)));
  const validRows = rows.filter((r) => r.valid);
  return {
    fileName: file.name,
    headers,
    rows,
    cells,
    rawRowCount,
    validCount: validRows.length,
    errorCount: rows.filter((r) => !r.valid).length,
    anomalyCount: validRows.filter((r) => !!r.anomaly).length,
    employees: empSet.size,
    dates: dateSet.size,
  };
}

export function statusText(status: string): string {
  return STATUS_TEXT[status] || status || '—';
}