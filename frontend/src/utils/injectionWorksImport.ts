import * as XLSX from 'xlsx';
import dayjs from 'dayjs';

const HEADER_MAP: Record<string, string> = {
  '工作日期': 'workDate',
  '日期': 'workDate',
  '员工': 'employeeName',
  '员工姓名': 'employeeName',
  '操作人员': 'operator',
  '操作人': 'operator',
  '设备机台号': 'machine',
  '机台号': 'machine',
  '机台编码': 'machineCode',
  '生产车间': 'workshop',
  '班次': 'shift',
  '生产线': 'productionLine',
  '操作方式': 'operationMethod',
  '机台类型': 'machineType',
  '产品名称': 'productName',
  '名称规格': 'specification',
  '规格': 'specification',
  '物料编码': 'materialCode',
  '生产数量': 'productionQty',
  '合格数量': 'qualifiedQty',
  '生产数量（合格）': 'qualifiedQty',
  '生产数量(合格)': 'qualifiedQty',
  '次品数量': 'defectQty',
  '次品描述': 'defectDesc',
  '产品编码开始': 'productCodeStart',
  '产品编码结束': 'productCodeEnd',
  '总机时': 'machineHours',
  '总机时(h)': 'machineHours',
  '总机时（h）': 'machineHours',
  '生产工时': 'machineHours',
  '生产工时(h)': 'machineHours',
  '生产工时（h）': 'machineHours',
  '本物料型腔数': 'cavityCount',
  '本物料型腔堵孔数': 'cavityBlockedCount',
  '模具型物料种类数量': 'moldMaterialTypes',
  '模具型堵孔几种产品': 'moldBlockedProducts',
  '备注': 'remark',
  '事项说明': 'itemDesc',
  '事项描述': 'itemDesc',
  '工作事项': 'itemDesc',
  '是否使用机械臂': 'robotArm',
  '异常情况': 'abnormality',
  '异常时间起': 'abnormalStart',
  '异常时间止': 'abnormalEnd',
  '出模总次数': 'totalMoldShots',
  '工单码': 'workOrderCode',
  '工单号': 'workOrderCode',
  '状态': 'status',
  // 英文表头兼容（后端/集成表字段名）
  'work_date': 'workDate',
  'date': 'workDate',
  'shift': 'shift',
  'operator_name': 'operator',
  'operator': 'operator',
  'employee_name': 'employeeName',
  'machine_no': 'machine',
  'machine': 'machine',
  'product_name': 'productName',
  'material_code': 'materialCode',
  'qualified_qty': 'qualifiedQty',
  'work_hours': 'machineHours',
  'operation_mode': 'operationMethod',
  'spec_name': 'specification',
  'status': 'status',
  'item_desc': 'itemDesc',
};

// 单次最多解析 10000 行，避免带有大量空白格式行的 Excel 在浏览器里卡死
const MAX_PARSE_ROWS = 10000;

export interface InjectionWorksParseResult {
  rows: any[];
  /** 有内容但缺少有效“工作日期”而被跳过的行数 */
  skipped: number;
}

const pad = (n: number) => String(n).padStart(2, '0');

/** 统一表头写法：去 BOM / 空白，全角括号转半角，英文转小写 */
const norm = (v: any) => String(v ?? '')
  .replace(/^\uFEFF/, '')
  .replace(/\s+/g, '')
  .replace(/（/g, '(')
  .replace(/）/g, ')')
  .toLowerCase()
  .trim();

function formatDateParts(y: number, m: number, d: number): string | null {
  if (!y || !m || !d) return null;
  const dt = dayjs(`${y}-${pad(m)}-${pad(d)}`);
  if (!dt.isValid()) return null;
  return `${y}-${pad(m)}-${pad(d)}`;
}

function parseDate(raw: any): string {
  if (raw === null || raw === undefined || raw === '') return '';
  if (raw instanceof Date && !Number.isNaN(raw.getTime())) {
    return formatDateParts(raw.getFullYear(), raw.getMonth() + 1, raw.getDate()) || '';
  }
  if (typeof raw === 'number' && raw > 59 && raw < 60000) {
    try {
      const p = XLSX.SSF.parse_date_code(raw);
      if (p) return formatDateParts(p.y, p.m, p.d) || '';
    } catch { /* ignore */ }
  }
  let s = String(raw).trim();
  if (!s) return '';
  s = s.replace(/年|月/g, '-').replace(/日/g, '').replace(/[./]/g, '-').replace(/\s+/g, ' ');
  const datePart = s.split(' ')[0];
  const m = datePart.match(/^(\d{4})-(\d{1,2})-(\d{1,2})$/);
  if (m) return formatDateParts(Number(m[1]), Number(m[2]), Number(m[3])) || '';
  const compact = datePart.match(/^(\d{4})(\d{2})(\d{2})$/);
  if (compact) return formatDateParts(Number(compact[1]), Number(compact[2]), Number(compact[3])) || '';
  const dt = dayjs(datePart);
  if (dt.isValid() && /^\d{4}[-/]/.test(datePart)) return dt.format('YYYY-MM-DD');
  return '';
}

function parseDateTime(raw: any): any {
  if (raw === null || raw === undefined || raw === '') return '';
  if (raw instanceof Date && !Number.isNaN(raw.getTime())) {
    return dayjs(raw).format('YYYY-MM-DD HH:mm:ss');
  }
  if (typeof raw === 'number' && raw > 59 && raw < 60000) {
    try {
      const p = XLSX.SSF.parse_date_code(raw);
      if (p) {
        const d = formatDateParts(p.y, p.m, p.d);
        if (d) return `${d} ${pad(p.H || 0)}:${pad(p.M || 0)}:${pad(Math.floor(p.S || 0))}`;
      }
    } catch { /* ignore */ }
  }
  return String(raw).trim();
}

