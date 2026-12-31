export type Role = 'SUPERVISOR' | 'STAT' | 'ADMIN' | 'MANAGER' | 'EMPLOYEE' | 'SALES';

export interface User {
  id: number;
  username: string;
  identityKey?: string;
  displayName: string;
  role: Role;
  department?: string;
  avatar?: string;
  authMode?: string;
}

export interface LoginResult {
  token: string;
  expiresIn: number;
  user: User;
  authMode?: string;
}

export interface PlanItem {
  id?: number;
  planId?: number;
  rowId: string;
  woId?: string;
  woNo: string;
  hubPgNo?: string;
  machine: string;
  machineState: string;
  name: string;
  material: string;
  finishedState?: string;
  spec?: string;
  qty: number;
  reqQty: number;
  planDate?: string;
  startDate?: string;
  releaseDate?: string;
  sales?: string;
  customer?: string;
  mold?: string;
  process?: string;
  remark?: string;
  planStatus?: string;
  sortOrder?: number;
}

export interface ProductionPlan {
  id?: number;
  planNo?: string;
  date: string;
  planDate?: string;
  status: string;
  publishedAt?: string;
  createdBy?: string;
  items: PlanItem[];
}

export interface PlanWo {
  id?: number;
  planWoNo: string;
  hubPgNo?: string;
  name: string;
  material: string;
  finished: string;
  spec: string;
  qty: number;
  startDate?: string;
  releaseDate?: string;
  sales?: string;
  customer?: string;
  mold?: string;
  workshop?: string;
  process?: string;
  remark?: string;
  cavities?: number;
  planRemark?: string;
}

export interface WorkOrder {
  id?: number;
  orderNo: string;
  customer?: string;
  mold?: string;
  material?: string;
  feedMaterial?: string;
  correspondingProduct?: string;
  customerPartSpec?: string;
  cycleSeconds?: number;
  dailyOutput?: number;
  gateTotalWeight?: number;
  productNetWeight?: number;
  gateUnitWeight?: number;
  hubPgNo?: string;
  hubPpbomNo?: string;
  hubWmsPgdNo?: string;
  startTimeText?: string;
  finishTimeText?: string;
  name: string;
  model?: string;
  orderDate?: string;
  reqQty: number;
  startDate?: string;
  actualStartDate?: string;
  finishDate?: string;
  doneQty: number;
  status: string;
  sales?: string;
  process?: string;
  workshop?: string;
  cavities?: number;
  remark?: string;
  planRemark?: string;
  systemRemark?: string;
}

export interface ReportRow {
  id: string;
  machine: string;
  state: string;
  operator: string;
  material: string;
  product: string;
  /** 产品规格：取派工单上的产品规格 */
  spec?: string;
  orderDate: string;
  orderQty: number;
  orderDates?: string[];
  orders?: { key?: string; date: string; qty: number; remain?: number; woNo?: string; hubPgNo?: string; name?: string; material?: string; sortDate?: string }[];
  today: number;
  shift: string;
  /** 按班次回填明细：班次、作业者、合格数量 */
  shiftDetails?: { shift: string; operator: string; qty: number }[];
  backfilledDate?: string;
  daily: Record<string, number | null>;
  /** 产品累计数量（人工编辑后的值；为空时按日产量合计自动计算） */
  productCumQty?: number | null;
}

export interface CurrentReport {
  id?: number;
  reportDate?: string;
  date?: string;
  version: number;
  status: string;
  publishedAt?: string;
  publishedBy?: string;
  updatedAt?: string;
  rows: ReportRow[];
  dirty?: boolean;
}

export interface AttendanceCellData {
  status: string;
  hours: number;
  report: number;
  remark: string;
  orders: any[];
  manual: boolean;
}

export interface AttendanceResponse {
  month: string;
  data: Record<string, Record<string, Record<string, AttendanceCellData>>>;
  names: Record<string, string>;
  positions?: Record<string, string>;
  teams?: Record<string, string>;
  groups?: Record<string, string>;
  std: Record<string, number>;
  savedAt: string;
  feishuLastSync: string;
  importLastSync?: string;
  importLastMessage?: string;
  importFileName?: string;
}

export interface WorkLogOrder {
  hubPgNo?: string;
  woNo?: string;
  productName?: string;
  /** 计划数量（默认取派工单计划数量，可在报工记录中改量） */
  planQty?: number;
  reqQty?: number;
}

export interface WorkLogRow {
  id?: number;
  rowKey?: string;
  logDate?: string;
  machine: string;
  state: string;
  operator: string;
  woNo: string;
  hubPgNo?: string;
  productName?: string;
  orders?: WorkLogOrder[];
  started: boolean | number;
  startTime: string;
}

export interface WorkOrderOption {
  orderNo: string;
  hubPgNo?: string;
  name?: string;
  model?: string;
  orderDate?: string;
  status?: string;
  reqQty?: number;
}

export interface ArchiveItem {
  id: string;
  name?: string;
  materialName?: string;
  changes?: any[];
  [key: string]: any;
}

export interface QtyChange {
  id: number;
  planDate: string;
  rowId: string;
  woNo: string;
  productName: string;
  machine: string;
  beforeQty: number;
  deltaQty: number;
  afterQty: number;
  reason?: string;
  remark?: string;
  basisType?: string;
  basisText?: string;
  basisImg?: string;
  changedBy?: string;
  changedAt?: string;
}

export interface SyncLogResult {
  id?: number;
  syncLogId?: number;
  totalCount?: number;
  syncedAt?: string;
  syncedCount?: number;
  feishuLastSync?: string;
}