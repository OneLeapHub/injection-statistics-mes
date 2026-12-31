import { beijingToday } from '../beijingDate';
import React, { useEffect, useRef, useState } from 'react';
import { DatePicker, Select, Input, InputNumber, Spin, message, Popconfirm, Modal, Form, Upload, AutoComplete } from 'antd';
import {
  LeftOutlined, RightOutlined, PlusOutlined, SaveOutlined, SyncOutlined,
  ReloadOutlined, ImportOutlined, DeleteOutlined, CalendarOutlined, FormOutlined, CheckOutlined, WarningOutlined, EditOutlined, UploadOutlined,
} from '@ant-design/icons';
import dayjs from 'dayjs';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { api } from '../api/client';
import type { ProductionPlan, WorkLogOrder, WorkLogRow, WorkOrderOption } from '../types';
import { MACHINES } from '../utils/machines';
import { machineStateOptions, rememberMachineState } from '../utils/machineStates';
import { num } from '../utils/format';
import { fileToCompressedDataUrl } from '../utils/image';
import { cleanOrders, displayOrders, primaryFromOrders, rowOrders } from '../utils/worklogOrders';
import { useAutoRefresh } from '../utils/useAutoRefresh';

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

export default function MobileWorkLogs() {
  const navigate = useNavigate();
  const [searchParams] = useSearchParams();
  const startWoNo = (searchParams.get('woNo') || '').trim();
  const [date, setDate] = useState(beijingToday());
  const [today, setToday] = useState(beijingToday());
  const [rows, setRows] = useState<WorkLogRow[]>([]);
  const [orderOptions, setOrderOptions] = useState<WorkOrderOption[]>([]);
  const [missingDates, setMissingDates] = useState<string[]>([]);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const [importing, setImporting] = useState(false);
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
  const loadSeqRef = useRef(0);

  const pendingStartRows = rows
    .map((r, idx) => ({ r, idx }))
    .filter(({ r }) => !r.started);
  const pendingNames = pendingStartRows.map(({ r, idx }) => String(r.machine || '').trim() || `第${idx + 1}行（未填机台）`);
  const warnTitle = pendingNames.length > 1
    ? `${pendingNames[0]}等 ${pendingNames.length} 台机台未确认开工`
    : `${pendingNames[0] || '当前机台'}未确认开工`;

  const load = async (d = date, applyStart = false, silent = false) => {
    const seq = ++loadSeqRef.current;
    if (!silent) setPendingChanges([]);
    if (!silent) setLoading(true);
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
        const orders = rowOrders(r).map((o) => {
          const opt = optionByNo.get(String(o.woNo || '').trim());
          return {
            hubPgNo: o.hubPgNo || opt?.hubPgNo || '',
            woNo: o.woNo || '',
            productName: o.productName || opt?.name || '',
            planQty: o.planQty != null ? num(o.planQty) : num(opt?.reqQty),
            reqQty: num(o.reqQty ?? opt?.reqQty),
          };
        });
        const list = orders.length ? orders : [{ hubPgNo: '', woNo: '', productName: '' }];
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
            message.info(`已带入工单 ${startWoNo} 的开工状态，请点击保存提交`);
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
    } catch {
      if (seq === loadSeqRef.current) message.error('报工记录加载失败');
    } finally {
      if (!silent && seq === loadSeqRef.current) setLoading(false);
    }
  };

  useEffect(() => {
    api.get('/bootstrap').then((b: any) => {
      const d = b?.today || beijingToday();
      setToday(d);
      setDate(d);
      load(d, true);
    }).catch(() => load(date, true));
  }, []);
  useAutoRefresh(() => load(date, false, true), !loading && !saving && !syncing && !importing && !dirty, 10000);

  const patch = (idx: number, p: Partial<WorkLogRow>) => {
    setRows((prev) => prev.map((r, i) => (i === idx ? { ...r, ...p } : r)));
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
    setImporting(true);
    try {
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
        if (!order.woNo && !order.hubPgNo) continue;
        const existing = next.find((r) => r.machine === it.machine);
        if (!existing) {
          next.push({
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
          });
          addedMachines++;
          continue;
        }
        const current = displayOrders(existing).filter((o) => o.woNo || o.hubPgNo);
        if (current.some((o) => o.woNo === order.woNo && (o.hubPgNo || '') === (order.hubPgNo || ''))) continue;
        Object.assign(existing, primaryFromOrders([...current, order]));
        addedOrders++;
      }
      if (!addedMachines && !addedOrders) return message.info('计划机台与派工单已全部带入');
      setRows(next);
      setDirty(true);
      message.success(`已带入 ${addedMachines} 个机台、${addedOrders} 个派工单`);
    } finally {
      setImporting(false);
    }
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
    if (dirty) return message.warning('请先保存报工记录，再同步到生产报表');
    setSyncing(true);
    try {
      const res = await api.post<any>('/work-logs/sync', { date });
      message.success(`已同步至生产报表，共 ${res?.syncedCount ?? rows.length} 条`);
    } finally {
      setSyncing(false);
    }
  };

  return (
    <div className="m-page">
      <div className="m-page-head">
        <div>
          <h1>报工记录</h1>
          <p>登记作业者与开工状态{dirty ? ' · 有未保存修改' : ''}</p>
        </div>
        <button type="button" className="m-icon-btn" onClick={() => load()}><ReloadOutlined /></button>
      </div>

      <div className="m-date-row">
        <button type="button" className="m-date-arrow" onClick={() => { const d = dayjs(date).subtract(1, 'day').format('YYYY-MM-DD'); setDate(d); load(d); }}>
          <LeftOutlined />
        </button>
        <div className="m-date-picker-wrap">
          <CalendarOutlined />
          <DatePicker
            value={dayjs(date)}
            allowClear={false}
            format="YYYY/MM/DD"
            variant="borderless"
            inputReadOnly
            onChange={(d) => { if (d) { const ds = d.format('YYYY-MM-DD'); setDate(ds); load(ds); } }}
          />
        </div>
        <button type="button" className="m-date-arrow" onClick={() => { const d = dayjs(date).add(1, 'day').format('YYYY-MM-DD'); setDate(d); load(d); }}>
          <RightOutlined />
        </button>
      </div>
      {date !== today && (
        <button type="button" className="m-today-chip" onClick={() => { setDate(today); load(today); }}>回到今天 {today.slice(5)}</button>
      )}

      {missingDates.length > 0 && (
        <div className="m-missing-alert">
          <div className="m-missing-head"><WarningOutlined /> 检测到以下日期暂无报工记录</div>
          <div className="m-missing-chips">
            {missingDates.map((d) => (
              <button
                type="button"
                key={d}
                className={`m-missing-chip${d === date ? ' active' : ''}`}
                onClick={() => { setDate(d); load(d); }}
              >
                {dayjs(d).format('MM/DD')}
              </button>
            ))}
          </div>
        </div>
      )}

      <div className="m-toolbar-row">
        <button type="button" className="m-soft-btn" onClick={importFromPlan} disabled={importing}>
          <ImportOutlined /> 从计划带入
        </button>
        <button type="button" className="m-soft-btn" onClick={addRow}><PlusOutlined /> 添加机台</button>
      </div>

      <Spin spinning={loading}>
        {rows.length === 0 ? (
          <div className="m-empty">
            <div className="m-empty-icon"><FormOutlined /></div>
            <div className="m-empty-title">当日暂无报工记录</div>
            <div className="m-empty-desc">可以从生产计划带入，或手动添加机台</div>
            <button type="button" className="m-primary-btn" onClick={importFromPlan}>从计划带入</button>
          </div>
        ) : (
          <div className="m-card-list">
            {rows.map((r, idx) => (
              <article className="m-worklog-card" key={r.rowKey || idx}>
                <div className="m-worklog-top">
                  <span className="m-row-index">机台 {idx + 1}</span>
                  <button type="button" className="m-icon-btn danger" onClick={() => { setRows((prev) => prev.filter((_, i) => i !== idx)); setDirty(true); }}>
                    <DeleteOutlined />
                  </button>
                </div>
                <div className="m-form-grid-2">
                  <label>
                    <span>机台</span>
                    <Select
                      size="large"
                      style={{ width: '100%' }}
                      value={r.machine || undefined}
                      placeholder="选择机台"
                      allowClear
                      showSearch
                      optionFilterProp="label"
                      options={MACHINES.map((m) => ({ label: m, value: m }))}
                      onChange={(v) => patch(idx, { machine: v })}
                    />
                  </label>
                  <label>
                    <span>机台状态</span>
                    <AutoComplete
                      size="large"
                      style={{ width: '100%' }}
                      value={r.state}
                      allowClear
                      placeholder="选择或输入状态"
                      options={machineStateOptions(r.state).map((s) => ({ label: s, value: s }))}
                      filterOption={(input, option) => String(option?.value || '').toLowerCase().includes(input.trim().toLowerCase())}
                      onChange={(v) => patch(idx, { state: (v || '').trim() })}
                      onBlur={() => rememberMachineState(r.state)}
                    />
                  </label>
                </div>
                <div className="m-field">
                  <span>派工单号</span>
                  {displayOrders(r).map((o, oi) => (
                    <div key={oi} className="m-order-line">
                      <div className="m-order-select-wrap">
                        <Select
                          size="large"
                          style={{ width: '100%' }}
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
                        <div className="m-dispatch-no">工单号：<b>{o.woNo || '—'}</b></div>
                      </div>
                      <button
                        type="button"
                        className="m-order-del"
                        title="移除该派工单"
                        onClick={() => removeOrder(idx, oi)}
                      >
                        <DeleteOutlined />
                      </button>
                    </div>
                  ))}
                  <button type="button" className="m-add-order-btn" onClick={() => addOrder(idx)}>
                    <PlusOutlined /> 增加派工单号
                  </button>
                </div>
                <label className="m-field">
                  <span>作业者</span>
                  <Input size="large" value={r.operator} placeholder="填写作业者姓名" onChange={(e) => patch(idx, { operator: e.target.value })} />
                </label>
                <div className="m-worklog-plan">
                  <div className="m-worklog-plan-qty">
                    <span>计划数量</span>
                    <b>{rowPlanTotal(r).toLocaleString()}</b>
                  </div>
                  <button
                    type="button"
                    className="m-change-btn"
                    disabled={!displayOrders(r).some((o) => o.woNo || o.hubPgNo)}
                    onClick={() => openChange(idx)}
                  >
                    <EditOutlined /> 改量
                  </button>
                </div>
                <div className="m-worklog-start">
                  <div>
                    <b>是否开工</b>
                    <span>{r.started ? '点击按钮可取消开工' : '点击按钮确认开工'}</span>
                  </div>
                  <button
                    type="button"
                    className={`m-start-btn ${r.started ? 'on' : ''}`}
                    onClick={() => patch(idx, {
                      started: !r.started,
                      startTime: !r.started && !r.startTime ? dayjs().format('HH:mm') : r.startTime,
                    })}
                  >
                    {r.started && <CheckOutlined />}
                    {r.started ? '已开工' : '确认开工'}
                  </button>
                </div>
                {r.started && (
                  <label className="m-field">
                    <span>开始时间</span>
                    <Input size="large" value={r.startTime} placeholder="如 08:10" onChange={(e) => patch(idx, { startTime: e.target.value })} />
                  </label>
                )}
              </article>
            ))}
          </div>
        )}
      </Spin>

      {rows.length > 0 && (
        <div className="m-bottom-actions">
          <button type="button" className="m-soft-btn" disabled={saving} onClick={requestSave}>
            <SaveOutlined /> {saving ? '保存中…' : dirty ? '保存修改 *' : '保存'}
          </button>
          <Popconfirm title="保存后同步到生产报表？" onConfirm={syncToReport}>
            <button type="button" className="m-primary-btn" disabled={syncing}>
              <SyncOutlined spin={syncing} /> 同步报表
            </button>
          </Popconfirm>
        </div>
      )}

      <Modal
        title={`计划数量变更 · ${changeRow?.machine || ''} ${changeOrder?.productName || ''}`}
        open={changeOpen}
        onCancel={() => setChangeOpen(false)}
        onOk={submitChange}
        okText="确认变更"
        width={360}
        centered
        rootClassName="m-change-modal"
      >
        {changeRow && changeOrder && (
          <div>
            <div style={{ background: '#f5f6ff', border: '1px solid #e6e8fb', borderRadius: 10, padding: '9px 11px', marginBottom: 12, lineHeight: 1.75, fontSize: 12.5, color: '#48566f' }}>
              {changeOrders.length > 1 && (
                <div style={{ marginBottom: 8 }}>
                  <span style={{ marginRight: 6 }}>派工单号：</span>
                  <Select
                    size="small"
                    style={{ minWidth: 210, maxWidth: '100%' }}
                    value={activeOrderIdx}
                    options={changeOrders.map((o, oi) => ({ value: oi, label: `${o.hubPgNo || o.woNo || '未选派工单'}${o.woNo ? `（${o.woNo}）` : ''}` }))}
                    onChange={(v) => { setChangeOrderIdx(v); setDelta(0); }}
                  />
                </div>
              )}
              <div>派工单号：<b>{changeOrder.hubPgNo || '—'}</b>　工单号：<b>{changeOrder.woNo || '—'}</b></div>
              <div>机台：<b>{changeRow.machine || '—'}</b>　产品：<b>{changeOrder.productName || '—'}</b></div>
              <div>当前计划数量：<b>{changeBeforeQty}</b>　变更后：<b style={{ color: '#c2413b', fontSize: 15 }}>{changeBeforeQty + num(delta)}</b></div>
            </div>
            <Form layout="vertical" size="small">
              <Form.Item label="变更数量（增加填正数，减少填负数）" required>
                <InputNumber style={{ width: '100%' }} value={delta} onChange={(v) => setDelta(num(v))} placeholder="例如 50 或 -30" />
              </Form.Item>
              <Form.Item label="变更原因" required>
                <Select value={reason} onChange={setReason} options={REASONS.map((x) => ({ label: x, value: x }))} />
              </Form.Item>
              <Form.Item label="变更依据（二选一）" required>
                <div className="basis-seg">
                  <button type="button" className={basisType === '通知人' ? 'active' : ''} onClick={() => setBasisType('通知人')}>通知人</button>
                  <button type="button" className={basisType === '群消息截图' ? 'active' : ''} onClick={() => setBasisType('群消息截图')}>群消息截图</button>
                </div>
                {basisType === '通知人' ? (
                  <Input value={basisText} onChange={(e) => setBasisText(e.target.value)} placeholder="如：销售 陈立 / 计划 王敏" maxLength={100} />
                ) : (
                  <Upload accept="image/*" showUploadList={false} beforeUpload={(file) => { handleBasisFile(file); return false; }}>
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
    </div>
  );
}