function parseNum(raw: any): any {
  if (raw === null || raw === undefined || raw === '') return '';
  const s = String(raw).replace(/,/g, '').replace(/小时|h|H/g, '').trim();
  if (!s || !/^-?\d+(\.\d+)?$/.test(s)) return '';
  return Number(s);
}

function normalizeStatus(raw: any): string {
  const s = String(raw ?? '').trim();
  if (!s) return '已提交';
  const low = s.toLowerCase();
  if (low === 'draft' || low.includes('草稿') || low === '0') return '草稿';
  return '已提交';
}

export async function parseInjectionWorksExcel(file: File): Promise<InjectionWorksParseResult> {
  let wb: XLSX.WorkBook;
  if (/\.csv$/i.test(file.name)) {
    const text = await file.text();
    wb = XLSX.read(text, { type: 'string', dense: true });
  } else {
    const buf = await file.arrayBuffer();
    // sheetRows 限制解析行数：即使工作表尾带百万行格式行，也不会把整张表读进内存
    wb = XLSX.read(buf, {
      type: 'array',
      cellDates: true,
      dense: true,
      sheetRows: MAX_PARSE_ROWS + 5,
    });
  }
  const ws = wb.Sheets[wb.SheetNames[0]] as any;
  if (!ws) return { rows: [], skipped: 0 };

  // 再限制一次读取范围，防止 !ref 因整列格式被撑到 1048576 行
  let readOpts: any = { header: 1, defval: '', raw: true, blankrows: false };
  if (ws['!ref']) {
    const range = XLSX.utils.decode_range(ws['!ref']);
    readOpts = {
      ...readOpts,
      range: {
        s: { r: range.s.r, c: range.s.c },
        e: { r: Math.min(range.e.r, range.s.r + MAX_PARSE_ROWS + 4), c: range.e.c },
      },
    };
  }
  const aoa = XLSX.utils.sheet_to_json<any[]>(ws, readOpts);
  if (!aoa.length) return { rows: [], skipped: 0 };

  const headerIdx = aoa.findIndex((r) => Array.isArray(r)
    && r.some((c) => ['工作日期', '日期', 'work_date', 'date'].includes(norm(c))));
  if (headerIdx < 0) {
    throw new Error('未找到有效表头，请使用包含“工作日期、班次、操作人、产品名称、生产数量（合格）、生产工时、备注”的 Excel 格式（至少包含“工作日期”列）');
  }
  const headers = (aoa[headerIdx] || []).map(norm);
  const keys = headers.map((h) => HEADER_MAP[h] || '');
  if (!keys.includes('workDate')) throw new Error('未找到“工作日期”列');

  const rows: any[] = [];
  let skipped = 0;
  for (let i = headerIdx + 1; i < aoa.length; i++) {
    const vals = aoa[i] || [];
    if (!vals.some((v) => String(v ?? '').trim() !== '')) continue;
    const obj: Record<string, any> = {};
    keys.forEach((k, j) => { if (k) obj[k] = vals[j]; });
    const workDate = parseDate(obj.workDate);
    if (!workDate) {
      skipped++;
      continue;
    }
    const record: Record<string, any> = {
      workDate,
      employeeName: String(obj.employeeName ?? '').trim(),
      operator: String(obj.operator ?? '').trim(),
      machine: String(obj.machine ?? '').trim(),
      machineCode: String(obj.machineCode ?? '').trim(),
      workshop: String(obj.workshop ?? '').trim(),
      shift: String(obj.shift ?? '').trim(),
      productionLine: String(obj.productionLine ?? '').trim(),
      operationMethod: String(obj.operationMethod ?? '').trim(),
      machineType: String(obj.machineType ?? '').trim(),
      productName: String(obj.productName ?? '').trim(),
      specification: String(obj.specification ?? '').trim(),
      materialCode: String(obj.materialCode ?? '').trim(),
      productionQty: parseNum(obj.productionQty),
      qualifiedQty: parseNum(obj.qualifiedQty),
      defectQty: parseNum(obj.defectQty),
      defectDesc: String(obj.defectDesc ?? '').trim(),
      productCodeStart: String(obj.productCodeStart ?? '').trim(),
      productCodeEnd: String(obj.productCodeEnd ?? '').trim(),
      machineHours: parseNum(obj.machineHours),
      cavityCount: parseNum(obj.cavityCount),
      cavityBlockedCount: parseNum(obj.cavityBlockedCount),
      moldMaterialTypes: parseNum(obj.moldMaterialTypes),
      moldBlockedProducts: parseNum(obj.moldBlockedProducts),
      remark: String(obj.remark ?? '').trim(),
      itemDesc: String(obj.itemDesc ?? '').trim(),
      robotArm: String(obj.robotArm ?? '').trim(),
      abnormality: String(obj.abnormality ?? '').trim(),
      abnormalStart: parseDateTime(obj.abnormalStart),
      abnormalEnd: parseDateTime(obj.abnormalEnd),
      totalMoldShots: parseNum(obj.totalMoldShots),
      workOrderCode: String(obj.workOrderCode ?? '').trim(),
      status: normalizeStatus(obj.status),
    };
    rows.push(record);
    if (rows.length > MAX_PARSE_ROWS) {
      throw new Error(`表格数据超过 ${MAX_PARSE_ROWS} 行，请拆分为多个文件后分批导入`);
    }
  }
  return { rows, skipped };
}