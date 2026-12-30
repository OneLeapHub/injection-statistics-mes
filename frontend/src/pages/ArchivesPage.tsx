import React, { useEffect, useRef, useState } from 'react';
import { Tabs, Input, Button, Table, Tag, Space, Drawer, Descriptions, Timeline, message, Empty, Modal, Select, Form } from 'antd';
import { SyncOutlined, ReloadOutlined, DownloadOutlined, EyeOutlined, EditOutlined, SearchOutlined } from '@ant-design/icons';
import { api } from '../api/client';
import { useAuth } from '../auth';
import type { ArchiveItem } from '../types';
import { exportExcel, fmtDateTime } from '../utils/format';
import { archiveDetailRows, isInjectionFeishuPerson } from '../utils/archive';

interface SegConfig {
  key: string;
  label: string;
  nameField: string;
  searchPlaceholder?: string;
  columns: { title: string; dataIndex: string; width?: number; align?: 'left' | 'right' | 'center'; ellipsis?: boolean; render?: (v: any, record?: any) => React.ReactNode }[];
}

const statusRender = (v: any) => {
  const s = String(v || '—');
  const color = s === '在岗' || s === '启用' || s === '正常' ? 'green' : s.includes('停') || s.includes('离') ? 'red' : 'default';
  return <Tag color={color}>{s}</Tag>;
};

const MOLD_TAG: React.CSSProperties = {
  display: 'inline-block', maxWidth: '100%', padding: '1px 6px', borderRadius: 4,
  background: '#fff7e6', border: '1px solid #ffd591', color: '#b45309',
  fontWeight: 700, lineHeight: 1.55, fontSize: 12, whiteSpace: 'nowrap',
  overflow: 'hidden', textOverflow: 'ellipsis',
};
const renderMoldCell = (v?: string) => {
  if (!v) return '—';
  const parts = String(v).split(/[，,；;、/\n]+/).map((s) => s.trim()).filter(Boolean);
  if (!parts.length) return '—';
  if (parts.length === 1) return <span style={{ ...MOLD_TAG, whiteSpace: 'normal', wordBreak: 'break-all' }}>{parts[0]}</span>;
  return (
    <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4, maxWidth: '100%' }}>
      {parts.map((p, i) => <span key={`${p}-${i}`} title={p} style={MOLD_TAG}>{p}</span>)}
    </div>
  );
};

