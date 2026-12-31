import { beijingToday } from '../beijingDate';
import React, { useEffect, useRef, useState } from 'react';
import { DatePicker, Button, Table, Tag, Space, Input, InputNumber, Select, message, Empty, Spin, Modal, Form, Upload } from 'antd';
import { PlusOutlined, SaveOutlined, SyncOutlined, DeleteOutlined, ReloadOutlined, ImportOutlined, DownloadOutlined, WarningOutlined, EditOutlined, UploadOutlined, CloseOutlined, CheckCircleOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { createPortal } from 'react-dom';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { api } from '../api/client';
import { useAuth } from '../auth';
import type { ProductionPlan, WorkLogOrder, WorkLogRow, WorkOrderOption } from '../types';
import { exportExcel, num } from '../utils/format';
import { fileToCompressedDataUrl } from '../utils/image';
import { MACHINES } from '../utils/machines';
import { loadCustomMachineStates, saveCustomMachineStates } from '../utils/machineStates';
import { cleanOrders, displayOrders, primaryFromOrders, rowHubPgNos, rowOrderNos, rowOrders, rowProducts } from '../utils/worklogOrders';
import { useAutoRefresh } from '../utils/useAutoRefresh';

const STATES = ['生产', '流水线', '待调机', '待换模', '待换状态', '待计划', '待人', '修模', '修模堵孔飞边', '修模前膜热流道'];
const REASONS = ['销售通知', '机台异常', '物料异常', '其他'];

type DraftQtyChange = {
  rowId: string;
  woNo: string;
  hubPgNo: string;
  productName: string;
  machine: string;
  beforeQty: number;
  deltaQty: number;
  reason: string;
  remark: string;
  basisType: '通知人' | '群消息截图';
  basisText: string;
  basisImg: string;
};

export default function WorkLogsPage() {
  const { hasRole } = useAuth();
  const navigate = useNavigate();
  const [searchParams] = useSearchParams();
  const startWoNo = (searchParams.get('woNo') || '').trim();
  const canEdit = hasRole('STAT', 'ADMIN');
  const canSync = hasRole('STAT', 'ADMIN');
  const [date, setDate] = useState(beijingToday());
  const [rows, setRows] = useState<WorkLogRow[]>([]);
  const [orderOptions, setOrderOptions] = useState<WorkOrderOption[]>([]);
  const [missingDates, setMissingDates] = useState<string[]>([]);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const [dirty, setDirty] = useState(false);
  const [warnOpen, setWarnOpen] = useState(false);
  const [pendingChanges, setPendingChanges] = useState<DraftQtyChange[]>([]);
  const [changeOpen, setChangeOpen] = useState(false);
  const [changeRowIdx, setChangeRowIdx] = useState<number | null>(null);
  const [changeOrderIdx, setChangeOrderIdx] = useState(0);
  const [delta, setDelta] = useState<number>(0);
  const [reason, setReason] = useState('销售通知');
  const [changeRemark, setChangeRemark] = useState('');
  const [basisType, setBasisType] = useState<'通知人' | '群消息截图'>('通知人');
  const [basisText, setBasisText] = useState('');
  const [basisImg, setBasisImg] = useState('');
  const [basisBusy, setBasisBusy] = useState(false);
  const [customStates, setCustomStates] = useState<string[]>(() => loadCustomMachineStates());
  const [statePopOpen, setStatePopOpen] = useState(false);
  const [stateAnchor, setStateAnchor] = useState<{ left: number; top: number } | null>(null);
  const [newStateText, setNewStateText] = useState('');
  const loadSeqRef = useRef(0);
  const stateOptions = [...STATES, ...customStates];

  const toggleStatePopover = (e: React.MouseEvent<HTMLButtonElement>) => {
    e.stopPropagation();
    if (statePopOpen) {
      setStatePopOpen(false);
      return;
    }
    const r = e.currentTarget.getBoundingClientRect();
    setStateAnchor({
      left: Math.max(8, Math.min(r.left, window.innerWidth - 304)),
      top: Math.min(r.bottom + 6, window.innerHeight - 260),
    });
    setStatePopOpen(true);
  };

  const addStateOption = () => {
    const v = newStateText.trim();
    if (!v) return;
    if (stateOptions.includes(v)) {
      message.info('该机台状态已存在');
      return;
    }
    const next = [...customStates, v];
    saveCustomMachineStates(next);
    setCustomStates(next);
    setNewStateText('');
    message.success(`已添加机台状态「${v}」`);
  };

  const removeStateOption = (s: string) => {
    const next = customStates.filter((x) => x !== s);
    saveCustomMachineStates(next);
    setCustomStates(next);
  };

  const stateManager = (
    <div className="wl-state-manager">
      <div className="wl-state-manager-title">机台状态选项</div>
      <div className="wl-state-manager-list">
        {STATES.map((s) => (
          <span className="wl-state-chip base" key={s}>{s}</span>
        ))}
        {customStates.map((s) => (
          <span className="wl-state-chip custom" key={s}>
            {s}
            <button type="button" title="删除该自定义状态" onClick={() => removeStateOption(s)}>
              <CloseOutlined />
            </button>
          </span>
        ))}
      </div>
      <div className="wl-state-manager-add">
        <Input
          size="small"
          value={newStateText}
          placeholder="输入新的机台状态"
          onChange={(e) => setNewStateText(e.target.value)}
          onPressEnter={addStateOption}
        />
        <Button size="small" type="primary" onClick={addStateOption}>添加</Button>
      </div>
    </div>
  );

  const pendingStartRows = rows
    .map((r, idx) => ({ r, idx }))
    .filter(({ r }) => !r.started);
  const pendingNames = pendingStartRows.map(({ r, idx }) => String(r.machine || '').trim() || `第${idx + 1}行（未填机台）`);
  const warnTitle = pendingNames.length > 1
    ? `${pendingNames[0]}等 ${pendingNames.length} 台机台未确认开工`
    : `${pendingNames[0] || '当前机台'}未确认开工`;

  const load = async (d = date, applyStart = false) => {
    const seq = ++loadSeqRef.current;
    setPendingChanges([]);
    setLoading(true);
    try {
      const [data, options, missing] = await Promise.all([
        api.get<WorkLogRow[]>('/work-logs', { params: { date: d } }),
        api.get<WorkOrderOption[]>('/work-logs/work-order-options', { params: { date: d } }).catch(() => []),
        api.get<string[]>('/work-logs/missing-dates', { params: { month: d.slice(0, 7) } }).catch(() => []),
      ]);
      if (seq !== loadSeqRef.current) return;
      setMissingDates(missing || []);
      setOrderOptions(options || []);
      const optionByNo = new Map((options || []).map((o) => [String(o.orderNo || '').trim(), o]));
      let next = (data || []).map((r) => {
        const orders = rowOrders(r);
        const resolved = orders.map((o) => {
          const opt = optionByNo.get(String(o.woNo || '').trim());
          return {
            hubPgNo: o.hubPgNo || opt?.hubPgNo || '',
            woNo: o.woNo || '',
            productName: o.productName || opt?.name || '',
            planQty: o.planQty != null ? num(o.planQty) : num(opt?.reqQty),
            reqQty: num(o.reqQty ?? opt?.reqQty),
          };
        });
        const list = resolved.length ? resolved : [{ hubPgNo: '', woNo: '', productName: '' }];
        const primary = list.find((o) => o.hubPgNo || o.woNo);
        return {
          ...r,
          started: !!r.started,
          startTime: r.startTime || '',
          orders: list,
          hubPgNo: primary?.hubPgNo || r.hubPgNo || '',
          productName: primary?.productName || r.productName || '',
          woNo: r.woNo || primary?.woNo || '',
        };
      });
      let dirtyNow = false;
      if (applyStart && startWoNo) {
        const idx = next.findIndex((r) => (r.orders || []).some((o) => String(o.woNo || '').trim() === startWoNo)
          || String(r.woNo || '').trim() === startWoNo);
        if (idx >= 0) {
          if (!next[idx].started || !next[idx].startTime) {
            next = next.map((r, i) => (i === idx
              ? { ...r, started: true, startTime: r.startTime || dayjs().format('HH:mm') }
              : r));
            dirtyNow = true;
            message.info(`已带入工单 ${startWoNo} 的开工状态，请点击“保存报工记录”提交`);
          } else {
            message.info(`工单 ${startWoNo} 已在开工记录中，无需重复登记`);
          }
        } else {
          let machine = '';
          let state = '待调机';
          try {
            const plan = await api.get<ProductionPlan>('/production-plans', { params: { date: d } });
            const it = (plan?.items || []).find((x) => String(x.woNo || '').trim() === startWoNo);
            if (it) {
              machine = it.machine || '';
              state = it.machineState || '待调机';
            }
          } catch { /* 计划不存在时允许手工补填机台 */ }
          next = [...next, {
            rowKey: `wl_${Date.now().toString(36)}`,
            machine,
            state,
            operator: '',
            woNo: startWoNo,
            hubPgNo: optionByNo.get(startWoNo)?.hubPgNo || '',
            productName: optionByNo.get(startWoNo)?.name || '',
            orders: [{
              hubPgNo: optionByNo.get(startWoNo)?.hubPgNo || '',
              woNo: startWoNo,
              productName: optionByNo.get(startWoNo)?.name || '',
              planQty: num(optionByNo.get(startWoNo)?.reqQty),
              reqQty: num(optionByNo.get(startWoNo)?.reqQty),
            }],
            started: true,
            startTime: dayjs().format('HH:mm'),
          }];
          dirtyNow = true;
          message.info(`已为工单 ${startWoNo} 添加开工记录，请补充作业者后保存`);
        }
        navigate('/worklogs', { replace: true });
      }
      setRows(next);
      setDirty(dirtyNow);
    } finally {
      if (seq === loadSeqRef.current) setLoading(false);
    }
  };

  useEffect(() => {
    api.get('/bootstrap').then((b: any) => {
      const d = b?.today || beijingToday();
      setDate(d);
      load(d, true);
    }).catch(() => load(date, true));
  }, []);
  useAutoRefresh(() => load(date, true), !loading && !saving && !syncing && !dirty, 10000);

  const patch = (idx: number, p: Partial<WorkLogRow>) => {
    setRows((prev) => prev.map((r, i) => i === idx ? { ...r, ...p } : r));
    setDirty(true);
  };

  const updateOrders = (idx: number, orders: WorkLogOrder[]) => {
    patch(idx, primaryFromOrders(orders));
  };

  const selectOrder = (idx: number, oi: number, value: string | undefined) => {
    const opt = orderOptions.find((o) => (o.hubPgNo || o.orderNo) === value);
    const current = displayOrders(rows[idx]);
    const next = current.map((o, i) => (i === oi
      ? {
          hubPgNo: opt?.hubPgNo || '',
          woNo: opt?.orderNo || '',
          productName: opt?.name || '',
          planQty: num(opt?.reqQty),
          reqQty: num(opt?.reqQty),
        }
      : o));
    updateOrders(idx, next);
  };

  const addOrder = (idx: number) => {
    updateOrders(idx, [...displayOrders(rows[idx]), { hubPgNo: '', woNo: '', productName: '' }]);
  };

  const removeOrder = (idx: number, oi: number) => {
    const next = displayOrders(rows[idx]).filter((_, i) => i !== oi);
    updateOrders(idx, next.length ? next : [{ hubPgNo: '', woNo: '', productName: '' }]);
  };

  const addRow = () => {
    setRows((prev) => [...prev, {
      rowKey: `wl_${Date.now().toString(36)}`,
      machine: '',
      state: '待调机',
      operator: '',
      woNo: '',
      hubPgNo: '',
      productName: '',
      orders: [{ hubPgNo: '', woNo: '', productName: '' }],
      started: false,
      startTime: '',
    }]);
    setDirty(true);
  };

  const importFromPlan = async () => {
    const plan = await api.get<ProductionPlan>('/production-plans', { params: { date } });
    const items = plan?.items || [];
    if (!items.length) return message.info('当日暂无已发布生产计划');
    const next: WorkLogRow[] = rows.map((r) => ({ ...r, orders: displayOrders(r).map((o) => ({ ...o })) }));
    let addedOrders = 0;
    let addedMachines = 0;
    for (const it of items) {
      if (!it.machine) continue;
      const option = orderOptions.find((o) => o.orderNo === it.woNo);
      const planQty = num((it as any).qty) > 0 ? num((it as any).qty) : num(option?.reqQty);
      const order: WorkLogOrder = {
        hubPgNo: (it as any).hubPgNo || option?.hubPgNo || '',
        woNo: it.woNo || '',
        productName: it.name || option?.name || '',
        planQty,
        reqQty: num(option?.reqQty),
      };
      const existing = next.find((r) => r.machine === it.machine);
      if (!existing) {
        const created: WorkLogRow = {
          rowKey: `wl_${Date.now().toString(36)}${Math.floor(Math.random() * 100)}`,
          machine: it.machine,
          state: it.machineState || '待调机',
          operator: '',
          woNo: order.woNo,
          hubPgNo: order.hubPgNo,
          productName: order.productName,
          orders: [order],
          started: false,
          startTime: '',
        };
        next.push(created);
        addedMachines++;
        continue;
      }
      const current = displayOrders(existing).filter((o) => o.woNo || o.hubPgNo);
      if (!order.woNo && !order.hubPgNo) continue;
      if (current.some((o) => o.woNo === order.woNo && (o.hubPgNo || '') === (order.hubPgNo || ''))) continue;
      const merged = [...current, order];
      Object.assign(existing, primaryFromOrders(merged));
      addedOrders++;
    }
    if (!addedMachines && !addedOrders) return message.info('当日计划机台与派工单已全部在报工表中');
    setRows(next);
    setDirty(true);
    message.success(`已从生产计划带入 ${addedMachines} 个机台、${addedOrders} 个派工单`);
  };

  const rowPlanTotal = (r: WorkLogRow) =>
    displayOrders(r).reduce((s, o) => s + num(o.planQty ?? o.reqQty), 0);

  const openChange = (idx: number) => {
    const row = rows[idx];
    if (!row) return;
    const orders = displayOrders(row);
    if (!orders.length || !(orders[0].woNo || orders[0].hubPgNo)) {
      message.warning('请先选择派工单号，再改量');
      return;
    }
    setChangeRowIdx(idx);
    setChangeOrderIdx(0);
    setDelta(0);
    setReason('销售通知');
    setChangeRemark('');
    setBasisType('通知人');
    setBasisText('');
    setBasisImg('');
    setChangeOpen(true);
  };

  const changeRow = changeRowIdx != null ? rows[changeRowIdx] : null;
  const changeOrders = changeRow ? displayOrders(changeRow) : [];
  const activeOrderIdx = changeOrders[changeOrderIdx] ? changeOrderIdx : 0;
  const changeOrder = changeOrders[activeOrderIdx];
  const changeBeforeQty = num(changeOrder?.planQty ?? changeOrder?.reqQty);

  const handleBasisFile = async (file: File) => {
    setBasisBusy(true);
    try {
      setBasisImg(await fileToCompressedDataUrl(file));
    } catch (e: any) {
      message.error(e?.message || '图片处理失败');
    } finally {
      setBasisBusy(false);
    }
  };

  const submitChange = () => {
    if (changeRowIdx == null || !changeRow || !changeOrder) return;
    if (!delta) return message.warning('请输入非 0 的变更数量');
    if (changeBeforeQty + num(delta) < 0) return message.warning('变更后的数量不能小于 0');
    if (basisType === '通知人' && !basisText.trim()) return message.warning('请填写变更依据通知人');
    if (basisType === '群消息截图' && !basisImg) return message.warning('请上传群消息截图');
    const before = changeBeforeQty;
    const after = before + num(delta);
    const rowId = String(changeRow.rowKey || changeRow.id || `wl_${changeRowIdx}`);
    setRows((prev) => prev.map((r, i) => {
      if (i !== changeRowIdx) return r;
      const orders = displayOrders(r).map((o, oi) => (oi === activeOrderIdx ? { ...o, planQty: after } : o));
      const primary = orders[0];
      return {
        ...r,
        orders,
        woNo: primary?.woNo || r.woNo,
        hubPgNo: primary?.hubPgNo || r.hubPgNo,
        productName: primary?.productName || r.productName,
      };
    }));
    setPendingChanges((prev) => [...prev, {
      rowId,
      woNo: changeOrder.woNo || '',
      hubPgNo: changeOrder.hubPgNo || '',
      productName: changeOrder.productName || '',
      machine: changeRow.machine || '',
      beforeQty: before,
      deltaQty: num(delta),
      reason,
      remark: changeRemark,
      basisType,
      basisText: basisType === '通知人' ? basisText.trim() : '',
      basisImg: basisType === '群消息截图' ? basisImg : '',
    }]);
    setDirty(true);
    setChangeOpen(false);
    message.success('计划数量变更已记录，保存报工记录后留痕并同步到生产报表');
  };

  const requestSave = () => {
    if (pendingStartRows.length > 0) {
      setWarnOpen(true);
      return;
    }
    doSave();
  };

  const doSave = async () => {
    setSaving(true);
    try {
      const payloadRows = rows.map((r, idx) => {
        const orders = cleanOrders(r.orders);
        const primary = orders[0];
        return {
          id: r.rowKey || `wl_${idx}`,
          machine: r.machine,
          state: r.state,
          operator: r.operator,
          woNo: primary?.woNo || r.woNo || '',
          hubPgNo: primary?.hubPgNo || '',
          productName: primary?.productName || '',
          orders,
          started: !!r.started,
          startTime: r.startTime || '',
        };
      });
      const res = await api.put<any>('/work-logs', { rows: payloadRows, qtyChanges: pendingChanges }, { params: { date } });
      setPendingChanges([]);
      const started = res?.startedOrders || [];
      if (started.length) {
        message.success(`报工记录已保存，工单 ${started.join('、')} 已自动开工`);
      } else {
        message.success('报工记录已保存');
      }
      await load();
    } finally {
      setSaving(false);
    }
  };

  const syncToReport = async () => {
    if (dirty) {
      message.warning('请先保存报工记录，再同步到生产报表');
      return;
    }
    setSyncing(true);
    try {
      const res = await api.post<any>('/work-logs/sync', { date });
      message.success(`已同步至生产报表，共 ${res?.syncedCount ?? rows.length} 条`);
    } finally {
      setSyncing(false);
    }
  };

  const confirmAllStart = () => {
    if (!rows.length) {
      message.info('暂无报工记录');
      return;
    }
    const pendingCount = rows.filter((r) => !r.started).length;
    if (!pendingCount) {
      message.info('所有机台已确认开工');
      return;
    }
    const now = dayjs().format('HH:mm');
    setRows((prev) => prev.map((r) => (r.started ? r : { ...r, started: true, startTime: r.startTime || now })));
    setDirty(true);
    message.success(`已统一确认开工 ${pendingCount} 台机台，请点击“保存报工记录”提交`);
  };

  const doExport = () => {
    if (!rows.length) return message.info('暂无报工记录可导出');
    exportExcel(rows.map((r) => ({
      机台: r.machine,
      状态: r.state,
      作业者: r.operator,
      派工单号: rowHubPgNos(r),
      产品名称: rowProducts(r),
      计划数量: rowPlanTotal(r),
      工单号: rowOrderNos(r),
      是否开工: r.started ? '是' : '否',
      开始时间: r.startTime,
    })), `报工记录-${date}`, '报工记录');
  };

  return (
    <div className="page-shell">
      <div className="page-head">
        <div>
          <h1 className="page-title">报工记录</h1>
          <div className="page-sub">登记当日机台作业者与开工状态，保存后可同步至生产报表{dirty && <span className="dirty-dot" />}</div>
        </div>
        <Space wrap>
          <DatePicker
            value={dayjs(date)}
            allowClear={false}
            onChange={(d) => {
              if (d) {
                const ds = d.format('YYYY-MM-DD');
                setDate(ds);
                load(ds);
              }
            }}
          />
          <Button icon={<ReloadOutlined />} onClick={() => load()} loading={loading}>刷新</Button>
          {canEdit && <Button icon={<ImportOutlined />} onClick={importFromPlan}>从当日计划带入机台</Button>}
          {canEdit && <Button icon={<PlusOutlined />} onClick={addRow}>新增机台</Button>}
          <Button icon={<DownloadOutlined />} onClick={doExport}>导出 Excel</Button>
          {canEdit && <Button icon={<CheckCircleOutlined />} onClick={confirmAllStart}>统一确认开工</Button>}
          {canEdit && <Button type="primary" icon={<SaveOutlined />} onClick={requestSave} loading={saving}>保存报工记录</Button>}
          {canSync && (
            <Button icon={<SyncOutlined />} onClick={syncToReport} loading={syncing}>
              同步至生产报表
            </Button>
          )}
        </Space>
      </div>

      {missingDates.length > 0 && (
        <div className="wl-missing-alert">
          <WarningOutlined />
          <span>系统检测到以下日期已发布生产计划但暂无报工记录，请及时补录：</span>
          <Space size={6} wrap>
            {missingDates.map((d) => (
              <Button
                key={d}
                size="small"
                type={d === date ? 'primary' : 'default'}
                onClick={() => { setDate(d); load(d); }}
              >
                {dayjs(d).format('MM-DD')}
              </Button>
            ))}
          </Space>
        </div>
      )}

      <div className="panel wl-panel">
        <Spin spinning={loading}>
          <div className="panel-title">
            <span>报工明细（{rows.length} 条）</span>
            <Tag color="blue">日期：{date}</Tag>
          </div>
          <Table<WorkLogRow>
            rowKey={(r, i) => (r.rowKey || r.id || String(i)) as string}
            size="small"
            tableLayout="fixed"
            pagination={false}
            dataSource={rows}
            locale={{ emptyText: <Empty description="暂无报工记录，可点击“从当日计划带入机台”或“新增机台”" /> }}
            scroll={{ x: 1160 }}
            columns={[
              {
                title: '机台', width: 100,
                render: (_: any, r: WorkLogRow, idx: number) => (
                  <Select
                    size="small"
                    style={{ width: 88 }}
                    disabled={!canEdit}
                    value={r.machine || undefined}
                    placeholder="选择机台"
                    allowClear
                    showSearch
                    optionFilterProp="label"
                    options={MACHINES.map((m) => ({ label: m, value: m }))}
                    onChange={(v) => patch(idx, { machine: v || '' })}
                  />
                ),
              },
              {
                title: (
                  <span className="wl-state-title">
                    机台状态
                    <button
                      type="button"
                      className="wl-state-add-btn"
                      title="添加机台状态选项"
                      aria-label="添加机台状态选项"
                      onClick={toggleStatePopover}
                    >
                      <PlusOutlined />
                    </button>
                  </span>
                ),
                width: 130,
                render: (_: any, r: WorkLogRow, idx: number) => (
                  <Select
                    size="small"
                    style={{ width: 106 }}
                    disabled={!canEdit}
                    value={r.state}
                    options={stateOptions.map((s) => ({ label: s, value: s }))}
                    onChange={(v) => patch(idx, { state: v })}
                  />
                ),
              },
              {
                title: '作业者', width: 104,
                render: (_: any, r: WorkLogRow, idx: number) => (
                  <Input size="small" disabled={!canEdit} value={r.operator} placeholder="作业者姓名" onChange={(e) => patch(idx, { operator: e.target.value })} />
                ),
              },
              {
                title: '派工单号', width: 230,
                render: (_: any, r: WorkLogRow, idx: number) => {
                  const list = displayOrders(r);
                  return (
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                      {list.map((o, oi) => (
                        <div key={oi} style={{ display: 'flex', gap: 4, alignItems: 'flex-start' }}>
                          <div style={{ flex: 1, minWidth: 0 }}>
                            <Select
                              size="small"
                              style={{ width: '100%' }}
                              disabled={!canEdit}
                              value={(o.hubPgNo || o.woNo) || undefined}
                              placeholder="搜索派工单号 / 工单号 / 产品名称"
                              allowClear
                              showSearch
                              optionFilterProp="label"
                              filterOption={(input, option) => {
                                const value = String(option?.value || '');
                                const found = orderOptions.find((x) => (x.hubPgNo || x.orderNo) === value);
                                const text = [option?.label, found?.orderNo, found?.hubPgNo, found?.name, found?.model].join(' ').toLowerCase();
                                return text.includes(input.trim().toLowerCase());
                              }}
                              notFoundContent="暂无匹配派工单"
                              options={orderOptions.map((opt) => ({ label: opt.hubPgNo || opt.orderNo, value: opt.hubPgNo || opt.orderNo }))}
                              onChange={(v) => selectOrder(idx, oi, v)}
                            />
                            <div style={{ fontSize: 12, color: '#6d8492', lineHeight: 1.4, marginTop: 2 }}>
                              工单号：{o.woNo || '—'}
                            </div>
                          </div>
                          {canEdit && (
                            <Button
                              size="small"
                              type="text"
                              danger
                              icon={<DeleteOutlined />}
                              title="移除该派工单"
                              style={{ padding: '0 4px', height: 24 }}
                              onClick={() => removeOrder(idx, oi)}
                            />
                          )}
                        </div>
                      ))}
                      {canEdit && (
                        <Button
                          type="dashed"
                          size="small"
                          icon={<PlusOutlined />}
                          style={{ alignSelf: 'flex-start', height: 24, padding: '0 8px', fontSize: 12, borderRadius: 7 }}
                          onClick={() => addOrder(idx)}
                        >
                          增加派工单号
                        </Button>
                      )}
                    </div>
                  );
                },
              },
              {
                title: '产品名称', width: 200, className: 'wl-product-cell',
                render: (_: any, r: WorkLogRow) => (
                  <div className="wl-product-text" style={{ whiteSpace: 'normal', wordBreak: 'break-word', overflowWrap: 'anywhere' }}>{rowProducts(r) || '—'}</div>
                ),
              },
              {
                title: '计划数量', width: 132, align: 'right',
                render: (_: any, r: WorkLogRow, idx: number) => {
                  const orders = displayOrders(r);
                  const hasOrder = orders.some((o) => o.woNo || o.hubPgNo);
                  if (!hasOrder) return <span style={{ color: '#9aa8b3' }}>—</span>;
                  return (
                    <Space size={4} className="wl-plan-qty">
                      <b>{rowPlanTotal(r).toLocaleString()}</b>
                      {canEdit && (
                        <Button size="small" type="link" icon={<EditOutlined />} onClick={() => openChange(idx)}>改量</Button>
                      )}
                    </Space>
                  );
                },
              },
              {
                title: '是否开工', width: 96, align: 'center',
                render: (_: any, r: WorkLogRow, idx: number) => (
                  <Button
                    size="small"
                    type={r.started ? 'primary' : 'default'}
                    disabled={!canEdit}
                    title={r.started ? '点击改为未开工' : '点击确认开工'}
                    style={{ minWidth: 88 }}
                    onClick={() => patch(idx, {
                      started: !r.started,
                      startTime: !r.started && !r.startTime ? dayjs().format('HH:mm') : r.startTime,
                    })}
                  >
                    {r.started ? '已开工' : '确认开工'}
                  </Button>
                ),
              },
              {
                title: '开始时间', width: 82,
                render: (_: any, r: WorkLogRow, idx: number) => (
                  <Input size="small" disabled={!canEdit} value={r.startTime} placeholder="HH:mm" onChange={(e) => patch(idx, { startTime: e.target.value })} />
                ),
              },
              {
                title: '操作', width: 66, fixed: 'right',
                render: (_: any, __: WorkLogRow, idx: number) => (
                  <Button
                    size="small"
                    danger
                    type="link"
                    icon={<DeleteOutlined />}
                    disabled={!canEdit}
                    onClick={() => {
                      setRows((prev) => prev.filter((_, i) => i !== idx));
                      setDirty(true);
                    }}
                  >
                    删除
                  </Button>
                ),
              },
            ]}
          />
        </Spin>
      </div>

      <Modal
        title={`计划数量变更 · ${changeRow?.machine || ''} ${changeOrder?.productName || ''}`}
        open={changeOpen}
        onCancel={() => setChangeOpen(false)}
        onOk={submitChange}
        okText="确认变更"
      >
        {changeRow && changeOrder && (
          <div>
            <div style={{ background: '#f5f8fa', border: '1px solid #dbe4ea', borderRadius: 5, padding: '10px 12px', marginBottom: 14, lineHeight: 1.9 }}>
              {changeOrders.length > 1 && (
                <div style={{ marginBottom: 8 }}>
                  <span style={{ marginRight: 8 }}>派工单号：</span>
                  <Select
                    size="small"
                    style={{ minWidth: 240 }}
                    value={activeOrderIdx}
                    options={changeOrders.map((o, oi) => ({ value: oi, label: `${o.hubPgNo || o.woNo || '未选派工单'}${o.woNo ? `（工单 ${o.woNo}）` : ''}` }))}
                    onChange={(v) => { setChangeOrderIdx(v); setDelta(0); }}
                  />
                </div>
              )}
              <div>派工单号：<b>{changeOrder.hubPgNo || '—'}</b>　工单号：<b>{changeOrder.woNo || '—'}</b></div>
              <div>机台：<b>{changeRow.machine || '—'}</b>　产品：<b>{changeOrder.productName || '—'}</b></div>
              <div>当前计划数量：<b>{changeBeforeQty}</b>　变更后数量：<b style={{ color: '#c2413b', fontSize: 16 }}>{changeBeforeQty + num(delta)}</b></div>
            </div>
            <Form layout="vertical">
              <Form.Item label="变更数量（带正负号，增加填正数，减少填负数）" required>
                <InputNumber style={{ width: '100%' }} value={delta} onChange={(v) => setDelta(num(v))} placeholder="例如 50 或 -30" />
              </Form.Item>
              <Form.Item label="变更原因" required>
                <Select value={reason} onChange={setReason} options={REASONS.map((x) => ({ label: x, value: x }))} />
              </Form.Item>
              <Form.Item
                label={<div className="basis-label"><span>变更依据</span><small>二选一：群消息截图 或 通知人</small></div>}
                required
              >
                <div className="basis-seg">
                  <button type="button" className={basisType === '通知人' ? 'active' : ''} onClick={() => setBasisType('通知人')}>通知人</button>
                  <button type="button" className={basisType === '群消息截图' ? 'active' : ''} onClick={() => setBasisType('群消息截图')}>群消息截图</button>
                </div>
                {basisType === '通知人' ? (
                  <Input
                    value={basisText}
                    onChange={(e) => setBasisText(e.target.value)}
                    placeholder="填写通知人，如：销售 陈立 / 计划 王敏"
                    maxLength={100}
                  />
                ) : (
                  <Upload
                    accept="image/*"
                    showUploadList={false}
                    beforeUpload={(file) => { handleBasisFile(file); return false; }}
                  >
                    {basisImg ? (
                      <div className="basis-upload-preview">
                        <img src={basisImg} alt="群消息截图" />
                        <span>点击重新上传群消息截图</span>
                      </div>
                    ) : (
                      <div className="basis-upload-box">
                        <UploadOutlined />
                        <span>{basisBusy ? '图片处理中…' : '上传群消息截图'}</span>
                      </div>
                    )}
                  </Upload>
                )}
              </Form.Item>
              <Form.Item label="备注">
                <Input.TextArea rows={2} value={changeRemark} onChange={(e) => setChangeRemark(e.target.value)} placeholder="补充说明，例如客户加急追加" />
              </Form.Item>
            </Form>
          </div>
        )}
      </Modal>

      <Modal
        open={warnOpen}
        onCancel={() => setWarnOpen(false)}
        width={468}
        centered
        closable={false}
        footer={null}
        maskClosable={false}
        rootClassName="wl-warn-root"
      >
        <div className="wl-warn-box">
          <div className="wl-warn-icon"><WarningOutlined /></div>
          <h3>{warnTitle}</h3>
          <p>
            以下机台尚未点击「确认开工」：{pendingNames.join('、')}。可返回继续编辑，或仍保存当前记录（未开工的机台不会同步到生产报表）。
          </p>
          <div className="wl-warn-actions">
            <button type="button" className="wl-warn-cancel" onClick={() => setWarnOpen(false)}>继续编辑</button>
            <button type="button" className="wl-warn-confirm" onClick={() => { setWarnOpen(false); doSave(); }}>保存</button>
          </div>
        </div>
      </Modal>

      {statePopOpen && stateAnchor && createPortal(
        <>
          <div className="wl-state-popover-mask" onMouseDown={() => setStatePopOpen(false)} />
          <div
            className="wl-state-popover"
            style={{ left: stateAnchor.left, top: stateAnchor.top }}
            onMouseDown={(e) => e.stopPropagation()}
          >
            {stateManager}
          </div>
        </>,
        document.body,
      )}
    </div>
  );
}