import React, { useEffect, useRef, useState } from 'react';
import {
  Button, DatePicker, Descriptions, Drawer, Empty, Image as AntImage, Input, Modal, Popconfirm,
  Select, Space, Table, Tag, message,
} from 'antd';
import {
  DeleteOutlined, DownloadOutlined, EyeOutlined, ReloadOutlined, SearchOutlined, ImportOutlined, CloudDownloadOutlined,
} from '@ant-design/icons';
import type { Dayjs } from 'dayjs';
import dayjs from 'dayjs';
import { api } from '../api/client';
import { useAuth } from '../auth';
import { exportExcel, fmtDateTime } from '../utils/format';
import { parseInjectionWorksExcel } from '../utils/injectionWorksImport';
import { useAutoRefresh } from '../utils/useAutoRefresh';

interface EmpWorkRow {
  id: number;
  workDate: string;
  employeeUsername?: string;
  employeeName?: string;
  operator?: string;
  machine?: string;
  machineCode?: string;
  productionLine?: string;
  workshop?: string;
  operationMethod?: string;
  machineType?: string;
  productName?: string;
  specification?: string;
  productionQty?: number;
  qualifiedQty?: number;
  defectQty?: number;
  defectDesc?: string;
  productCodeStart?: string;
  productCodeEnd?: string;
  shift?: string;
  machineHours?: number;
  cavityCount?: number;
  cavityBlockedCount?: number;
  moldMaterialTypes?: number;
  moldBlockedProducts?: number;
  remark?: string;
  itemDesc?: string;
  robotArm?: string;
  abnormality?: string;
  abnormalStart?: string;
  abnormalEnd?: string;
  totalMoldShots?: number;
  workOrderCode?: string;
  materialCode?: string;
  hasPhoto?: boolean;
  hasTagPhoto?: boolean;
  hasLabelPhoto?: boolean;
  materialPhoto?: string;
  materialTagPhoto?: string;
  labelPhoto?: string;
  status?: string;
  submittedAt?: string;
  createdAt?: string;
  updatedAt?: string;
}

interface Query {
  range: [Dayjs, Dayjs] | null;
  status: string;
  machine: string;
  shift: string;
  keyword: string;
}

const EMPTY_QUERY: Query = { range: null, status: '', machine: '', shift: '', keyword: '' };

