import { beijingToday } from '../beijingDate';
import React, { useEffect, useRef, useState } from 'react';
import { DatePicker, Select, Input, Spin, message, Popconfirm, Modal } from 'antd';
import {
  LeftOutlined, RightOutlined, PlusOutlined, SaveOutlined, SyncOutlined,
  ReloadOutlined, ImportOutlined, DeleteOutlined, CalendarOutlined, FormOutlined, CheckOutlined, WarningOutlined,
} from '@ant-design/icons';
import dayjs from 'dayjs';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { api } from '../api/client';
import type { ProductionPlan, WorkLogOrder, WorkLogRow, WorkOrderOption } from '../types';
import { MACHINES } from '../utils/machines';
import { cleanOrders, displayOrders, primaryFromOrders, rowOrders } from '../utils/worklogOrders';
import { useAutoRefresh } from '../utils/useAutoRefresh';

const STATES = ['生产', '流水线', '待调机', '待换模', '待换状态', '待计划', '待人', '修模', '修模堵孔飞边', '修模前膜热流道'];

export default function MobileWorkLogs() {
  const navigate = useNavigate();
  const [searchParams] = useSearchParams();
  const startWoNo = (searchParams.get('woNo') || '').trim();
  const [date, setDate] = useState(beijingToday());
  const [today, setToday] = useState(beijingToday());
  const [rows, setRows] = useState<WorkLogRow[]>([]);
  const [orderOptions, setOrderOptions] = useState<WorkOrderOption[]>([]);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const [importing, setImporting] = useState(false);
  const [dirty, setDirty] = useState(false);
  const [warnOpen, setWarnOpen] = useState(false);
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
    if (!silent) setLoading(true);
    try {
      const [data, options] = await Promise.all([
        api.get<WorkLogRow[]>('/work-logs', { params: { date: d } }),
        api.get<WorkOrderOption[]>('/work-logs/work-order-options', { params: { date: d } }).catch(() => []),
      ]);
      if (seq !== loadSeqRef.current) return;
      setOrderOptions(options || []);
      const optionByNo = new Map((options || []).map((o) => [String(o.orderNo || '').trim(), o]));
      let next = (data || []).map((r) => {
        const orders = rowOrders(r).map((o) => {
          const opt = optionByNo.get(String(o.woNo || '').trim());
          return {
            hubPgNo: o.hubPgNo || opt?.hubPgNo || '',
            woNo: o.woNo || '',
            productName: o.productName || opt?.name || '',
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
      ? { hubPgNo: opt?.hubPgNo || '', woNo: opt?.orderNo || '', productName: opt?.name || '' }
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
        const order: WorkLogOrder = {
          hubPgNo: (it as any).hubPgNo || option?.hubPgNo || '',
          woNo: it.woNo || '',
          productName: it.name || option?.name || '',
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
      const res = await api.put<any>('/work-logs', { rows: payloadRows }, { params: { date } });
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
                    <Select
                      size="large"
                      style={{ width: '100%' }}
                      value={r.state}
                      options={STATES.map((s) => ({ label: s, value: s }))}
                      onChange={(v) => patch(idx, { state: v })}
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