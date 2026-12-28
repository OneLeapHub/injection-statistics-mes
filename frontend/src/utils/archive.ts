export const ARCHIVE_LABELS: Record<string, string> = {
  id: '编码',
  name: '名称',
  materialName: '包材名称',
  position: '岗位',
  workshop: '车间',
  department: '部门',
  team: '班组',
  shift: '班次',
  rest: '休息制度',
  status: '状态',
  container: '容器',
  type: '类型',
  color: '颜色',
  spec: '规格',
  loadQty: '装载量',
  unit: '单位',
  version: '版本',
  supplier: '供应商',
  model: '型号',
  weight: '克重',
  manufacturer: '注塑机厂家',
  mold: '模具编号',
  userId: '工号',
  employeeNo: '飞书工号',
  email: '邮箱',
  updatedAt: '更新时间',
};

const DETAIL_FIELDS: Record<string, string[]> = {
  person: ['userId', 'name', 'position', 'workshop', 'team', 'shift', 'rest', 'status', 'email', 'updatedAt'],
  packaging: ['id', 'materialName', 'container', 'type', 'color', 'spec', 'loadQty', 'unit', 'status', 'version'],
  product: ['id', 'name', 'spec', 'mold', 'workshop', 'status', 'updatedAt'],
  equipment: ['id', 'weight', 'manufacturer', 'status', 'updatedAt'],
};

export interface ArchiveDetailRow {
  key: string;
  label: string;
  value: string;
}

export function isInjectionFeishuPerson(r: any): boolean {
  const dept = String(r?.workshop || r?.department || '');
  const ds = String(r?.dataSource || '');
  return dept.includes('注塑') && (ds === 'FEISHU_CONTACT' || ds === 'FEISHU_HUB');
}

export function archiveDetailRows(seg: string, r: any): ArchiveDetailRow[] {
  if (!r) return [];
  const fields = DETAIL_FIELDS[seg] || [];
  const rows: ArchiveDetailRow[] = [];
  for (const key of fields) {
    let value = r[key];
    if (seg === 'person' && key === 'userId') {
      if (r.employeeNo) value = r.employeeNo;
      else if (r.userId) value = `${r.userId}（未设置工号）`;
      else value = r.id;
    }
    if (value === null || value === undefined || value === '') continue;
    rows.push({ key, label: ARCHIVE_LABELS[key] || key, value: String(value) });
  }
  // 兜底展示未在固定字段里的业务字段，但跳过技术字段
  const hidden = new Set([
    'changes', 'change', 'openId', 'unionId', 'identityKey', 'dataSource', 'bizId', 'seg',
    'syncedAt', 'createdBy', 'updatedBy', 'employeeNo', 'organization', 'meeting',
  ]);
  for (const key of Object.keys(r)) {
    if (fields.includes(key) || hidden.has(key)) continue;
    const value = r[key];
    if (value === null || value === undefined || value === '' || typeof value === 'object') continue;
    if (!ARCHIVE_LABELS[key]) continue;
    rows.push({ key, label: ARCHIVE_LABELS[key], value: String(value) });
  }
  return rows;
}