export default function InjectionWorksPage() {
  const { hasRole } = useAuth();
  const canManage = hasRole('ADMIN', 'MANAGER');
  const canImport = hasRole('ADMIN', 'MANAGER', 'STAT');
  const title = canManage ? '注塑报工管理' : '注塑车间工作明细';
  const [rows, setRows] = useState<EmpWorkRow[]>([]);
  const [loading, setLoading] = useState(false);
  const [query, setQuery] = useState<Query>(EMPTY_QUERY);
  const queryRef = useRef(query);
  queryRef.current = query;
  const searchTimer = useRef<number | null>(null);
  const [detailOpen, setDetailOpen] = useState(false);
  const [detailLoading, setDetailLoading] = useState(false);
  const [detail, setDetail] = useState<EmpWorkRow | null>(null);
  const [importing, setImporting] = useState(false);
  const [feishuImporting, setFeishuImporting] = useState(false);
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);
  const [batchDeleting, setBatchDeleting] = useState(false);
  const importInputRef = useRef<HTMLInputElement | null>(null);

  const buildParams = (q: Query) => ({
    dateFrom: q.range?.[0] ? q.range[0].format('YYYY-MM-DD') : undefined,
    dateTo: q.range?.[1] ? q.range[1].format('YYYY-MM-DD') : undefined,
    status: q.status || undefined,
    machine: q.machine.trim() || undefined,
    shift: q.shift || undefined,
    keyword: q.keyword.trim() || undefined,
  });

  const load = async (q = query, silent = false) => {
    if (!silent) setLoading(true);
    try {
      const data = await api.get<EmpWorkRow[]>('/employee-reports/manage', { params: buildParams(q) });
      setRows(data || []);
      setSelectedRowKeys([]);
    } finally {
      if (!silent) setLoading(false);
    }
  };

  useEffect(() => {
    load(EMPTY_QUERY);
  }, []);
  useAutoRefresh(() => load(queryRef.current, true),
    !loading && !importing && !feishuImporting && !batchDeleting && !detailOpen, 12000);

  const patchQuery = (patch: Partial<Query>) => {
    const next = { ...queryRef.current, ...patch };
    queryRef.current = next;
    setQuery(next);
    return next;
  };

  const reset = () => {
    setQuery(EMPTY_QUERY);
    load(EMPTY_QUERY);
  };

  const openDetail = async (row: EmpWorkRow) => {
    setDetailOpen(true);
    setDetailLoading(true);
    setDetail(row);
    try {
      const full = await api.get<EmpWorkRow>(`/employee-reports/manage/${row.id}`);
      setDetail(full || row);
    } finally {
      setDetailLoading(false);
    }
  };

  const remove = async (row: EmpWorkRow) => {
    await api.delete(`/employee-reports/manage/${row.id}`);
    message.success('注塑报工记录已删除');
    await load();
  };

  const batchRemove = async () => {
    if (!selectedRowKeys.length) return;
    setBatchDeleting(true);
    try {
      const res = await api.post<any>('/employee-reports/manage/batch-delete', { ids: selectedRowKeys });
      message.success(res?.message || `已删除 ${selectedRowKeys.length} 条注塑报工记录`);
      await load();
    } catch (e: any) {
      message.error(e?.message || '批量删除失败');
    } finally {
      setBatchDeleting(false);
    }
  };

  const doImport = async (file: File) => {
    if (!/\.(xlsx|xls|csv)$/i.test(file.name)) {
      message.warning('请选择 .xlsx / .xls / .csv 格式的 Excel 文件');
      return;
    }
    if (file.size > 20 * 1024 * 1024) {
      message.warning(`文件较大（${(file.size / 1024 / 1024).toFixed(1)}MB），请拆分成多个小于 20MB 的文件后导入`, 6);
      return;
    }
    const IMPORT_KEY = 'injection-works-import';
    const CHUNK_SIZE = 200;
    let imported = 0;
    let skipped = 0;
    let interrupted = '';
    const errors: string[] = [];
    let synced = false;
    const syncWarnings = new Set<string>();
    setImporting(true);
    try {
      const parsed = await parseInjectionWorksExcel(file);
      skipped += parsed.skipped || 0;
      if (!parsed.rows.length) {
        const tip = parsed.skipped ? `（有 ${parsed.skipped} 行缺少有效“工作日期”，已跳过）` : '';
        message.warning(`没有读取到可导入的数据，请检查表头是否包含“工作日期”${tip}`, 6);
        return;
      }
      for (let offset = 0; offset < parsed.rows.length; offset += CHUNK_SIZE) {
        const batch = parsed.rows.slice(offset, offset + CHUNK_SIZE);
        const done = Math.min(offset + batch.length, parsed.rows.length);
        message.loading({
          content: `正在导入 ${done}/${parsed.rows.length} 条，请稍候…`,
          key: IMPORT_KEY,
          duration: 0,
        });
        const res = await api.post<any>(
          '/employee-reports/manage/import',
          { rows: batch, rowOffset: offset },
          { timeout: 120000 },
        );
        imported += Number(res?.imported ?? batch.length);
        skipped += Number(res?.skipped ?? 0);
        if (Array.isArray(res?.errors) && res.errors.length) errors.push(...res.errors);
        if (res?.sync) {
          synced = true;
          const att = res.sync.attendance;
          const rep = res.sync.report;
          if (att && Number(att.unmatched) > 0) {
            syncWarnings.add(`以下操作人未匹配人员档案（未写入考勤）：${(att.unmatchedNames || []).join('、')}`);
          }
          if (rep && Number(rep.unmatched) > 0) {
            syncWarnings.add(`生产报表有 ${rep.unmatched} 条报工未匹配到“机台+产品”行，未回填`);
          }
        }
        if (res?.syncError) syncWarnings.add(res.syncError);
      }
    } catch (e: any) {
      interrupted = e?.response?.data?.message || e?.message || '导入失败';
    } finally {
      message.destroy(IMPORT_KEY);
      setImporting(false);
      if (imported > 0) {
        setQuery(EMPTY_QUERY);
        await load(EMPTY_QUERY);
      } else {
        await load();
      }
    }

    if (interrupted || errors.length || skipped > 0 || syncWarnings.size > 0) {
      const lines: string[] = [];
      if (imported > 0) lines.push(`成功导入：${imported} 条${synced ? '（已同步考勤与生产报表）' : ''}`);
      if (skipped > 0) lines.push(`跳过：${skipped} 条`);
      if (syncWarnings.size > 0) {
        lines.push('', '同步提醒：');
        lines.push(...Array.from(syncWarnings));
      }
      if (interrupted) {
        lines.push(`导入中断：${interrupted}`);
        if (imported > 0) lines.push('中断前已成功的批次已保存，可在列表中查看；修复问题后可重新导入剩余数据。');
      }
      if (errors.length) {
        lines.push('', '未导入的行及原因：');
        lines.push(...errors.slice(0, 30));
        if (errors.length > 30) lines.push(`……另有 ${errors.length - 30} 条问题未列出`);
      }
      Modal.warning({
        title: imported > 0 && !interrupted ? 'Excel 导入完成' : 'Excel 导入结果',
        width: 580,
        content: (
          <div style={{ whiteSpace: 'pre-wrap', lineHeight: 1.7, maxHeight: 360, overflowY: 'auto' }}>
            {lines.join('\n')}
          </div>
        ),
        okText: '知道了',
      });
    } else {
      message.success(`导入完成：成功 ${imported} 条`, 5);
    }
  };

  const doFeishuImport = async () => {
    setFeishuImporting(true);
    try {
      const res = await api.post<any>('/employee-reports/manage/feishu-import', {});
      message.success(res?.message || '飞书注塑报工表导入完成');
      if (Array.isArray(res?.errors) && res.errors.length > 0) {
        message.warning(`部分记录未导入：${res.errors[0]}`);
      }
      await load();
    } catch (e: any) {
      message.error(e?.message || '飞书报工导入失败');
    } finally {
      setFeishuImporting(false);
    }
  };

  const doExport = () => {
    if (!rows.length) return message.info('暂无注塑车间工作明细可导出');
    exportExcel(rows.map((r) => ({
      工作日期: r.workDate,
      班次: r.shift || '',
      操作人: r.operator || '',
      机台号: r.machine || '',
      产品名称: r.productName || '',
      '生产数量（合格）': r.qualifiedQty ?? 0,
      生产工时: r.machineHours ?? 0,
      备注: r.remark || '',
      事项说明: r.itemDesc || '',
    })), `注塑车间工作明细-${dayjs().format('YYYYMMDD')}`, '注塑车间工作明细');
  };

  return (
    <div className="page-shell">
      <div className="page-head">
        <div>
          <h1 className="page-title">{title}</h1>
          <div className="page-sub">
            {canManage
              ? '集中管理员工移动端提交的注塑报工记录，可筛选、查看详情、导出和删除'
              : '查看员工移动端提交的注塑报工记录，支持按日期、机台、状态筛选和导出'}
          </div>
        </div>
        <Space wrap>
          <Select
            style={{ width: 118 }}
            placeholder="全部状态"
            allowClear
            value={query.status || undefined}
            options={[
              { label: '已提交', value: '已提交' },
              { label: '草稿', value: '草稿' },
            ]}
            onChange={(v) => {
              const next = patchQuery({ status: v || '' });
              load(next);
            }}
          />
          <Select
            style={{ width: 106 }}
            placeholder="全部班次"
            allowClear
            value={query.shift || undefined}
            options={[
              { label: '白班', value: '白班' },
              { label: '夜班', value: '夜班' },
            ]}
            onChange={(v) => {
              const next = patchQuery({ shift: v || '' });
              load(next);
            }}
          />
          <Input
            className="app-search"
            allowClear
            prefix={<SearchOutlined />}
            placeholder="搜索机台号"
            style={{ width: 150 }}
            value={query.machine}
            onChange={(e) => {
              const v = e.target.value;
              patchQuery({ machine: v });
              if (searchTimer.current) window.clearTimeout(searchTimer.current);
              searchTimer.current = window.setTimeout(() => load(queryRef.current), 300);
            }}
            onPressEnter={() => {
              if (searchTimer.current) window.clearTimeout(searchTimer.current);
              load(queryRef.current);
            }}
          />
          <DatePicker.RangePicker
            allowClear
            value={query.range}
            style={{ width: 238 }}
            onChange={(v) => {
              const next = patchQuery({ range: v && v[0] && v[1] ? [v[0], v[1]] : null });
              load(next);
            }}
          />
          <Input
            className="app-search"
            allowClear
            prefix={<SearchOutlined />}
            placeholder="搜索操作人 / 产品名称 / 备注 / 事项说明"
            style={{ width: 300 }}
            value={query.keyword}
            onChange={(e) => {
              const v = e.target.value;
              patchQuery({ keyword: v });
              if (searchTimer.current) window.clearTimeout(searchTimer.current);
              searchTimer.current = window.setTimeout(() => load(queryRef.current), 300);
            }}
            onPressEnter={() => {
              if (searchTimer.current) window.clearTimeout(searchTimer.current);
              load(queryRef.current);
            }}
          />
          <Button type="primary" icon={<SearchOutlined />} onClick={() => load()} loading={loading}>查询</Button>
          <Button onClick={reset}>重置</Button>
          <Button icon={<ReloadOutlined />} onClick={() => load()} loading={loading}>刷新</Button>
          {canImport && (
            <>
              <input
                ref={importInputRef}
                type="file"
                accept=".xlsx,.xls,.csv"
                style={{ display: 'none' }}
                onChange={(e) => {
                  const file = e.target.files?.[0];
                  e.target.value = '';
                  if (file) doImport(file);
                }}
              />
              <Button icon={<CloudDownloadOutlined />} loading={feishuImporting} onClick={doFeishuImport}>导入飞书报工</Button>
              <Button icon={<ImportOutlined />} loading={importing} onClick={() => importInputRef.current?.click()}>导入 Excel</Button>
            </>
          )}
          <Button icon={<DownloadOutlined />} onClick={doExport}>导出 Excel</Button>
          {canManage && (
            <Popconfirm
              title={`确认删除选中的 ${selectedRowKeys.length} 条注塑报工记录？`}
              disabled={!selectedRowKeys.length}
              onConfirm={batchRemove}
            >
              <Button danger icon={<DeleteOutlined />} disabled={!selectedRowKeys.length} loading={batchDeleting}>
                批量删除{selectedRowKeys.length ? `（${selectedRowKeys.length}）` : ''}
              </Button>
            </Popconfirm>
          )}
        </Space>
      </div>

      <div className="panel">
        <div className="panel-title">
          <span>注塑车间工作明细（{rows.length} 条）</span>
          <Space size={12}>
            <Tag color="green">已提交 {rows.filter((r) => r.status === '已提交').length}</Tag>
            <Tag color="orange">草稿 {rows.filter((r) => r.status === '草稿').length}</Tag>
          </Space>
        </div>
        <Table<EmpWorkRow>
          rowKey="id"
          size="small"
          loading={loading}
          dataSource={rows}
          rowSelection={canManage ? {
            selectedRowKeys,
            onChange: (keys) => setSelectedRowKeys(keys),
            preserveSelectedRowKeys: true,
          } : undefined}
          scroll={{ x: 1540 }}
          pagination={{ pageSize: 12, size: 'small', showSizeChanger: false }}
          locale={{ emptyText: <Empty description="暂无注塑车间工作明细，员工在移动端提交报工后会显示在这里" /> }}
          columns={[
            { title: '工作日期', dataIndex: 'workDate', width: 120, fixed: 'left', sorter: (a, b) => String(a.workDate || '').localeCompare(String(b.workDate || '')) },
            { title: '班次', dataIndex: 'shift', width: 90, render: (v) => v || '—' },
            { title: '操作人', dataIndex: 'operator', width: 120, render: (v) => v || '—' },
            { title: '机台号', dataIndex: 'machine', width: 110, render: (v) => v || '—' },
            { title: '产品名称', dataIndex: 'productName', width: 220, render: (v) => v ? <span style={{ whiteSpace: 'normal', wordBreak: 'break-word' }}>{v}</span> : '—' },
            { title: '生产数量（合格）', dataIndex: 'qualifiedQty', width: 150, align: 'right', render: (v) => Number(v) || 0 },
            { title: '生产工时', dataIndex: 'machineHours', width: 120, align: 'right', sorter: (a, b) => Number(a.machineHours || 0) - Number(b.machineHours || 0), render: (v) => Number(v) || 0 },
            { title: '备注', dataIndex: 'remark', width: 200, render: (v) => v ? <span style={{ whiteSpace: 'normal', wordBreak: 'break-word' }}>{v}</span> : '—' },
            { title: '事项说明', dataIndex: 'itemDesc', width: 220, render: (v) => v ? <span style={{ whiteSpace: 'normal', wordBreak: 'break-word' }}>{v}</span> : '—' },
            {
              title: '操作', width: 142, fixed: 'right',
              render: (_, r) => (
                <Space size={4}>
                  <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => openDetail(r)}>详情</Button>
                  {canManage && (
                    <Popconfirm title="确认删除这条注塑报工记录？" onConfirm={() => remove(r)}>
                      <Button type="link" size="small" danger icon={<DeleteOutlined />}>删除</Button>
                    </Popconfirm>
                  )}
                </Space>
              ),
            },
          ]}
        />
      </div>

      <Drawer
        open={detailOpen}
        onClose={() => setDetailOpen(false)}
        width={600}
        title={`注塑车间工作明细${detail?.id ? ` #${detail.id}` : ''}`}
      >
        {detail && (
          <Descriptions bordered size="small" column={1} labelStyle={{ width: 150 }}>
            <Descriptions.Item label="工作日期">{detail.workDate || '—'}</Descriptions.Item>
            <Descriptions.Item label="员工">{detail.employeeName || '—'}</Descriptions.Item>
            <Descriptions.Item label="操作人员">{detail.operator || '—'}</Descriptions.Item>
            <Descriptions.Item label="设备机台号">{detail.machine || '—'}</Descriptions.Item>
            <Descriptions.Item label="机台编码">{detail.machineCode || '—'}</Descriptions.Item>
            <Descriptions.Item label="生产车间">{detail.workshop || '—'}</Descriptions.Item>
            <Descriptions.Item label="班次">{detail.shift || '—'}</Descriptions.Item>
            <Descriptions.Item label="生产线">{detail.productionLine || '—'}</Descriptions.Item>
            <Descriptions.Item label="操作方式">{detail.operationMethod || '—'}</Descriptions.Item>
            <Descriptions.Item label="机台类型">{detail.machineType || '—'}</Descriptions.Item>
            <Descriptions.Item label="产品名称">{detail.productName || '—'}</Descriptions.Item>
            <Descriptions.Item label="名称规格">{detail.specification || '—'}</Descriptions.Item>
            <Descriptions.Item label="物料编码">{detail.materialCode || '—'}</Descriptions.Item>
            <Descriptions.Item label="生产数量">{Number(detail.productionQty) || 0}</Descriptions.Item>
            <Descriptions.Item label="生产数量（合格）">{Number(detail.qualifiedQty) || 0}</Descriptions.Item>
            <Descriptions.Item label="次品数量">{Number(detail.defectQty) || 0}</Descriptions.Item>
            <Descriptions.Item label="次品描述">{detail.defectDesc || '—'}</Descriptions.Item>
            <Descriptions.Item label="产品编码开始">{detail.productCodeStart || '—'}</Descriptions.Item>
            <Descriptions.Item label="产品编码结束">{detail.productCodeEnd || '—'}</Descriptions.Item>
            <Descriptions.Item label="总机时">{Number(detail.machineHours) || 0} 小时</Descriptions.Item>
            <Descriptions.Item label="本物料型腔数">{Number(detail.cavityCount) || 0}</Descriptions.Item>
            <Descriptions.Item label="本物料型腔堵孔数">{Number(detail.cavityBlockedCount) || 0}</Descriptions.Item>
            <Descriptions.Item label="模具型物料种类数量">{Number(detail.moldMaterialTypes) || 0}</Descriptions.Item>
            <Descriptions.Item label="模具型堵孔几种产品">{Number(detail.moldBlockedProducts) || 0}</Descriptions.Item>
            <Descriptions.Item label="是否使用机械臂">{detail.robotArm || '—'}</Descriptions.Item>
            <Descriptions.Item label="备注">{detail.remark || '—'}</Descriptions.Item>
            <Descriptions.Item label="事项说明">{detail.itemDesc || '—'}</Descriptions.Item>
            <Descriptions.Item label="异常情况">{detail.abnormality || '无'}</Descriptions.Item>
            <Descriptions.Item label="异常时间起">{fmtDateTime(detail.abnormalStart)}</Descriptions.Item>
            <Descriptions.Item label="异常时间止">{fmtDateTime(detail.abnormalEnd)}</Descriptions.Item>
            <Descriptions.Item label="出模总次数">{Number(detail.totalMoldShots) || 0}</Descriptions.Item>
            <Descriptions.Item label="工单码">{detail.workOrderCode || '—'}</Descriptions.Item>
            <Descriptions.Item label="物料标签拍照">
              {detail.materialTagPhoto
                ? <AntImage src={detail.materialTagPhoto} width={220} style={{ borderRadius: 8 }} />
                : '未上传'}
            </Descriptions.Item>
            <Descriptions.Item label="物料照片">
              {detail.materialPhoto
                ? <AntImage src={detail.materialPhoto} width={220} style={{ borderRadius: 8 }} />
                : '未上传'}
            </Descriptions.Item>
            <Descriptions.Item label="产品编码起始标贴号">
              {detail.labelPhoto
                ? <AntImage src={detail.labelPhoto} width={220} style={{ borderRadius: 8 }} />
                : '未上传'}
            </Descriptions.Item>
            <Descriptions.Item label="状态">
              <Tag color={detail.status === '已提交' ? 'green' : 'orange'}>{detail.status || '—'}</Tag>
            </Descriptions.Item>
            <Descriptions.Item label="提交时间">{fmtDateTime(detail.submittedAt)}</Descriptions.Item>
            <Descriptions.Item label="最后更新">{fmtDateTime(detail.updatedAt)}</Descriptions.Item>
          </Descriptions>
        )}
        {detailLoading && <div style={{ color: '#8a94a8', marginTop: 10 }}>正在加载详情…</div>}
      </Drawer>
    </div>
  );
}