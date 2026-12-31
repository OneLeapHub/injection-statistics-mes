import React, { useEffect, useRef, useState } from 'react';
import {
  Button, Table, Tag, Space, Input, Select, Modal, Form, DatePicker, InputNumber,
  Popconfirm, message, Empty, Segmented, Tooltip, Descriptions,
} from 'antd';
import { PlusOutlined, SyncOutlined, ReloadOutlined, DownloadOutlined, PlayCircleOutlined, CheckCircleOutlined, ApiOutlined, CopyOutlined, SearchOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { useNavigate } from 'react-router-dom';
import { api } from '../api/client';
import { useAuth } from '../auth';
import type { WorkOrder } from '../types';
import { exportExcel, fmtDate, num } from '../utils/format';
import { useAutoRefresh } from '../utils/useAutoRefresh';

const STATUS_COLOR: Record<string, string | undefined> = { 待开工: 'default', 待生产: 'default', 生产中: 'blue', 已完工: 'green' };
// 模具编号高亮显示
const MOLD_HIGHLIGHT: React.CSSProperties = {
  display: 'inline-block', padding: '1px 7px', borderRadius: 4,
  background: '#fff7e6', border: '1px solid #ffd591',
  color: '#d46b08', fontWeight: 700, lineHeight: 1.55, wordBreak: 'break-all',
};
const renderMoldHighlight = (v?: string) => v ? <span style={MOLD_HIGHLIGHT}>{v}</span> : '—';
const ORDER_TYPES = ['全部', '工单', '桶单'] as const;
const isBucketOrder = (row: WorkOrder) => String(row.name || '').includes('桶');

const compareDate = (a?: string | null, b?: string | null) => {
  if (!a && !b) return 0;
  if (!a) return 1;
  if (!b) return -1;
  return dayjs(a).valueOf() - dayjs(b).valueOf();
};

const fmtNoticeDate = (v?: string) => {
  if (!v) return '—';
  const d = dayjs(v);
  return d.isValid() ? d.format('YYYY/M/D') : String(v);
};

const fmtNoticeDateTime = (raw?: string, fallback?: string) => {
  if (raw) {
    const d = dayjs(raw);
    return d.isValid() ? d.format('YYYY/M/D HH:mm:ss') : String(raw);
  }
  if (fallback) {
    const d = dayjs(fallback);
    return d.isValid() ? d.format('YYYY/M/D 00:00:00') : String(fallback);
  }
  return '—';
};

/** 生产订单通知单（总工单）：字段由金蝶生产工单 + 集中心生产派工单头/用料明细聚合生成 */
function NoticeSheet({ row }: { row: WorkOrder }) {
  const cell: React.CSSProperties = {
    border: '1px solid #8c8c8c', padding: '6px 8px', fontSize: 12, lineHeight: 1.55,
    verticalAlign: 'middle', wordBreak: 'break-all', background: '#fff', color: '#111',
  };
  const th: React.CSSProperties = { ...cell, background: '#f5f5f5', fontWeight: 600, textAlign: 'center', whiteSpace: 'nowrap' };
  const codeBox = (label: string, value?: string) => (
    <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 4 }}>
      <div style={{ width: 74, height: 74, border: '1px solid #333', display: 'flex', alignItems: 'center', justifyContent: 'center', fontSize: 10, textAlign: 'center', padding: 4 }}>
        二维码<br />{value || '—'}
      </div>
      <span style={{ fontSize: 11 }}>{label}</span>
    </div>
  );
  const feedMaterial = row.feedMaterial || '—';
  const corresponding = row.correspondingProduct || `${row.name || '—'}（${row.status || '—'}）`;
  const customerPartSpec = row.customerPartSpec || [row.material, row.model].filter(Boolean).join(' / ') || '/';
  const workSection = row.workshop ? (row.workshop.includes('注塑') ? '注塑' : row.workshop) : (row.process || '—');
  return (
    <div style={{ background: '#fff', padding: '6px 4px 2px', color: '#111' }}>
      <div style={{ textAlign: 'center', fontSize: 22, fontWeight: 700, letterSpacing: 2, marginBottom: 6 }}>生产订单通知单（总工单）</div>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-end', marginBottom: 8, fontSize: 12 }}>
        <div style={{ display: 'flex', gap: 18, alignItems: 'center' }}>
          {codeBox('工单码', row.orderNo)}
          <div><b>打印日期：</b>{dayjs().format('YYYY/M/D')}</div>
        </div>
        <div style={{ fontSize: 14 }}><b>下达日期：</b>{fmtNoticeDate(row.orderDate)}</div>
      </div>
      <table style={{ width: '100%', borderCollapse: 'collapse', tableLayout: 'fixed' }}>
        <tbody>
          <tr>
            <td style={th}>工单号</td>
            <td style={cell}>{row.orderNo || '—'}</td>
            <td style={th}>品名</td>
            <td style={{ ...cell, width: 170 }}>{row.name || '—'}</td>
            <td style={th}>用料</td>
            <td style={{ ...cell, width: 150 }}>{feedMaterial}</td>
            <td style={th}>对应成品(状态)</td>
            <td style={{ ...cell, width: 150 }}>{corresponding}</td>
            <td style={th}>客户料号/规格</td>
            <td style={{ ...cell, width: 120 }}>{customerPartSpec}</td>
            <td style={th}>计划数量</td>
            <td style={{ ...cell, textAlign: 'right', width: 70 }}>{row.reqQty ?? 0}</td>
            <td style={th}>周期(s)</td>
            <td style={{ ...cell, textAlign: 'right', width: 64 }}>{row.cycleSeconds ?? 0}</td>
            <td style={th}>日产量</td>
            <td style={{ ...cell, textAlign: 'right', width: 64 }}>{row.dailyOutput ?? 0}</td>
            <td style={th}>销售代表</td>
            <td style={cell}>{row.sales || '—'}</td>
            <td style={th}>客户</td>
            <td style={cell}>{row.customer || '—'}</td>
          </tr>
          <tr>
            <td style={th}>模穴数</td>
            <td style={cell}>{row.cavities ?? '—'}</td>
            <td style={th}>浇口总重量</td>
            <td style={{ ...cell, textAlign: 'right' }}>{row.gateTotalWeight ?? 0}</td>
            <td style={th}>产品净重</td>
            <td style={{ ...cell, textAlign: 'right' }}>{row.productNetWeight ?? 0}</td>
            <td style={th}>含浇口单重</td>
            <td style={{ ...cell, textAlign: 'right' }}>{row.gateUnitWeight ?? 0}</td>
            <td style={th}>工段名称</td>
            <td style={cell}>{workSection}</td>
            <td style={th}>模具编号</td>
            <td style={cell} colSpan={2}>{renderMoldHighlight(row.mold)}</td>
            <td style={th}>开工时间</td>
            <td style={cell} colSpan={2}>{fmtNoticeDateTime(row.startTimeText, row.startDate)}</td>
            <td style={th}>完工时间</td>
            <td style={cell} colSpan={3}>{fmtNoticeDateTime(row.finishTimeText, row.finishDate)}</td>
          </tr>
          <tr>
            <td style={th}>备注</td>
            <td style={cell} colSpan={7}>{row.systemRemark || '—'}</td>
            <td style={th}>计划备注</td>
            <td style={cell} colSpan={11}>{row.planRemark || '—'}</td>
          </tr>
          <tr>
            <td style={th}>集采信息</td>
            <td style={cell} colSpan={9}>
              派工单号：{row.hubPgNo || '—'} · PPBOM：{row.hubPpbomNo || '—'} · WMS派工单：{row.hubWmsPgdNo || '—'}
            </td>
            <td style={{ ...cell, textAlign: 'center' }} colSpan={2}>{codeBox('模具码', row.mold)}</td>
            <td style={cell} colSpan={8}>派工单 {row.orderNo || '—'} · 状态 {row.status || '—'}</td>
          </tr>
        </tbody>
      </table>
    </div>
  );
}