const SEGMENTS: SegConfig[] = [
  {
    key: 'person', label: '人员档案', nameField: 'name',
    searchPlaceholder: '搜索姓名 / 工号 / 岗位 / 车间',
    columns: [
      {
        title: '工号', dataIndex: 'employeeNo', width: 150, ellipsis: true,
        render: (v: any, r: any) => {
          const text = r?.employeeNo || r?.userId || v;
          return <span title={String(text || '')} style={{ display: 'block', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{text || '—'}</span>;
        },
      },
      { title: '姓名', dataIndex: 'name', width: 96, ellipsis: true },
      { title: '岗位', dataIndex: 'position', width: 120, ellipsis: true },
      { title: '车间', dataIndex: 'workshop', width: 100, ellipsis: true },
      { title: '班制', dataIndex: 'team', width: 90, ellipsis: true },
      { title: '班次', dataIndex: 'shift', width: 90, ellipsis: true },
      { title: '休息制度', dataIndex: 'rest', width: 120, ellipsis: true },
      { title: '状态', dataIndex: 'status', width: 80, render: statusRender },
      { title: '更新时间', dataIndex: 'updatedAt', width: 140, render: (v) => fmtDateTime(v) },
    ],
  },
  {
    key: 'product', label: '物料档案', nameField: 'name',
    searchPlaceholder: '搜索物料编码 / 名称 / 规格 / 模具编号',
    columns: [
      { title: '物料编码', dataIndex: 'id', width: 180, render: (v: any) => <span style={{ whiteSpace: 'nowrap' }}>{v || '—'}</span> },
      { title: '物料名称', dataIndex: 'name', width: 180, ellipsis: true },
      { title: '规格', dataIndex: 'spec', width: 180, ellipsis: true },
      { title: '模具编号', dataIndex: 'mold', width: 240, render: (v: string) => renderMoldCell(v) },
      { title: '车间', dataIndex: 'workshop', width: 110, ellipsis: true },
      { title: '状态', dataIndex: 'status', width: 80, render: statusRender },
      { title: '更新时间', dataIndex: 'updatedAt', width: 140, render: (v) => fmtDateTime(v) },
    ],
  },
  {
    key: 'equipment', label: '设备档案', nameField: 'name',
    searchPlaceholder: '搜索机号 / 机台克重 / 注塑机厂家 / 状态',
    columns: [
      { title: '机号', dataIndex: 'id', width: 100 },
      { title: '机台克重', dataIndex: 'weight', width: 130, render: (v: any) => v ? `${v}` : '—' },
      { title: '注塑机厂家', dataIndex: 'manufacturer', width: 180, render: (v: any) => v || '—' },
      { title: '状态', dataIndex: 'status', width: 84, render: statusRender },
      { title: '更新时间', dataIndex: 'updatedAt', width: 140, render: (v) => fmtDateTime(v) },
    ],
  },
];

export default function ArchivesPage() {
  const { hasRole, role } = useAuth();
  const canSync = hasRole('SUPERVISOR', 'ADMIN');
  const canEdit = role === 'ADMIN';
  const [seg, setSeg] = useState('person');
  const [keyword, setKeyword] = useState('');
  const searchTimer = useRef<number | null>(null);
  const [rows, setRows] = useState<ArchiveItem[]>([]);
  const [loading, setLoading] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const [detail, setDetail] = useState<ArchiveItem | null>(null);
  const [pageSize, setPageSize] = useState(20);
  const [filterWorkshop, setFilterWorkshop] = useState<string | undefined>(undefined);
  const [filterStatus, setFilterStatus] = useState<string | undefined>(undefined);
  const [editing, setEditing] = useState<ArchiveItem | null>(null);
  const [saving, setSaving] = useState(false);
  const [form] = Form.useForm();

  useEffect(() => {
    if (!editing) return;
    form.setFieldsValue({
      name: editing.name || '',
      employeeNo: editing.employeeNo || '',
      position: editing.position || '',
      workshop: editing.workshop || '',
      team: editing.team || '',
      shift: editing.shift || '',
      rest: editing.rest || '',
      status: editing.status || '在岗',
      email: editing.email || '',
    });
  }, [editing]);

  const submitEdit = async () => {
    if (!editing) return;
    try {
      const values = await form.validateFields();
      setSaving(true);
      const bizId = editing.bizId || editing.id;
      await api.put(`/archives/${encodeURIComponent(String(bizId))}`, { seg: 'person', ...values });
      message.success('人员档案已更新');
      setEditing(null);
      await load('person', keyword);
      if (detail && (detail.bizId || detail.id) === bizId) {
        setDetail({ ...detail, ...values });
      }
    } catch (e: any) {
      if (e?.errorFields) return;
      message.error(e?.message || '档案更新失败');
    } finally {
      setSaving(false);
    }
  };

  const config = SEGMENTS.find((s) => s.key === seg) || SEGMENTS[0];

  const workshopOptions = Array.from(new Set(
    rows.map((r) => String(r.workshop || '').trim()).filter(Boolean),
  )).sort();
  const statusOptions = Array.from(new Set(
    rows.map((r) => String(r.status || '').trim()).filter(Boolean),
  )).sort();
  const displayRows = rows.filter((r) => {
    if (filterWorkshop && String(r.workshop || '') !== filterWorkshop) return false;
    if (filterStatus && String(r.status || '') !== filterStatus) return false;
    return true;
  });

  const load = async (s = seg, kw = keyword) => {
    setLoading(true);
    try {
      const data = await api.get<ArchiveItem[]>('/archives', { params: { seg: s, keyword: kw || undefined } });
      const list = data || [];
      setRows(s === 'person' ? list.filter(isInjectionFeishuPerson) : list);
    } catch {
      setRows([]);
      message.error('档案加载失败');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => { load(seg, keyword); }, [seg]);

  const doSync = () => {
    const tip = seg === 'person'
      ? '同步后将只保留注塑一部、注塑二部的飞书通讯录账号，演示人员、平台账号和其他部门档案会被清理。是否继续？'
      : seg === 'product'
        ? '将从金蝶工单重新汇总物料档案，旧的演示或失效物料档案会被清理。是否继续？'
        : `将重新从飞书/金蝶同步${config.label}，已有记录会按来源更新。是否继续？`;
    Modal.confirm({
      title: `确认同步${config.label}？`,
      content: tip,
      okText: '开始同步',
      cancelText: '取消',
      onOk: async () => {
        setSyncing(true);
        try {
          const res = await api.post<any>('/archives/sync', undefined, { params: { type: seg } });
          message.success(res?.message || '档案同步完成', 5);
          setFilterWorkshop(undefined);
          setFilterStatus(undefined);
          await load(seg, keyword);
        } finally {
          setSyncing(false);
        }
      },
    });
  };

  const doExport = () => {
    if (!displayRows.length) return message.info('暂无档案可导出');
    const cols = config.columns;
    const data = displayRows.map((r) => {
      const o: Record<string, any> = {};
      cols.forEach((c) => {
        o[c.title] = c.dataIndex === 'employeeNo'
          ? (r.employeeNo || r.userId || r.id)
          : r[c.dataIndex];
      });
      return o;
    });
    exportExcel(data, `${config.label}-${new Date().toISOString().slice(0, 10)}`, config.label);
  };

  const emptyDescription = rows.length > 0
    ? '当前筛选条件下暂无档案'
    : seg === 'person'
      ? '暂无注塑车间人员档案，请点击「同步档案」从飞书通讯录拉取'
      : `暂无${config.label}数据`;

  return (
    <div className="page-shell">
      <div className="page-head">
        <div>
          <h1 className="page-title">基础档案</h1>
          <div className="page-sub">
            {seg === 'person'
              ? '人员档案只同步注塑车间飞书通讯录账号（注塑一部、注塑二部），可点「同步档案」立即拉取并清理非注塑人员'
              : '物料、包装、设备主数据集中查询与同步，保留字段变更记录'}
          </div>
        </div>
        <Space wrap>
          {(seg === 'person' || seg === 'product') && workshopOptions.length > 0 && (
            <Select
              allowClear
              placeholder="车间筛选"
              style={{ width: 130 }}
              value={filterWorkshop}
              onChange={(v) => setFilterWorkshop(v)}
              options={workshopOptions.map((v) => ({ label: v, value: v }))}
            />
          )}
          {statusOptions.length > 1 && (
            <Select
              allowClear
              placeholder="状态筛选"
              style={{ width: 110 }}
              value={filterStatus}
              onChange={(v) => setFilterStatus(v)}
              options={statusOptions.map((v) => ({ label: v, value: v }))}
            />
          )}
          <Input
            className="app-search"
            allowClear
            prefix={<SearchOutlined />}
            placeholder={config.searchPlaceholder || '搜索编号 / 名称 / 规格 / 状态'}
            style={{ width: 280 }}
            value={keyword}
            onChange={(e) => {
              const v = e.target.value;
              setKeyword(v);
              if (searchTimer.current) window.clearTimeout(searchTimer.current);
              searchTimer.current = window.setTimeout(() => load(seg, v), 300);
            }}
            onPressEnter={() => {
              if (searchTimer.current) window.clearTimeout(searchTimer.current);
              load(seg, keyword);
            }}
          />
          <Button icon={<ReloadOutlined />} onClick={() => load()} loading={loading}>刷新</Button>
          <Button icon={<DownloadOutlined />} onClick={doExport}>导出 Excel</Button>
          {canSync && <Button type="primary" icon={<SyncOutlined />} onClick={doSync} loading={syncing}>同步档案</Button>}
        </Space>
      </div>

      <div className="panel">
        <Tabs
          activeKey={seg}
          onChange={(k) => { setSeg(k); setKeyword(''); setFilterWorkshop(undefined); setFilterStatus(undefined); }}
          items={SEGMENTS.map((s) => ({ key: s.key, label: s.label }))}
        />
        <Table<ArchiveItem>
          rowKey={(r) => `${seg}-${r.bizId || r.id}`}
          size="small"
          loading={loading}
          dataSource={displayRows}
          pagination={{
            pageSize,
            size: 'small',
            showSizeChanger: true,
            pageSizeOptions: [12, 20, 50, 100],
            showTotal: (total) => `共 ${total} 条`,
            onChange: (_page, size) => setPageSize(size),
          }}
          locale={{
            emptyText: (
              <Empty description={emptyDescription}>
                {canSync && rows.length === 0 && seg === 'person' && (
                  <Button type="primary" size="small" loading={syncing} onClick={doSync}>同步档案</Button>
                )}
                {rows.length > 0 && (
                  <Button size="small" onClick={() => { setFilterWorkshop(undefined); setFilterStatus(undefined); }}>清空筛选</Button>
                )}
              </Empty>
            ),
          }}
          scroll={{ x: 1180 }}
          columns={[
            ...config.columns,
            {
              title: '操作', width: canEdit && seg === 'person' ? 146 : 86, fixed: 'right',
              render: (_: any, r: ArchiveItem) => (
                <Space size={0}>
                  <Button size="small" type="link" icon={<EyeOutlined />} onClick={() => setDetail(r)}>详情</Button>
                  {canEdit && seg === 'person' && (
                    <Button size="small" type="link" icon={<EditOutlined />} onClick={() => setEditing(r)}>编辑</Button>
                  )}
                </Space>
              ),
            },
          ]}
        />
      </div>

      <Modal
        title={`编辑人员档案 · ${editing?.name || ''}`}
        open={!!editing}
        onCancel={() => setEditing(null)}
        onOk={submitEdit}
        okText="保存"
        cancelText="取消"
        confirmLoading={saving}
        forceRender
        width={560}
      >
        <Form form={form} layout="vertical" style={{ marginTop: 12 }}>
          <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '0 16px' }}>
            <Form.Item name="name" label="姓名" rules={[{ required: true, message: '请输入姓名' }]}>
              <Input placeholder="请输入姓名" />
            </Form.Item>
            <Form.Item name="employeeNo" label="工号">
              <Input placeholder="请输入工号" />
            </Form.Item>
            <Form.Item name="position" label="岗位">
              <Input placeholder="请输入岗位" />
            </Form.Item>
            <Form.Item name="workshop" label="车间">
              <Input placeholder="请输入车间" />
            </Form.Item>
            <Form.Item name="team" label="班制">
              <Input placeholder="请输入班制" />
            </Form.Item>
            <Form.Item name="shift" label="班次">
              <Input placeholder="请输入班次" />
            </Form.Item>
            <Form.Item name="rest" label="休息制度">
              <Input placeholder="请输入休息制度" />
            </Form.Item>
            <Form.Item name="status" label="状态">
              <Select
                options={Array.from(new Set(['在岗', '离职', '停用', editing?.status].filter(Boolean) as string[]))
                  .map((v) => ({ label: v, value: v }))}
              />
            </Form.Item>
            <Form.Item name="email" label="邮箱" style={{ gridColumn: '1 / -1' }}>
              <Input placeholder="请输入邮箱" />
            </Form.Item>
          </div>
        </Form>
      </Modal>

      <Drawer
        title={`${config.label}详情 · ${detail?.[config.nameField] || detail?.id || ''}`}
        open={!!detail}
        onClose={() => setDetail(null)}
        width={620}
      >
        {detail && (
          <>
            <Descriptions bordered size="small" column={2} styles={{ label: { width: 104 } }}>
              {archiveDetailRows(seg, detail).map((row) => (
                <Descriptions.Item key={row.key} label={row.label}>
                  {row.value || '—'}
                </Descriptions.Item>
              ))}
            </Descriptions>
            <div style={{ marginTop: 18, fontWeight: 700, color: '#14394f' }}>变更记录</div>
            <div style={{ marginTop: 12 }}>
              {(detail.changes || []).length ? (
                <Timeline
                  items={(detail.changes || []).map((c: any, i: number) => ({
                    key: i,
                    color: i === 0 ? 'blue' : 'gray',
                    children: (
                      <div>
                        <div style={{ fontWeight: 600 }}>{c.field}：{c.before} → {c.after}</div>
                        <div style={{ color: '#7a8d9a', fontSize: 12 }}>{c.at} · {c.by}</div>
                      </div>
                    ),
                  }))}
                />
              ) : (
                <Empty description="暂无变更记录" image={Empty.PRESENTED_IMAGE_SIMPLE} />
              )}
            </div>
          </>
        )}
      </Drawer>
    </div>
  );
}