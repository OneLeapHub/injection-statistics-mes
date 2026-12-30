import { beijingToday } from '../beijingDate';
import React, { useEffect, useMemo, useRef, useState } from 'react';
import { DatePicker, Spin, InputNumber, Modal, message, Popconfirm } from 'antd';
import {
  LeftOutlined, RightOutlined, ReloadOutlined, SaveOutlined, SendOutlined,
  HistoryOutlined, CalendarOutlined, DiffOutlined, CheckCircleOutlined, SyncOutlined, RollbackOutlined,
} from '@ant-design/icons';
import dayjs from 'dayjs';
import { api } from '../api/client';
import { useAuth } from '../auth';
import type { CurrentReport, ProductionPlan, QtyChange, ReportRow } from '../types';
import { fmtDateTime, num } from '../utils/format';
import { useAutoRefresh } from '../utils/useAutoRefresh';
import { machineDisplayName } from '../utils/machines';

interface RowCalc extends ReportRow {
  planQty: number;
  changeQty: number;
  effectiveQty: number;
  diff: number;
  rate: number;
  productCumQty: number;
}

export default function MobileReports() {
  const { hasRole } = useAuth();
  const canEdit = hasRole('STAT', 'ADMIN');
  const isStat = hasRole('STAT');
  const [date, setDate] = useState(beijingToday());
  const [today, setToday] = useState(beijingToday());
  const [report, setReport] = useState<CurrentReport | null>(null);
  const [rows, setRows] = useState<ReportRow[]>([]);
  const [plans, setPlans] = useState<ProductionPlan[]>([]);
  const [changes, setChanges] = useState<QtyChange[]>([]);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [publishing, setPublishing] = useState(false);
  const [syncingReports, setSyncingReports] = useState(false);
  const [backfilling, setBackfilling] = useState(false);
  const [dirty, setDirty] = useState(false);
  const [historyOpen, setHistoryOpen] = useState(false);
  const [historyRows, setHistoryRows] = useState<any[]>([]);
  const [changeOpen, setChangeOpen] = useState(false);
  const loadSeqRef = useRef(0);

  const currentDay = dayjs(date).format('D');

  const load = async (d = date, silent = false) => {
    const seq = ++loadSeqRef.current;
    if (!silent) setLoading(true);
    try {
      const [r, pl, ch] = await Promise.all([
        api.get<CurrentReport>('/reports/current', { params: { date: d } }),
        api.get<ProductionPlan[]>('/production-plans/list', {
          params: { from: dayjs(d).startOf('month').format('YYYY-MM-DD'), to: d },
        }),
        api.get<QtyChange[]>('/plan-qty-changes', {
          params: { from: dayjs(d).startOf('month').format('YYYY-MM-DD'), to: d },
        }),
      ]);
      if (seq !== loadSeqRef.current) return;
      setReport(r);
      setRows((r?.rows || []).map((x) => ({ ...x, daily: x.daily || {} })));
      setPlans(pl || []);
      setChanges(ch || []);
      setDirty(false);
    } catch {
      if (seq === loadSeqRef.current) message.error('报表加载失败');
    } finally {
      if (!silent && seq === loadSeqRef.current) setLoading(false);
    }
  };

  useEffect(() => {
    api.get('/bootstrap').then((b: any) => {
      const d = b?.today || beijingToday();
      setToday(d);
      setDate(d);
      load(d);
    }).catch(() => load(date));
  }, []);
  useAutoRefresh(() => load(date, true), !loading && !saving && !publishing && !syncingReports && !backfilling && !dirty && !historyOpen, 12000);

  const mergedRows: RowCalc[] = useMemo(() => {
    const monthStart = dayjs(date).startOf('month').format('YYYY-MM-DD');
    const groups = new Map<string, { planQty: number; changeQty: number }>();
    for (const plan of plans) {
      const pd = plan.date || plan.planDate || '';
      if (pd < monthStart || pd > date) continue;
      for (const it of plan.items || []) {
        if (String((it as any).rowId || '').startsWith('carry_')) continue;
        const key = `${it.name}|${it.material || ''}`;
        const cur = groups.get(key) || { planQty: 0, changeQty: 0 };
        cur.planQty += num(it.reqQty);
        cur.changeQty += num(it.qty) - num(it.reqQty);
        groups.set(key, cur);
      }
    }
    const dayNo = Number(currentDay);
    const cumMap = new Map<string, number>();
    for (const r of rows) {
      const key = `${r.product}|${r.material || ''}`;
      let sum = 0;
      for (let d = 1; d <= dayNo; d++) {
        const v = r.daily?.[String(d)];
        sum += v == null ? (d === dayNo ? num(r.today) : 0) : num(v);
      }
      cumMap.set(key, (cumMap.get(key) || 0) + sum);
    }
    return rows.map((r) => {
      const g = groups.get(`${r.product}|${r.material || ''}`);
      const rowPlanQty = num((r as any).planQty);
      const planQty = g && g.planQty > 0 ? g.planQty : (rowPlanQty > 0 ? rowPlanQty : num(r.orderQty));
      const changeQty = g?.changeQty || 0;
      const effectiveQty = planQty + changeQty;
      const productCumQty = cumMap.get(`${r.product}|${r.material || ''}`) || 0;
      return {
        ...r,
        planQty,
        changeQty,
        effectiveQty,
        diff: planQty - productCumQty,
        rate: planQty > 0 ? Math.round((productCumQty / planQty) * 1000) / 10 : 0,
        productCumQty,
      };
    });
  }, [rows, plans, date, currentDay]);

  const summary = useMemo(() => {
    const effective = mergedRows.reduce((s, r) => s + r.effectiveQty, 0);
    const todaySum = rows.reduce((s, r) => s + num(r.today), 0);
    const dayNo = Number(currentDay);
    const cumSum = rows.reduce((s, r) => {
      let sum = 0;
      for (let d = 1; d <= dayNo; d++) {
        const v = r.daily?.[String(d)];
        sum += v == null ? (d === dayNo ? num(r.today) : 0) : num(v);
      }
      return s + sum;
    }, 0);
    const changeCount = mergedRows.filter((r) => r.changeQty !== 0).length;
    return {
      effective,
      todaySum,
      diff: effective - cumSum,
      rate: effective > 0 ? Math.round((cumSum / effective) * 1000) / 10 : 0,
      changeCount,
    };
  }, [mergedRows, rows, currentDay]);

  const updateToday = (idx: number, v: number | null) => {
    setRows((prev) => prev.map((r, i) => (
      i === idx ? { ...r, today: num(v), daily: { ...(r.daily || {}), [currentDay]: num(v) } } : r
    )));
    setDirty(true);
  };

  const saveDraft = async () => {
    setSaving(true);
    try {
      const res = await api.put<CurrentReport>('/reports/draft', { date, rows });
      setReport(res);
      setDirty(false);
      message.success('报表草稿已保存');
    } finally {
      setSaving(false);
    }
  };

  const publish = async () => {
    setPublishing(true);
    try {
      const res = await api.post<CurrentReport>('/reports/publish', { date, rows });
      setReport(res);
      setDirty(false);
      message.success(`报表发布成功（v${res.version}）`);
      await load();
    } finally {
      setPublishing(false);
    }
  };

  const syncFromReports = async () => {
    if (dirty) {
      message.warning('请先保存草稿，再按报工记录更新报表');
      return;
    }
    setSyncingReports(true);
    try {
      const res = await api.post<any>('/reports/sync-from-reports', { date });
      const createdRows = res?.sync?.report?.createdRows || 0;
      message.success(`已根据报工记录更新报表${createdRows ? `，新增 ${createdRows} 行` : ''}`);
      await load(date);
    } finally {
      setSyncingReports(false);
    }
  };

  const backfillYesterday = async () => {
    if (dirty) {
      message.warning('请先保存草稿，再回填生产报表');
      return;
    }
    setBackfilling(true);
    try {
      const res = await api.post<any>('/reports/backfill', {});
      const targetDate = res?.date;
      message.success(`已按注塑报工回填 ${targetDate}：更新 ${res?.updatedRows || 0} 行，合格 ${res?.totalQty || 0}`);
      const unmatched = res?.unmatched || [];
      if (unmatched.length) message.warning(`有 ${unmatched.length} 个报工未匹配到报表行`);
      if (targetDate && targetDate !== date) {
        setDate(targetDate);
        await load(targetDate);
      } else {
        await load(date);
      }
    } catch (e: any) {
      message.error(e?.response?.data?.message || e?.message || '回填失败');
    } finally {
      setBackfilling(false);
    }
  };

  const openHistory = async () => {
    setHistoryOpen(true);
    try {
      const list = await api.get<any[]>('/reports/history');
      setHistoryRows(list || []);
    } finally {
      // ignore
    }
  };

  return (
    <div className="m-page">
      <div className="m-page-head">
        <div>
          <h1>生产报表</h1>
          <p>{report?.status || '未发布'} · v{report?.version || 0} · 更新 {fmtDateTime(report?.updatedAt)}</p>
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

      {!isStat && (
      <section className="m-report-hero">
        <div className="m-report-hero-top">
          <div>
            <span>今日完成产量</span>
            <b>{summary.todaySum.toLocaleString()}<small>件</small></b>
          </div>
          <div className="m-rate-ring">
            <b>{summary.rate}%</b>
            <span>达成率</span>
          </div>
        </div>
        <div className="m-progress"><i style={{ width: `${Math.min(100, Math.max(0, summary.rate))}%` }} /></div>
        <div className="m-report-hero-grid">
          <div><span>有效计划</span><b>{summary.effective.toLocaleString()}</b></div>
          <div><span>产量差额</span><b className={summary.diff > 0 ? 'minus' : 'plus'}>{summary.diff > 0 ? summary.diff : summary.diff.toLocaleString()}</b></div>
          <div><span>数量变更</span><b>{summary.changeCount} 项</b></div>
        </div>
      </section>
      )}

      {(canEdit || changes.length > 0) && (
        <div className="m-toolbar-row">
          {canEdit && (
            <>
              <button type="button" className="m-soft-btn" disabled={saving || !dirty} onClick={saveDraft}>
                <SaveOutlined /> {saving ? '保存中…' : dirty ? '保存草稿 *' : '保存草稿'}
              </button>
              <Popconfirm title="发布今日生产报表？" onConfirm={publish}>
                <button type="button" className="m-primary-btn" disabled={publishing}>
                  <SendOutlined /> {publishing ? '发布中…' : '发布报表'}
                </button>
              </Popconfirm>
            </>
          )}
          {canEdit && (
            <button type="button" className="m-soft-btn" disabled={syncingReports} onClick={syncFromReports}>
              <SyncOutlined spin={syncingReports} /> 从报工记录更新
            </button>
          )}
          {canEdit && (
            <button type="button" className="m-soft-btn" disabled={backfilling} onClick={backfillYesterday}>
              <RollbackOutlined spin={backfilling} /> 回填昨日报工
            </button>
          )}
          {changes.length > 0 && (
            <button type="button" className="m-soft-btn" onClick={() => setChangeOpen(true)}>
              <DiffOutlined /> 本月变更 {changes.length}
            </button>
          )}
          <button type="button" className="m-soft-btn" onClick={openHistory}><HistoryOutlined /> 历史版本</button>
        </div>
      )}

      <Spin spinning={loading}>
        {mergedRows.length === 0 ? (
          <div className="m-empty">
            <div className="m-empty-icon"><CheckCircleOutlined /></div>
            <div className="m-empty-title">当日暂无报工数据</div>
            <div className="m-empty-desc">先到报工记录登记并同步到生产报表</div>
          </div>
        ) : (
          <div className="m-card-list">
            {mergedRows.map((r, idx) => (
              <article className="m-report-card" key={r.id || `${r.machine}-${idx}`}>
                <div className="m-report-top">
                  <div className="m-machine-badge">{machineDisplayName(r.machine)}</div>
                  <div className="m-report-title">
                    <b>{r.product || '未命名产品'}</b>
                    <span>{r.material || '—'} · {r.operator || '未登记作业者'}</span>
                  </div>
                  <span className="m-state-tag">{r.state || '—'}</span>
                </div>

                <div className="m-report-numbers">
                  <div>
                    <span>有效计划</span>
                    <b>{r.effectiveQty.toLocaleString()}</b>
                  </div>
                  <div className="today-input">
                    <span>今日产量</span>
                    {canEdit ? (
                      <InputNumber
                        size="large"
                        min={0}
                        value={num(r.today)}
                        onChange={(v) => updateToday(idx, v)}
                      />
                    ) : (
                      <b>{num(r.today).toLocaleString()}</b>
                    )}
                  </div>
                  <div>
                    <span>差额</span>
                    <b className={r.diff > 0 ? 'minus' : r.diff < 0 ? 'plus' : ''}>
                      {r.diff > 0 ? r.diff : r.diff}
                    </b>
                  </div>
                </div>

                <div className="m-progress thin"><i style={{ width: `${Math.min(100, Math.max(0, r.rate))}%` }} /></div>
                <div className="m-report-foot">
                  <span>达成率 <b>{r.rate}%</b></span>
                  <span>产品累计 <b style={{ color: '#4338ca' }}>{r.productCumQty.toLocaleString()}</b></span>
                  <span>下单 {(r.orders || []).map((o) => `${o.date}${o.hubPgNo || o.woNo ? ` ${o.hubPgNo || o.woNo}` : ''}`).join('、') || r.orderDate || '—'} · 订单 {r.orderQty}</span>
                </div>
              </article>
            ))}
          </div>
        )}
      </Spin>

      <Modal open={historyOpen} title="报表历史版本" footer={null} onCancel={() => setHistoryOpen(false)} centered width="92%">
        {historyRows.length === 0 ? (
          <div className="m-empty small"><div className="m-empty-title">暂无历史版本</div></div>
        ) : (
          <div className="m-history-list">
            {historyRows.map((h) => (
              <div className="m-history-item" key={h.id || `${h.date}-${h.version}`}>
                <div className="m-history-top">
                  <b>{h.date || h.reportDate} · v{h.version}</b>
                  <span>{h.status || '—'}</span>
                </div>
                <div className="m-history-sub">
                  {h.publishedBy || h.createdBy || '—'} · {fmtDateTime(h.publishedAt || h.updatedAt)}
                </div>
              </div>
            ))}
          </div>
        )}
      </Modal>

      <Modal open={changeOpen} title="本月计划数量变更" footer={null} onCancel={() => setChangeOpen(false)} centered width="92%">
        <div className="m-history-list">
          {changes.map((c) => (
            <div className="m-history-item" key={c.id}>
              <div className="m-history-top">
                <b>{c.productName || c.woNo}</b>
                <span className={c.deltaQty > 0 ? 'plus' : 'minus'}>{c.deltaQty > 0 ? `+${c.deltaQty}` : c.deltaQty}</span>
              </div>
              <div className="m-history-sub">{c.planDate} · {c.machine} · {c.beforeQty} → {c.afterQty} · {c.reason || '—'}</div>
            </div>
          ))}
        </div>
      </Modal>
    </div>
  );
}