export default function OrdersPage() {
  const { hasRole } = useAuth();
  const navigate = useNavigate();
  const canEdit = hasRole('STAT', 'ADMIN');
  const isAdmin = hasRole('ADMIN');
  const [rows, setRows] = useState<WorkOrder[]>([]);
  const [loading, setLoading] = useState(false);
  const [statusFilter, setStatusFilter] = useState('全部');
  const [orderType, setOrderType] = useState<(typeof ORDER_TYPES)[number]>('全部');
  const [keyword, setKeyword] = useState('');
  const searchTimer = useRef<number | null>(null);
  const [syncing, setSyncing] = useState(false);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<WorkOrder | null>(null);
  const [readonly, setReadonly] = useState(false);
  const [detailRow, setDetailRow] = useState<WorkOrder | null>(null);
  const [noticeOpen, setNoticeOpen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [form] = Form.useForm();
  const [kdOpen, setKdOpen] = useState(false);
  const [kdConfig, setKdConfig] = useState<any>(null);
  const [kdSaving, setKdSaving] = useState(false);
  const [kdTesting, setKdTesting] = useState(false);
  const [kdForm] = Form.useForm();

  const load = async (status = statusFilter, kw = keyword, silent = false) => {
    if (!silent) setLoading(true);
    try {
      const all: WorkOrder[] = [];
      let page = 1;
      while (true) {
        const res = await api.get<any>('/work-orders', {
          params: {
            size: 500,
            page,
            status: status === '全部' ? undefined : status,
            keyword: kw || undefined,
          },
        });
        const records = res?.records || [];
        all.push(...records);
        if (!records.length || all.length >= Number(res?.total || 0)) break;
        page++;
      }
      setRows(all);
    } finally {
      if (!silent) setLoading(false);
    }
  };

  useEffect(() => { load(); }, []);
  // 与移动端/其它页面联动：移动端报工开工后，PC 端工单管理自动更新为生产中
  useAutoRefresh(() => load(statusFilter, keyword, true), !loading && !modalOpen && !kdOpen, 8000);

  const filteredRows = rows.filter((r) => {
    if (orderType === '全部') return true;
    return orderType === '桶单' ? isBucketOrder(r) : !isBucketOrder(r);
  });

  const openCreate = () => {
    setEditing(null);
    setReadonly(false);
    form.resetFields();
    form.setFieldsValue({
      orderNo: '',
      orderDate: dayjs(),
      reqQty: 500,
      status: '待开工',
    });
    setModalOpen(true);
  };

  const openRow = (row: WorkOrder, ro = false) => {
    setEditing(row);
    setReadonly(ro);
    form.resetFields();
    form.setFieldsValue({
      ...row,
      orderDate: row.orderDate ? dayjs(row.orderDate) : undefined,
    });
    setModalOpen(true);
  };

  const submit = async () => {
    const values = await form.validateFields();
    const payload: any = {
      ...values,
      orderDate: values.orderDate ? values.orderDate.format('YYYY-MM-DD') : undefined,
    };
    setSaving(true);
    try {
      if (editing?.id) {
        await api.put(`/work-orders/${editing.id}`, payload);
        message.success('工单已更新');
      } else {
        const res = await api.post<any>('/work-orders', payload);
        message.success(`工单创建成功，ID：${res?.id}`);
      }
      setModalOpen(false);
      await load();
    } finally {
      setSaving(false);
    }
  };

  const startOrder = async (row: WorkOrder) => {
    navigate(`/worklogs?woNo=${encodeURIComponent(row.orderNo)}`);
  };

  const finishOrder = async (row: WorkOrder) => {
    await api.post(`/work-orders/${row.id}/finish`, { doneQty: row.reqQty });
    message.success(`工单 ${row.orderNo} 已完工并锁定`);
    await load();
  };

  const removeOrder = async (row: WorkOrder) => {
    await api.delete(`/work-orders/${row.id}`);
    message.success('工单已删除');
    await load();
  };

  const syncOrders = async () => {
    setSyncing(true);
    try {
      const res = await api.post<any>('/kingdee/work-orders/sync', {}, { timeout: 300000 });
      message.success(res?.message || `工单同步完成，共 ${res?.totalCount ?? 0} 条`);
      await load();
    } finally {
      setSyncing(false);
    }
  };

  const openKingdee = async () => {
    const cfg = await api.get<any>('/kingdee/config');
    setKdConfig(cfg);
    kdForm.setFieldsValue({
      baseUrl: cfg?.baseUrl || 'http://118.178.175.240:3100',
      tokenUrl: cfg?.tokenUrl || '/api/v1/integrations/token',
      workOrdersPath: cfg?.workOrdersPath || '/api/v1/integrations/kingdee/work-orders',
      clientId: cfg?.clientId || 'injection-statistics-mes',
      clientSecret: '',
      token: '',
      authHeader: cfg?.authHeader ?? 'x-service-token',
      authPrefix: cfg?.authPrefix ?? '',
      dateFrom: dayjs(cfg?.dateFrom || '2026-08-01'),
      dateTo: dayjs(cfg?.dateTo || '2027-02-28'),
    });
    setKdOpen(true);
  };

  const kingdeePayload = async () => {
    const v = await kdForm.validateFields();
    const fmtDay = (d: any) => (d && typeof d.format === 'function' ? d.format('YYYY-MM-DD') : d);
    return { ...v, dateFrom: fmtDay(v.dateFrom), dateTo: fmtDay(v.dateTo), clientSecret: v.clientSecret || '', token: v.token || '' };
  };

  const saveKingdee = async (silent = false) => {
    setKdSaving(true);
    try {
      const payload = await kingdeePayload();
      const cfg = await api.put<any>('/kingdee/config', payload);
      setKdConfig(cfg);
      kdForm.setFieldsValue({ ...kdForm.getFieldsValue(), clientSecret: '', token: '' });
      if (!silent) message.success('金蝶集成配置已保存');
      return cfg;
    } finally {
      setKdSaving(false);
    }
  };

  const testKingdee = async () => {
    setKdTesting(true);
    try {
      const cfg = await saveKingdee(true);
      if (!cfg) return;
      const res = await api.post<any>('/kingdee/test');
      message.success(res?.message || '连接成功');
    } finally {
      setKdTesting(false);
    }
  };

  const copyOrderNo = async (value: string, label = '工单号') => {
    if (!value) return;
    try {
      if (navigator.clipboard?.writeText) {
        await navigator.clipboard.writeText(value);
      } else {
        const ta = document.createElement('textarea');
        ta.value = value;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.select();
        document.execCommand('copy');
        document.body.removeChild(ta);
      }
      message.success(`${label}已复制`);
    } catch {
      message.error('复制失败，请手动复制');
    }
  };

  const doExport = () => {
    if (!filteredRows.length) return message.info('暂无工单可导出');
    exportExcel(filteredRows.map((r) => ({
      工单号: r.orderNo, 派工单号: r.hubPgNo || '', 产品名称: r.name, 产品规格: r.model, 用料: r.feedMaterial || '', 计划数量: r.reqQty,
      备注: r.systemRemark || '', 下达日期: r.orderDate, 实际开工日期: r.actualStartDate, 完工日期: r.finishDate, 状态: r.status,
    })), `工单列表-${dayjs().format('YYYYMMDD')}`, '工单');
  };

  return (
    <div className="page-shell">
      <div className="page-head">
        <div>
          <h1 className="page-title">工单管理</h1>
          <div className="page-sub">金蝶工单同步、开工/完工状态流转；已完工工单自动锁定不可编辑删除</div>
        </div>
        <Space wrap>
          <Input
            className="app-search"
            allowClear
            prefix={<SearchOutlined />}
            placeholder="搜索工单号 / 派工单号 / 产品 / 客户 / 模具号"
            style={{ width: 280 }}
            value={keyword}
            onChange={(e) => {
              const v = e.target.value;
              setKeyword(v);
              if (searchTimer.current) window.clearTimeout(searchTimer.current);
              searchTimer.current = window.setTimeout(() => load(statusFilter, v), 300);
            }}
            onPressEnter={() => {
              if (searchTimer.current) window.clearTimeout(searchTimer.current);
              load(statusFilter, keyword);
            }}
          />
          <Space size={6}>
            <span style={{ color: '#647987', fontSize: 12 }}>类型</span>
            <Segmented
              value={orderType}
              options={[...ORDER_TYPES]}
              onChange={(v) => setOrderType(String(v) as (typeof ORDER_TYPES)[number])}
            />
          </Space>
          <Space size={6}>
            <span style={{ color: '#647987', fontSize: 12 }}>状态</span>
            <Segmented
              value={statusFilter}
              options={['全部', '待开工', '生产中', '已完工']}
              onChange={(v) => {
                const s = String(v);
                setStatusFilter(s);
                load(s, keyword);
              }}
            />
          </Space>
          <Button icon={<ReloadOutlined />} onClick={() => load()} loading={loading}>刷新</Button>
          <Button icon={<DownloadOutlined />} onClick={doExport}>导出 Excel</Button>
          {isAdmin && <Button icon={<ApiOutlined />} onClick={openKingdee}>金蝶配置</Button>}
          {canEdit && <Button icon={<SyncOutlined />} onClick={syncOrders} loading={syncing}>同步工单</Button>}
          {canEdit && <Button type="primary" icon={<PlusOutlined />} onClick={openCreate}>新增工单</Button>}
        </Space>
      </div>

      <div className="panel">
        <div className="panel-title">
          <span>工单列表（{filteredRows.length} 条）</span>
          <Space size={14}>
            <Tag color="default">待开工 {filteredRows.filter((r) => r.status === '待开工').length}</Tag>
            <Tag color="blue">生产中 {filteredRows.filter((r) => r.status === '生产中').length}</Tag>
            <Tag color="green">已完工 {filteredRows.filter((r) => r.status === '已完工').length}</Tag>
          </Space>
        </div>
        <Table<WorkOrder>
          rowKey="id"
          size="small"
          className="orders-table-compact"
          loading={loading}
          dataSource={filteredRows}
          pagination={{ pageSize: 12, size: 'small', showSizeChanger: false }}
          locale={{ emptyText: <Empty description="暂无工单" /> }}
          scroll={{ x: 2120 }}
          columns={[
            {
              title: '派工单号', dataIndex: 'hubPgNo', width: 180, fixed: 'left', ellipsis: true,
              render: (v: string, r: WorkOrder) => (
                v ? <span style={{ display: 'inline-flex', alignItems: 'center', gap: 2 }}>
                  <Button
                    type="link"
                    size="small"
                    style={{ padding: 0, fontWeight: 600, whiteSpace: 'normal', wordBreak: 'break-all', lineHeight: 1.4, height: 'auto', textAlign: 'left' }}
                    title="点击查看派工单详情"
                    onClick={async () => {
                      if (r.id) {
                        try {
                          const d = await api.get<WorkOrder>(`/work-orders/${r.id}`);
                          setDetailRow(d || r);
                          return;
                        } catch { /* 回退用行数据 */ }
                      }
                      setDetailRow(r);
                    }}
                  >
                    {v}
                  </Button>
                  <Button
                    type="link"
                    size="small"
                    icon={<CopyOutlined />}
                    style={{ padding: 0, height: 'auto' }}
                    title="复制派工单号"
                    aria-label="复制派工单号"
                    onClick={(e) => {
                      e.stopPropagation();
                      copyOrderNo(v, '派工单号');
                    }}
                  />
                </span> : '—'
              ),
            },
            {
              title: '工单号', dataIndex: 'orderNo', width: 150, fixed: 'left', ellipsis: true,
              render: (v: string) => (
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 2 }}>
                  <span style={{ fontWeight: 600 }}>{v}</span>
                  <Button
                    type="link"
                    size="small"
                    icon={<CopyOutlined />}
                    style={{ padding: 0, height: 'auto' }}
                    title="复制工单号"
                    aria-label="复制工单号"
                    onClick={(e) => {
                      e.stopPropagation();
                      copyOrderNo(v, '工单号');
                    }}
                  />
                </span>
              ),
            },
            { title: '用料', dataIndex: 'feedMaterial', width: 320, render: (v: string) => <span style={{ display: 'block', whiteSpace: 'normal', wordBreak: 'break-all', lineHeight: 1.4 }}>{v || '—'}</span> },
            { title: '产品名称', dataIndex: 'name', width: 220, render: (v) => <span style={{ whiteSpace: 'normal', wordBreak: 'break-word', lineHeight: 1.4 }}>{v}</span> },
            { title: '产品规格', dataIndex: 'model', width: 110, ellipsis: true },
            { title: '计划数量', dataIndex: 'reqQty', width: 84, align: 'right' },
            { title: '下达日期', dataIndex: 'orderDate', width: 112, sorter: (a, b) => compareDate(a.orderDate, b.orderDate), sortDirections: ['ascend', 'descend'], render: (v) => fmtDate(v) },
            { title: '实际开工日期', dataIndex: 'actualStartDate', width: 124, sorter: (a, b) => compareDate(a.actualStartDate, b.actualStartDate), sortDirections: ['ascend', 'descend'], render: (v) => fmtDate(v) },
            { title: '完工日期', dataIndex: 'finishDate', width: 112, sorter: (a, b) => compareDate(a.finishDate, b.finishDate), sortDirections: ['ascend', 'descend'], render: (v) => fmtDate(v) },
            { title: '状态', dataIndex: 'status', width: 82, render: (v) => <Tag color={STATUS_COLOR[v] || 'default'}>{v}</Tag> },
            { title: '备注', dataIndex: 'systemRemark', width: 180, render: (v: string) => <span style={{ display: 'block', whiteSpace: 'normal', wordBreak: 'break-all', lineHeight: 1.4 }}>{v || '—'}</span> },
            {
              title: '操作', width: 196, fixed: 'right', align: 'center',
              render: (_: any, r: WorkOrder) => (
                <Space size={10} align="center" style={{ whiteSpace: 'nowrap' }}>
                  {r.status === '待开工' && canEdit && (
                    <Popconfirm title="前往报工记录登记开工？" description="保存开工记录后，本工单会自动变为生产中" onConfirm={() => startOrder(r)}>
                      <Button size="small" type="link" icon={<PlayCircleOutlined />}>开始</Button>
                    </Popconfirm>
                  )}
                  {r.status === '生产中' && canEdit && (
                    <Popconfirm title="确认工单完工？" description="完工后工单锁定，不可再修改或删除" onConfirm={() => finishOrder(r)}>
                      <Button size="small" type="link" icon={<CheckCircleOutlined />}>完工</Button>
                    </Popconfirm>
                  )}
                  <Button size="small" type="link" onClick={() => openRow(r, r.status === '已完工' || !canEdit)}>
                    {r.status === '已完工' || !canEdit ? '查看' : '编辑'}
                  </Button>
                  {r.status !== '已完工' && canEdit && (
                    <Popconfirm title="确认删除该工单？" onConfirm={() => removeOrder(r)}>
                      <Button size="small" type="link" danger>删除</Button>
                    </Popconfirm>
                  )}
                  {r.status === '已完工' && (
                    <Tooltip title="已完工工单已锁定">
                      <Tag color="green" style={{ marginInlineStart: 2 }}>锁定</Tag>
                    </Tooltip>
                  )}
                </Space>
              ),
            },
          ]}
        />
      </div>

      <Modal
        title={`派工单详情${detailRow?.hubPgNo ? ` · ${detailRow.hubPgNo}` : ''}`}
        open={!!detailRow}
        onCancel={() => { setNoticeOpen(false); setDetailRow(null); }}
        footer={<Space><Button type="primary" onClick={() => setNoticeOpen(true)}>生产订单通知单</Button><Button onClick={() => setDetailRow(null)}>关闭</Button></Space>}
        width={760}
      >
        {detailRow && (
          <Descriptions bordered size="small" column={2} styles={{ label: { width: 104 } }}>
            <Descriptions.Item label="派工单号" span={2}>{detailRow.hubPgNo || '—'}</Descriptions.Item>
            <Descriptions.Item label="工单号">{detailRow.orderNo || '—'}</Descriptions.Item>
            <Descriptions.Item label="状态"><Tag color={STATUS_COLOR[detailRow.status || ''] || 'default'}>{detailRow.status || '—'}</Tag></Descriptions.Item>
            <Descriptions.Item label="PPBOM">{detailRow.hubPpbomNo || '—'}</Descriptions.Item>
            <Descriptions.Item label="WMS派工单">{detailRow.hubWmsPgdNo || '—'}</Descriptions.Item>
            <Descriptions.Item label="产品名称" span={2}>{detailRow.name || '—'}</Descriptions.Item>
            <Descriptions.Item label="用料" span={2}>{detailRow.feedMaterial || '—'}</Descriptions.Item>
            <Descriptions.Item label="对应成品(状态)" span={2}>{detailRow.correspondingProduct || `${detailRow.name || '—'}（${detailRow.status || '—'}）`}</Descriptions.Item>
            <Descriptions.Item label="客户料号/规格" span={2}>{detailRow.customerPartSpec || [detailRow.material, detailRow.model].filter(Boolean).join(' / ') || '/'}</Descriptions.Item>
            <Descriptions.Item label="物料编码">{detailRow.material || '—'}</Descriptions.Item>
            <Descriptions.Item label="规格">{detailRow.model || '—'}</Descriptions.Item>
            <Descriptions.Item label="模具编号">{renderMoldHighlight(detailRow.mold)}</Descriptions.Item>
            <Descriptions.Item label="模穴数">{detailRow.cavities ?? '—'}</Descriptions.Item>
            <Descriptions.Item label="计划数量">{detailRow.reqQty ?? '—'}</Descriptions.Item>
            <Descriptions.Item label="客户" span={2}>{detailRow.customer || '—'}</Descriptions.Item>
            <Descriptions.Item label="生产车间">{detailRow.workshop || '—'}</Descriptions.Item>
            <Descriptions.Item label="工艺">{detailRow.process || '—'}</Descriptions.Item>
            <Descriptions.Item label="下达日期">{fmtDate(detailRow.orderDate)}</Descriptions.Item>
            <Descriptions.Item label="实际开工日期">{fmtDate(detailRow.actualStartDate || detailRow.startDate)}</Descriptions.Item>
            <Descriptions.Item label="完工日期">{fmtDate(detailRow.finishDate)}</Descriptions.Item>
            <Descriptions.Item label="销售">{detailRow.sales || '—'}</Descriptions.Item>
            <Descriptions.Item label="金蝶备注" span={2}>{detailRow.remark || '—'}</Descriptions.Item>
            <Descriptions.Item label="系统备注" span={2}>{detailRow.systemRemark || '—'}</Descriptions.Item>
            <Descriptions.Item label="计划备注" span={2}>{detailRow.planRemark || '—'}</Descriptions.Item>
          </Descriptions>
        )}
      </Modal>

      <Modal
        title="生产订单通知单（总工单）"
        open={noticeOpen}
        onCancel={() => setNoticeOpen(false)}
        width={1180}
        footer={[
          <Button key="close" onClick={() => setNoticeOpen(false)}>关闭</Button>,
          <Button key="print" type="primary" onClick={() => window.print()}>打印</Button>,
        ]}
      >
        {detailRow && <NoticeSheet row={detailRow} />}
      </Modal>

      <Modal
        title={readonly ? '查看工单' : editing ? `编辑工单 · ${editing.orderNo}` : '新增工单'}
        open={modalOpen}
        onCancel={() => setModalOpen(false)}
        onOk={readonly ? undefined : submit}
        footer={readonly ? <Button onClick={() => setModalOpen(false)}>关闭</Button> : undefined}
        confirmLoading={saving}
        width={660}
        destroyOnClose
      >
        <Form form={form} layout="vertical" disabled={readonly}>
          <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '0 14px' }}>
            <Form.Item name="hubPgNo" label="派工单号">
              <Input placeholder="派工单号" disabled />
            </Form.Item>
            <Form.Item name="orderNo" label="工单号" rules={editing ? undefined : []}>
              <Input placeholder={editing ? '' : '留空则自动生成'} disabled={!!editing} />
            </Form.Item>
            <Form.Item name="customer" label="客户">
              <Input placeholder="客户名称" />
            </Form.Item>
            <Form.Item name="sales" label="销售">
              <Input placeholder="销售姓名" />
            </Form.Item>
            <Form.Item name="name" label="产品名称" rules={[{ required: true, message: '请输入产品名称' }]}>
              <Input placeholder="产品名称" />
            </Form.Item>
            <Form.Item name="model" label="产品规格">
              <Input placeholder="产品规格" />
            </Form.Item>
            <Form.Item name="material" label="物料编码">
              <Input placeholder="物料编码" />
            </Form.Item>
            <Form.Item name="feedMaterial" label="用料">
              <Input placeholder="从派工单用料明细自动带出，可手工调整" />
            </Form.Item>
            <Form.Item name="mold" label="模具号">
              <Input placeholder="如 M-OA30-05" />
            </Form.Item>
            <Form.Item name="reqQty" label="计划数量" rules={[{ required: true, message: '请输入计划数量' }]}>
              <InputNumber style={{ width: '100%' }} min={1} />
            </Form.Item>
            <Form.Item name="orderDate" label="下达日期">
              <DatePicker style={{ width: '100%' }} />
            </Form.Item>
            <Form.Item name="cavities" label="模穴数">
              <InputNumber style={{ width: '100%' }} min={1} max={128} placeholder="如 1 / 2 / 4" />
            </Form.Item>
          </div>
          <Form.Item name="remark" label="金蝶备注">
            <Input.TextArea rows={2} placeholder="金蝶工单备注（同步时自动更新）" />
          </Form.Item>
          <Form.Item name="systemRemark" label="备注（本系统备注）">
            <Input.TextArea rows={2} placeholder="本系统备注，如：优先排产 / 等料 / 换模后生产" />
          </Form.Item>
          <Form.Item name="planRemark" label="计划备注">
            <Input.TextArea rows={2} placeholder="计划备注" />
          </Form.Item>
        </Form>
      </Modal>
    <Modal
        title="金蝶集成配置"
        open={kdOpen}
        onCancel={() => setKdOpen(false)}
        width={620}
        destroyOnClose
        footer={[
          <Button key="cancel" onClick={() => setKdOpen(false)}>取消</Button>,
          <Button key="save" onClick={() => saveKingdee()} loading={kdSaving} disabled={kdTesting}>保存配置</Button>,
          <Button key="test" type="primary" onClick={testKingdee} loading={kdTesting} disabled={kdSaving}>保存并测试连接</Button>,
        ]}
      >
        <div style={{ marginBottom: 12, padding: '10px 12px', borderRadius: 10, background: '#f5f7ff', color: '#5b678a', fontSize: 12.5, lineHeight: 1.7 }}>
          按集成平台「调用规范」填写：先 POST 令牌接口，body 为 client_id / client_secret，拿到 access_token 后调工单接口，请求头为
          <b> {kdForm.getFieldValue('authHeader') || 'x-service-token'}: {(kdForm.getFieldValue('authPrefix') ?? '')}&lt;token&gt;</b>。
          如果平台直接提供静态令牌，可只填「访问令牌」。
        </div>
        <Form form={kdForm} layout="vertical" requiredMark={false}>
          <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '0 14px' }}>
            <Form.Item name="baseUrl" label="集成平台地址" rules={[{ required: true, message: '请输入集成平台地址' }]}>
              <Input placeholder="http://118.178.175.240:3100" />
            </Form.Item>
            <Form.Item name="tokenUrl" label="令牌接口地址" rules={[{ required: true, message: '请输入令牌接口地址' }]}>
              <Input placeholder="/api/v1/integrations/token" />
            </Form.Item>
            <Form.Item name="clientId" label="client_id">
              <Input placeholder="injection-statistics-mes" autoComplete="off" />
            </Form.Item>
            <Form.Item name="clientSecret" label="client_secret">
              <Input.Password placeholder={kdConfig?.clientSecretConfigured ? '已配置，留空表示不修改' : '对应 .env 里的 HUB_CLIENT_SECRET 值'} autoComplete="new-password" />
            </Form.Item>
            <Form.Item name="token" label="访问令牌（可选）">
              <Input.Password placeholder={kdConfig?.tokenConfigured ? '已配置，留空表示不修改' : '有静态令牌时直接填写'} autoComplete="new-password" />
            </Form.Item>
            <Form.Item name="workOrdersPath" label="生产工单接口路径" rules={[{ required: true, message: '请输入生产工单接口路径' }]}>
              <Input placeholder="/api/v1/integrations/kingdee/work-orders" />
            </Form.Item>
            <Form.Item name="authHeader" label="鉴权头名称">
              <Input placeholder="x-service-token" />
            </Form.Item>
            <Form.Item name="authPrefix" label="鉴权头前缀">
              <Input placeholder="不要填，留空即可" />
            </Form.Item>
            <Form.Item name="dateFrom" label="同步开始日期（金蝶下达日期）">
              <DatePicker style={{ width: '100%' }} format="YYYY-MM-DD" />
            </Form.Item>
            <Form.Item name="dateTo" label="同步结束日期（金蝶下达日期）">
              <DatePicker style={{ width: '100%' }} format="YYYY-MM-DD" />
            </Form.Item>
          </div>
        </Form>
        {kdConfig?.lastSyncAt && (
          <div style={{ fontSize: 12, color: kdConfig.lastSyncStatus === 'SUCCESS' ? '#0e9f7a' : '#e05263' }}>
            上次同步：{kdConfig.lastSyncAt} · {kdConfig.lastSyncMessage}
          </div>
        )}
      </Modal>
    </div>
  );
}