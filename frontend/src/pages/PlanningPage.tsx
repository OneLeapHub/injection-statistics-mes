import { beijingToday } from '../beijingDate';
import React, { useEffect, useMemo, useState } from 'react';
import { DatePicker, Button, Table, Tag, Space, Input, Select, InputNumber, message, Empty, Spin, Popconfirm, Modal, Descriptions, Form, Upload, Segmented } from 'antd';
import { PlusOutlined, SyncOutlined, SendOutlined, DeleteOutlined, ReloadOutlined, ProjectOutlined, CalendarOutlined, EditOutlined, UploadOutlined, SaveOutlined, SearchOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { useLocation, useNavigate } from 'react-router-dom';
import { api } from '../api/client';
import type { PlanItem, PlanWo, ProductionPlan, QtyChange } from '../types';
import { num, fmtDate, fmtDateTime } from '../utils/format';
import { clearRevokedDraft, readRevokedDraft } from '../utils/revokedDraft';
import { clearPlanDraft, readPlanDraft, savePlanDraft } from '../utils/savedDraft';
import { MACHINES } from '../utils/machines';
import { fileToCompressedDataUrl } from '../utils/image';

const REASONS = ['销售通知', '机台异常', '物料异常', '其他'];

// 模具编号在排产工单表格/详情中高亮显示，方便现场快速识别
const MOLD_HIGHLIGHT: React.CSSProperties = {
  display: 'inline-block', padding: '1px 7px', borderRadius: 4, maxWidth: '100%',
  background: '#fff7e6', border: '1px solid #ffd591',
  color: '#b45309', fontWeight: 600, lineHeight: 1.7, whiteSpace: 'normal', wordBreak: 'break-word',
};
const renderMoldHighlight = (v?: string) => v ? <span style={MOLD_HIGHLIGHT}>{v}</span> : '—';
// 表格里多副模具拆成独立标签换行排列，避免长文本挤压重叠、保证字迹清晰完整
const renderMoldTags = (v?: string) => {
  if (!v) return '—';
  const parts = String(v).split(/[，,；;、/\n]+/).map((s) => s.trim()).filter(Boolean);
  if (parts.length <= 1) return <span style={{ ...MOLD_HIGHLIGHT, padding: '2px 7px', wordBreak: 'break-all' }}>{v}</span>;
  return (
    <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4, maxWidth: '100%' }}>
      {parts.map((p, i) => (
        <span key={`${p}-${i}`} title={p} style={{ ...MOLD_HIGHLIGHT, padding: '2px 7px', maxWidth: '100%', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>{p}</span>
      ))}
    </div>
  );
};

// 同一金蝶工单号在注塑车间有多条注塑件工单，用工单行 id（或 工单号+物料+名称）区分每一行
const woRowKey = (w: PlanWo) => (w.id != null ? `pwo_${w.id}` : `${w.planWoNo}__${w.material || ''}__${w.name || ''}`);
const draftKeyOf = (d: { woId?: string; woNo?: string; material?: string; name?: string }) =>
  d.woId && d.woId.startsWith('pwo_') ? d.woId : `${d.woNo || ''}__${d.material || ''}__${d.name || ''}`;

type DraftQtyChange = {
  rowId: string;
  woNo: string;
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

const STATES = ['生产', '流水线', '待调机', '待换模', '待换状态', '待计划', '待人', '修模', '修模堵孔飞边', '修模前膜热流道'];
const WO_STATUS_COLOR: Record<string, string> = { 待生产: 'default', 待开工: 'default', 生产中: 'blue', 已完工: 'green' };
const displayWoStatus = (v?: string | null) => (v === '待开工' ? '待生产' : (v || '—'));

const compareDate = (a?: string | null, b?: string | null) => {
  if (!a && !b) return 0;
  if (!a) return 1;
  if (!b) return -1;
  return dayjs(a).valueOf() - dayjs(b).valueOf();
};

const carryKeyOf = (it: { machine?: string; name?: string; material?: string }) =>
  `${(it.machine || '').trim()}|${(it.name || '').trim()}|${(it.material || '').trim()}`;

/** 把前日未完工带入行并入草稿：草稿里已出现该机台或同一机台产品的行不重复加入 */
const mergeCarriedItems = (base: PlanItem[], carried: PlanItem[]) => {
  if (!carried.length) return { items: base, added: 0 };
  const machines = new Set(base.map((i) => (i.machine || '').trim()).filter((m) => m && m !== '未分配'));
  const keys = new Set(base.map(carryKeyOf));
  const rowIds = new Set(base.map((i) => i.rowId));
  const extra = carried.filter((c) => !machines.has((c.machine || '').trim())
    && !keys.has(carryKeyOf(c)) && !rowIds.has(c.rowId));
  return { items: extra.length ? [...base, ...extra] : base, added: extra.length };
};

export default function PlanningPage() {
  const navigate = useNavigate();
  const location = useLocation();
  const [date, setDate] = useState(beijingToday());
  const [planWos, setPlanWos] = useState<PlanWo[]>([]);
  const [planNo, setPlanNo] = useState('');
  const [revokedNo, setRevokedNo] = useState('');
  const [draft, setDraft] = useState<PlanItem[]>([]);
  const [carriedCount, setCarriedCount] = useState(0);
  const [loading, setLoading] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const [publishing, setPublishing] = useState(false);
  const [keyword, setKeyword] = useState('');
  const [statusFilter, setStatusFilter] = useState<'all' | '待生产' | '生产中'>('all');
  const [releaseDates, setReleaseDates] = useState<string[]>([]);
  const [orderType, setOrderType] = useState<'全部' | '工单' | '桶单'>('全部');
  const [detailWo, setDetailWo] = useState<PlanWo | null>(null);
  const [flashDraft, setFlashDraft] = useState(false);
  const [baseDate, setBaseDate] = useState(beijingToday());
  const [statusMachine, setStatusMachine] = useState('1号机');
  const [statusState, setStatusState] = useState('待调机');
  const [statusRemark, setStatusRemark] = useState('');
  // 草稿行「改量」：与生产计划页一致的变更弹窗，变更记录随发布一并留痕
  const [pendingChanges, setPendingChanges] = useState<DraftQtyChange[]>([]);
  const [changeOpen, setChangeOpen] = useState(false);
  const [currentItem, setCurrentItem] = useState<PlanItem | null>(null);
  const [delta, setDelta] = useState<number>(0);
  const [reason, setReason] = useState('销售通知');
  const [changeRemark, setChangeRemark] = useState('');
  const [basisType, setBasisType] = useState<'通知人' | '群消息截图'>('通知人');
  const [basisText, setBasisText] = useState('');
  const [basisImg, setBasisImg] = useState('');
  const [basisBusy, setBasisBusy] = useState(false);

  const load = async (d = date) => {
    setPendingChanges([]);
    setLoading(true);
    try {
      const [wos, plan, carried] = await Promise.all([
        api.get<PlanWo[]>('/plan-work-orders'),
        api.get<ProductionPlan>('/production-plans', { params: { date: d } }),
        api.get<PlanItem[]>('/production-plans/carry-over', { params: { date: d } }).catch(() => [] as PlanItem[]),
      ]);
      setPlanWos(wos || []);
      const saved = readPlanDraft(d);
      if (saved && saved.items.length > 0) {
        setPlanNo(saved.planNo || plan?.planNo || '');
        setRevokedNo(saved.revokedNo || '');
        setDraft(saved.items.map((it) => ({ ...it, remark: it.remark || '', planStatus: '草稿' as const })));
        setPendingChanges(saved.qtyChanges || []);
        setCarriedCount(0);
        return;
      }
      const publishedItems = plan?.items || [];
      const carriedItems = carried || [];
      if (publishedItems.length > 0) {
        clearRevokedDraft(d);
        setPlanNo(plan?.planNo || '');
        setRevokedNo('');
        const merged = mergeCarriedItems(publishedItems.map((it) => ({ ...it, planStatus: '草稿' as const })), carriedItems);
        setDraft(merged.items);
        setCarriedCount(merged.added);
      } else {
        const revoked = readRevokedDraft(d);
        if (revoked && revoked.items.length > 0) {
          setPlanNo('');
          setRevokedNo(revoked.planNo || '');
          const merged = mergeCarriedItems(revoked.items.map((it) => ({ ...it, planStatus: '草稿' as const })), carriedItems);
          setDraft(merged.items);
          setCarriedCount(merged.added);
        } else {
          setPlanNo('');
          setRevokedNo('');
          const merged = mergeCarriedItems([], carriedItems);
          setDraft(merged.items);
          setCarriedCount(merged.added);
        }
      }
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    const navDate = (location.state as { date?: string } | null)?.date;
    api.get('/bootstrap').then((b: any) => {
      const today = b?.today || beijingToday();
      const d = navDate || today;
      setBaseDate(today);
      setDate(d);
      load(d);
      if (navDate) navigate(location.pathname, { replace: true, state: null });
    }).catch(() => load(navDate || date));
  }, []);

  const draftWoSet = useMemo(() => new Set(draft.filter((d) => d.woNo).map((d) => draftKeyOf(d))), [draft]);
  const releaseDateOptions = useMemo(
    () => Array.from(new Set(planWos.map((w) => w.releaseDate || '').filter(Boolean))).sort((a, b) => b.localeCompare(a)),
    [planWos],
  );
  const filteredWos = useMemo(() => {
    const kw = keyword.trim().toLowerCase();
    const base = planWos.filter((w) => {
      const okStatus = statusFilter === 'all'
        || (statusFilter === '待生产' ? ['待开工', '待生产'].includes(w.finished || '') : w.finished === statusFilter);
      if (!okStatus) return false;
      if (releaseDates.length && !(w.releaseDate && releaseDates.includes(w.releaseDate))) return false;
      if (orderType !== '全部') {
        const isBucket = String(w.name || '').includes('桶');
        if (orderType === '桶单' ? !isBucket : isBucket) return false;
      }
      return true;
    });
    if (!kw) return base;
    if (/^\d+$/.test(kw)) {
      const pgMatched = base.filter((w) => String(w.hubPgNo || '').toLowerCase().includes(kw));
      if (pgMatched.length) return pgMatched;
    }
    return base.filter((w) => `${w.planWoNo} ${w.hubPgNo || ''} ${w.name} ${w.customer} ${w.material} ${w.spec} ${w.mold}`.toLowerCase().includes(kw));
  }, [planWos, keyword, statusFilter, releaseDates, orderType]);

  const flyToDraft = (sourceEl: HTMLElement | null, label: string) => {
    if (!sourceEl) return;
    const src = sourceEl.getBoundingClientRect();
    const dstEl = document.getElementById('plan-draft-panel');
    const dst = dstEl?.getBoundingClientRect();
    const endX = dst ? dst.left + Math.min(180, dst.width / 2) : window.innerWidth - 150;
    const endY = dst ? Math.max(dst.top + 30, 40) : window.innerHeight - 90;
    const ghost = document.createElement('div');
    ghost.textContent = label;
    ghost.style.cssText = `position:fixed;left:${src.left}px;top:${src.top}px;width:${Math.max(100, Math.min(220, src.width))}px;height:${Math.max(28, src.height)}px;display:flex;align-items:center;justify-content:center;padding:0 10px;border-radius:6px;background:linear-gradient(135deg,#6366f1,#8b5cf6);color:#fff;font-size:12px;font-weight:600;z-index:9999;pointer-events:none;box-shadow:0 6px 18px rgba(99,102,241,.28);white-space:nowrap;overflow:hidden;text-overflow:ellipsis;`;
    document.body.appendChild(ghost);
    const dx = endX - src.left;
    const dy = endY - src.top;
    const anim = ghost.animate(
      [
        { transform: 'translate(0,0) scale(1)', opacity: 1 },
        { transform: `translate(${dx * 0.55}px, ${dy * 0.45 - 46}px) scale(.78) rotate(-4deg)`, opacity: 0.9, offset: 0.55 },
        { transform: `translate(${dx}px, ${dy}px) scale(.2)`, opacity: 0 },
      ],
      { duration: 700, easing: 'cubic-bezier(.22,.75,.25,1)' }
    );
    anim.onfinish = () => ghost.remove();
  };

  const addToDraft = (wo: PlanWo, sourceEl?: HTMLElement | null) => {
    const key = woRowKey(wo);
    if (draftWoSet.has(key) || draftWoSet.has(`${wo.planWoNo}__${wo.material || ''}__${wo.name || ''}`)) return message.info('该工单已在计划草稿中');
    const item: PlanItem = {
      rowId: `pi_${Date.now().toString(36)}${Math.floor(Math.random() * 1000)}`,
      woId: key,
      woNo: wo.planWoNo,
      hubPgNo: wo.hubPgNo || '',
      machine: '未分配',
      machineState: '待调机',
      name: wo.name,
      material: wo.material,
      finishedState: wo.finished,
      spec: wo.spec,
      qty: num(wo.qty),
      reqQty: num(wo.qty),
      planDate: date,
      startDate: wo.startDate,
      releaseDate: wo.releaseDate,
      sales: wo.sales,
      customer: wo.customer,
      mold: wo.mold,
      process: wo.process,
      remark: '',
      planStatus: '草稿',
    };
    setDraft((prev) => [...prev, item]);
    flyToDraft(sourceEl || null, wo.name);
    setFlashDraft(true);
    window.setTimeout(() => setFlashDraft(false), 750);
    message.success(`已加入计划草稿：${wo.name}`);
  };

  const patchItem = (rowId: string, patch: Partial<PlanItem>) => {
    setDraft((prev) => prev.map((it) => (it.rowId === rowId ? { ...it, ...patch } : it)));
  };

  const openChange = (item: PlanItem) => {
    setCurrentItem(item);
    setDelta(0);
    setReason('销售通知');
    setChangeRemark('');
    setBasisType('通知人');
    setBasisText('');
    setBasisImg('');
    setChangeOpen(true);
  };

  const handleBasisFile = async (file: File) => {
    setBasisBusy(true);
    try {
      const dataUrl = await fileToCompressedDataUrl(file);
      setBasisImg(dataUrl);
    } catch (e: any) {
      message.error(e?.message || '图片处理失败');
    } finally {
      setBasisBusy(false);
    }
  };

  const submitChange = () => {
    if (!currentItem) return;
    if (!delta) return message.warning('请输入非 0 的变更数量');
    if (num(currentItem.qty) + num(delta) < 0) return message.warning('变更后的数量不能小于 0');
    if (basisType === '通知人' && !basisText.trim()) return message.warning('请填写变更依据通知人');
    if (basisType === '群消息截图' && !basisImg) return message.warning('请上传群消息截图');
    const before = num(currentItem.qty);
    setPendingChanges((prev) => [...prev, {
      rowId: currentItem.rowId,
      woNo: currentItem.woNo || '',
      productName: currentItem.name || '',
      machine: currentItem.machine || '',
      beforeQty: before,
      deltaQty: num(delta),
      reason,
      remark: changeRemark,
      basisType,
      basisText: basisType === '通知人' ? basisText.trim() : '',
      basisImg: basisType === '群消息截图' ? basisImg : '',
    }]);
    patchItem(currentItem.rowId, { qty: before + num(delta) });
    message.success('数量变更已记录，发布计划后留痕');
    setChangeOpen(false);
  };

  const saveCurrentDraft = () => {
    if (!draft.length) return message.warning('当前编制计划为空，无需暂存');
    const savedAt = savePlanDraft(date, planNo, revokedNo, draft, pendingChanges);
    if (!savedAt) return message.error('暂存失败，请检查浏览器存储权限');
    message.success('已暂存当前编制计划，刷新或切换日期后可恢复');
  };

  const publish = async () => {
    if (!draft.length) return message.warning('请先从左侧可用工单中添加排产明细');
    const bad = draft.find((it) => !it.machine || it.machine === '未分配');
    if (bad) return message.warning(`明细「${bad.name}」尚未分配机台，不能发布`);
    const noState = draft.find((it) => !it.machineState);
    if (noState) return message.warning(`明细「${noState.name}」缺少机台状态`);
    setPublishing(true);
    try {
      const res = await api.post<ProductionPlan>('/production-plans/publish', { planDate: date, items: draft, qtyChanges: pendingChanges });
      clearRevokedDraft(date);
      clearPlanDraft(date);
      setRevokedNo('');
      setPendingChanges([]);
      message.success(`生产计划发布成功：${res?.planNo || ''}`);
      navigate('/plans');
    } finally {
      setPublishing(false);
    }
  };

  const syncWos = async () => {
    setSyncing(true);
    try {
      const res = await api.post<any>('/plan-work-orders/sync');
      message.success(`可用工单同步完成，共 ${res?.totalCount ?? 0} 条`);
      await load();
    } finally {
      setSyncing(false);
    }
  };

  const totalQty = draft.reduce((s, it) => s + num(it.qty), 0);
  const workOrderCount = draft.filter((it) => !!it.woNo).length;
  const machineCount = new Set(draft.map((it) => it.machine).filter((m) => m && m !== '未分配')).size;
  const quickDates = useMemo(() => [
    { label: '今天', value: baseDate },
    { label: '明天', value: dayjs(baseDate).add(1, 'day').format('YYYY-MM-DD') },
    { label: '后天', value: dayjs(baseDate).add(2, 'day').format('YYYY-MM-DD') },
  ], [baseDate]);

  const switchDate = (ds: string) => {
    setDate(ds);
    load(ds);
  };

  const registerMachineStatus = () => {
    if (!statusMachine) return message.warning('请选择机台');
    const item: PlanItem = {
      rowId: `pi_${Date.now().toString(36)}${Math.floor(Math.random() * 1000)}`,
      woId: '',
      woNo: '',
      machine: statusMachine,
      machineState: statusState,
      name: '',
      material: '',
      qty: 0,
      reqQty: 0,
      planDate: date,
      remark: statusRemark,
      planStatus: '草稿',
    };
    setDraft((prev) => [...prev, item]);
    setStatusRemark('');
    setFlashDraft(true);
    window.setTimeout(() => setFlashDraft(false), 750);
    message.success(`已登记机台 ${statusMachine} 状态：${statusState}`);
  };

  return (
    <div className="page-shell">
      <div className="page-head">
        <div>
          <h1 className="page-title">排产编制</h1>
          <div className="page-sub">
            选择日期 → 从可用工单加入草稿 → 分配机台与机台状态 → 发布生产计划
            {planNo ? ` · 当前已有计划 ${planNo}` : (revokedNo ? ` · 已撤销计划 ${revokedNo}，内容已退回草稿` : ' · 当前日期尚未发布计划')}
          </div>
        </div>
        <Space wrap>
          <Button icon={<ReloadOutlined />} onClick={() => load()} loading={loading}>刷新</Button>
          <Button icon={<SyncOutlined />} onClick={syncWos} loading={syncing}>同步可用工单</Button>
        </Space>
      </div>

      <Spin spinning={loading}>
        <div className="panel">
          <div className="panel-title">
            <span>① 可用工单（派工单同步）<Tag style={{ marginLeft: 6 }}>{filteredWos.length} 条</Tag></span>
            <Space wrap size={8}>
              <Segmented
                value={orderType}
                options={['全部', '工单', '桶单']}
                onChange={(v) => setOrderType(String(v) as '全部' | '工单' | '桶单')}
              />
              <Select
                value={statusFilter}
                onChange={(v) => setStatusFilter(v)}
                style={{ width: 132 }}
                options={[
                  { value: 'all', label: '全部状态' },
                  { value: '待生产', label: '待生产' },
                  { value: '生产中', label: '生产中' },
                ]}
              />
              <Select
                mode="multiple"
                allowClear
                maxTagCount="responsive"
                placeholder="下达日期（可多选）"
                value={releaseDates}
                onChange={(v) => setReleaseDates(v)}
                style={{ width: 220 }}
                options={releaseDateOptions.map((d) => ({ value: d, label: d }))}
                showSearch
                optionFilterProp="label"
              />
              <Input
                className="app-search"
                allowClear
                prefix={<SearchOutlined />}
                placeholder="搜索工单号 / 派工单号 / 产品 / 客户 / 物料 / 模具"
                style={{ width: 300 }}
                value={keyword}
                onChange={(e) => setKeyword(e.target.value)}
              />
            </Space>
          </div>
          <Table<PlanWo>
            rowKey={(r) => woRowKey(r)}
            size="small"
            pagination={{ pageSize: 6, size: 'small', showSizeChanger: false }}
            dataSource={filteredWos}
            locale={{ emptyText: <Empty description="暂无可用工单" /> }}
            scroll={{ x: 1240 }}
            columns={[
              {
                title: '工单号', dataIndex: 'planWoNo', width: 150,
                render: (v: string, r: PlanWo) => (
                  <Button
                    type="link"
                    size="small"
                    style={{ padding: 0, fontWeight: 600 }}
                    onClick={() => setDetailWo(r)}
                  >
                    {v}
                  </Button>
                ),
              },
              {
                title: '派工单号', dataIndex: 'hubPgNo', width: 150,
                render: (v: string) => <span style={{ whiteSpace: 'normal', wordBreak: 'break-all' }}>{v || '—'}</span>,
              },
              {
                title: '产品名称', dataIndex: 'name', width: 210,
                render: (v: string, r: PlanWo) => (
                  <Button
                    type="link"
                    size="small"
                    style={{ padding: 0, maxWidth: 190, textAlign: 'left', whiteSpace: 'normal', wordBreak: 'break-word', lineHeight: 1.55, height: 'auto' }}
                    title="点击自动加入计划草稿"
                    disabled={draftWoSet.has(woRowKey(r)) || draftWoSet.has(`${r.planWoNo}__${r.material || ''}__${r.name || ''}`)}
                    onClick={(e) => addToDraft(r, e.currentTarget)}
                  >
                    {v}
                  </Button>
                ),
              },
              { title: '规格', dataIndex: 'spec', width: 190, render: (v) => <span style={{ whiteSpace: 'normal', wordBreak: 'break-word' }}>{v || '—'}</span> },
              { title: '模具编号', dataIndex: 'mold', width: 210, render: (v: string) => renderMoldTags(v) },
              { title: '计划数量', dataIndex: 'qty', width: 92, align: 'right' },
              { title: '开工日期', dataIndex: 'startDate', width: 112, sorter: (a, b) => compareDate(a.startDate, b.startDate), sortDirections: ['ascend', 'descend'], render: (v) => fmtDate(v) },
              { title: '下达日期', dataIndex: 'releaseDate', width: 112, defaultSortOrder: 'descend', sorter: (a, b) => compareDate(a.releaseDate, b.releaseDate), sortDirections: ['descend', 'ascend'], render: (v) => fmtDate(v) },
              { title: '状态', dataIndex: 'finished', width: 86, render: (v) => <Tag color={WO_STATUS_COLOR[v] || 'default'}>{displayWoStatus(v)}</Tag> },
              { title: '客户', dataIndex: 'customer', width: 128, ellipsis: true },
              { title: '用料', dataIndex: 'material', width: 160, render: (v) => <span style={{ whiteSpace: 'normal', wordBreak: 'break-word' }}>{v || '—'}</span> },
              {
                title: '操作', width: 92, fixed: 'right',
                render: (_: any, r: PlanWo) => (
                  <Button
                    size="small"
                    type="link"
                    icon={<PlusOutlined />}
                    disabled={draftWoSet.has(woRowKey(r)) || draftWoSet.has(`${r.planWoNo}__${r.material || ''}__${r.name || ''}`)}
                    onClick={(e) => addToDraft(r, e.currentTarget)}
                  >
                    {draftWoSet.has(woRowKey(r)) || draftWoSet.has(`${r.planWoNo}__${r.material || ''}__${r.name || ''}`) ? '已加入' : '加入草稿'}
                  </Button>
                ),
              },
            ]}
          />
        </div>

        <div className={`panel draft-panel ${flashDraft ? 'draft-panel-flash' : ''}`} id="plan-draft-panel" style={{ marginTop: 10 }}>
          <div className="draft-head">
            <div>
              <div className="draft-title"><ProjectOutlined /> 编制计划</div>
              <div className="draft-sub">
                用于编排、调整待发布的生产计划草稿 · 支持调整计划日期、机台分配与备注
                {planNo && <Tag color="blue" style={{ marginLeft: 8 }}>基于已发布计划 {planNo} 修改，重新发布将覆盖</Tag>}
                {!planNo && revokedNo && <Tag color="orange" style={{ marginLeft: 8 }}>已撤销计划 {revokedNo}，已退回草稿，可调整后重新发布</Tag>}
                {carriedCount > 0 && <Tag color="cyan" style={{ marginLeft: 8 }}>已自动带入前日未完工机台行 {carriedCount} 条</Tag>}
              </div>
            </div>
            <Space wrap>
              <Popconfirm title="重置当前草稿？" description="不影响已发布计划，重置后可重新编排" onConfirm={() => { setDraft([]); setRevokedNo(''); setCarriedCount(0); clearRevokedDraft(date); clearPlanDraft(date); message.success('草稿已重置'); }}>
                <Button icon={<ReloadOutlined />} disabled={!draft.length}>重置</Button>
              </Popconfirm>
              <Button icon={<SaveOutlined />} disabled={!draft.length} onClick={saveCurrentDraft}>暂存</Button>
              <Button type="primary" icon={<SendOutlined />} onClick={publish} loading={publishing}>发布计划</Button>
            </Space>
          </div>

          <div className="draft-chips">
            <span className="draft-chip"><ProjectOutlined /> 工单 <b>{workOrderCount}</b> 项</span>
            <span className="draft-chip">计划合计 <b>{totalQty.toLocaleString()}</b> 件</span>
            <span className="draft-chip">机台 <b>{machineCount}</b> 台</span>
          </div>

          <div className="draft-datebar">
            <div className="draft-date-left">
              <span className="draft-date-label"><CalendarOutlined /> 计划日期</span>
              <DatePicker
                value={dayjs(date)}
                allowClear={false}
                format="YYYY/MM/DD"
                style={{ width: 150 }}
                onChange={(d) => {
                  if (d) switchDate(d.format('YYYY-MM-DD'));
                }}
              />
              {quickDates.map((q) => (
                <Button
                  key={q.value}
                  className={`draft-date-btn ${date === q.value ? 'active' : ''}`}
                  onClick={() => switchDate(q.value)}
                >
                  {q.label} {dayjs(q.value).format('M/D')}
                </Button>
              ))}
            </div>
            <span className="draft-date-hint">切换日期将加载对应日期的独立草稿</span>
          </div>

          <div className="draft-status-row">
            <div className="draft-status-label">
              <b>机台号与状态登记</b>
              <span>登记不关联工单的机台状态（如修模、换模、设备故障）</span>
            </div>
            <Space wrap>
              <Select
                style={{ width: 104 }}
                value={statusMachine}
                options={MACHINES.map((m) => ({ label: m === '1号机' ? '一号机' : m, value: m }))}
                onChange={setStatusMachine}
              />
              <Select
                style={{ width: 168 }}
                value={statusState}
                options={STATES.map((s) => ({ label: s, value: s }))}
                onChange={setStatusState}
              />
              <Input
                style={{ width: 230 }}
                value={statusRemark}
                placeholder="备注（选填，如：下午修模 2h）"
                onChange={(e) => setStatusRemark(e.target.value)}
                onPressEnter={registerMachineStatus}
              />
              <Button type="primary" icon={<PlusOutlined />} onClick={registerMachineStatus}>
                登记到草稿
              </Button>
            </Space>
          </div>

          {draft.length > 0 ? (
          <Table<PlanItem>
            rowKey="rowId"
            size="small"
            pagination={false}
            dataSource={draft}
            locale={{ emptyText: <Empty description="从上方可用工单加入草稿后在此分配机台" /> }}
            scroll={{ x: 1630 }}
            columns={[
              {
                title: '机台', width: 100, fixed: 'left',
                render: (_: any, r: PlanItem) => (
                  <Select
                    size="small"
                    style={{ width: 82 }}
                    value={r.machine}
                    status={!r.machine || r.machine === '未分配' ? 'error' : undefined}
                    options={[{ label: '未分配', value: '未分配' }, ...MACHINES.map((m) => ({ label: m, value: m }))]}
                    onChange={(v) => patchItem(r.rowId, { machine: v })}
                  />
                ),
              },
              {
                title: '机台状态', width: 170,
                render: (_: any, r: PlanItem) => (
                  <Select
                    size="small"
                    style={{ width: 152 }}
                    value={r.machineState}
                    options={STATES.map((s) => ({ label: s, value: s }))}
                    onChange={(v) => patchItem(r.rowId, { machineState: v })}
                  />
                ),
              },
              {
                title: '工单号', dataIndex: 'woNo', width: 142,
                render: (v: string, r: PlanItem) => {
                  if (!v) return <span style={{ color: '#9aa8b3' }}>—</span>;
                  return (
                  <Button
                    type="link"
                    size="small"
                    style={{ padding: 0, fontWeight: 600 }}
                    onClick={() => {
                      const matched = planWos.find((w) => w.planWoNo === v && w.name === r.name && w.material === r.material)
                        || planWos.find((w) => w.planWoNo === v);
                      setDetailWo(matched || {
                        planWoNo: v,
                        hubPgNo: r.hubPgNo || '',
                        name: r.name,
                        material: r.material,
                        finished: r.finishedState || '',
                        spec: r.spec || '',
                        qty: r.reqQty,
                        startDate: r.startDate,
                        releaseDate: r.releaseDate,
                        customer: r.customer,
                        mold: r.mold,
                        process: r.process,
                        remark: '',
                        planRemark: r.remark,
                      });
                    }}
                  >
                    {v}
                  </Button>
                  );
                },
              },
              {
                title: '派工单号', dataIndex: 'hubPgNo', width: 150,
                render: (v: string, r: PlanItem) => {
                  const pg = v || planWos.find((w) => w.planWoNo === r.woNo && w.name === r.name && w.material === r.material)?.hubPgNo
                    || planWos.find((w) => w.planWoNo === r.woNo)?.hubPgNo || '';
                  return <span style={{ whiteSpace: 'normal', wordBreak: 'break-word', fontWeight: 600 }}>{pg || '—'}</span>;
                },
              },
              {
                title: '产品名称', dataIndex: 'name', width: 210,
                render: (v: string, r: PlanItem) => r.woNo ? (
                  <span style={{ whiteSpace: 'normal', wordBreak: 'break-word' }}>
                    {v || '—'}
                    {String(r.rowId || '').startsWith('carry_') && <Tag color="cyan" style={{ marginLeft: 6 }}>前日带入</Tag>}
                  </span>
                ) : <Tag color="orange">机台状态登记</Tag>,
              },
              { title: '模具编号', dataIndex: 'mold', width: 190, render: (v: string) => renderMoldTags(v) },
              {
                title: '计划数量', dataIndex: 'reqQty', width: 86, align: 'right',
                render: (v, r) => <span>{r.woNo ? v : '—'}</span>,
              },
              {
                title: '当前计划数量', width: 150, align: 'right',
                render: (_: any, r: PlanItem) => (
                  r.woNo ? (
                    <Space size={4}>
                      <b>{num(r.qty).toLocaleString()}</b>
                      <Button size="small" type="link" icon={<EditOutlined />} onClick={() => openChange(r)}>改量</Button>
                    </Space>
                  ) : <span style={{ color: '#9aa8b3' }}>—</span>
                ),
              },
              { title: '下达日期', dataIndex: 'releaseDate', width: 96, render: (v) => v || '—' },
              { title: '客户', dataIndex: 'customer', width: 130, ellipsis: true, render: (v) => v || '—' },
              {
                title: '备注', width: 180,
                render: (_: any, r: PlanItem) => (
                  <Input
                    size="small"
                    value={r.remark}
                    placeholder="排产说明"
                    onChange={(e) => patchItem(r.rowId, { remark: e.target.value })}
                  />
                ),
              },
              {
                title: '操作', width: 76, fixed: 'right',
                render: (_: any, r: PlanItem) => (
                  <Button size="small" danger type="link" icon={<DeleteOutlined />} onClick={() => setDraft((prev) => prev.filter((x) => x.rowId !== r.rowId))}>
                    移除
                  </Button>
                ),
              },
            ]}
          />
          ) : (
            <div className="draft-empty">
              <div className="draft-empty-icon"><ProjectOutlined /></div>
              <div className="draft-empty-title">当前日期暂未添加计划项</div>
              <div className="draft-empty-desc">
                请在上方「可排产工单」中点击品名或「加入草稿」加入本日草稿；<br />
                也可先登记机台状态，或切换其他计划日期。
              </div>
            </div>
          )}
          {carriedCount > 0 && (
            <div style={{ marginTop: 8, color: '#0e7490', fontSize: 12 }}>
              提示：前一日生产报表中工单未完工、且当日生产计划尚未更新该机台的行已自动带入草稿（数量为未完工剩余数量），可调整机台/数量/移除；发布计划后生效，之后每日继续带入，直至工单完工或生产计划更新该机台。
            </div>
          )}
          {planNo && (
            <div style={{ marginTop: 8, color: '#7a8d9a', fontSize: 12 }}>
              提示：草稿已载入该日期已发布计划明细，可直接修改机台/数量后重新发布。
            </div>
          )}
          {!planNo && revokedNo && (
            <div style={{ marginTop: 8, color: '#9a7a3c', fontSize: 12 }}>
              提示：已撤销计划 {revokedNo} 的明细已全部退回草稿，可修改后重新发布，发布成功会生成新的计划单号。
            </div>
          )}
        </div>
      </Spin>

      <Modal
        title={`计划数量变更 · ${currentItem?.machine || ''} ${currentItem?.name || ''}`}
        open={changeOpen}
        onCancel={() => setChangeOpen(false)}
        onOk={submitChange}
        okText="确认变更"
      >
        {currentItem && (
          <div>
            <div style={{ background: '#f5f8fa', border: '1px solid #dbe4ea', borderRadius: 5, padding: '10px 12px', marginBottom: 14, lineHeight: 1.9 }}>
              <div>工单号：<b>{currentItem.woNo}</b>　机台：<b>{currentItem.machine}</b></div>
              <div>计划数量：<b>{currentItem.reqQty}</b>　当前数量：<b>{currentItem.qty}</b></div>
              <div>变更后数量：<b style={{ color: '#c2413b', fontSize: 16 }}>{num(currentItem.qty) + num(delta)}</b></div>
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
                    beforeUpload={(file) => {
                      handleBasisFile(file);
                      return false;
                    }}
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
        open={!!detailWo}
        title={`工单详情${detailWo?.planWoNo ? ` · ${detailWo.planWoNo}` : ''}`}
        footer={null}
        width={720}
        onCancel={() => setDetailWo(null)}
      >
        {detailWo && (
          <Descriptions bordered size="small" column={2} styles={{ label: { width: 96 } }}>
            <Descriptions.Item label="工单号">
              <div>{detailWo.planWoNo || '—'}</div>
              <div style={{ marginTop: 2, fontSize: 12, color: '#64748b', lineHeight: 1.5 }}>
                派工单号：{detailWo.hubPgNo || '—'}
              </div>
            </Descriptions.Item>
            <Descriptions.Item label="产品名称">{detailWo.name || '—'}</Descriptions.Item>
            <Descriptions.Item label="用料">{detailWo.material || '—'}</Descriptions.Item>
            <Descriptions.Item label="规格">{detailWo.spec || '—'}</Descriptions.Item>
            <Descriptions.Item label="数量">{detailWo.qty ?? '—'}</Descriptions.Item>
            <Descriptions.Item label="完工状态">{detailWo.finished || '—'}</Descriptions.Item>
            <Descriptions.Item label="开工日期">{detailWo.startDate || '—'}</Descriptions.Item>
            <Descriptions.Item label="下达日期">{detailWo.releaseDate || '—'}</Descriptions.Item>
            <Descriptions.Item label="客户">{detailWo.customer || '—'}</Descriptions.Item>
            <Descriptions.Item label="模具编号">{renderMoldHighlight(detailWo.mold)}</Descriptions.Item>
            <Descriptions.Item label="工艺">{detailWo.process || '—'}</Descriptions.Item>
            <Descriptions.Item label="穴数">{detailWo.cavities ?? '—'}</Descriptions.Item>
            <Descriptions.Item label="销售">{detailWo.sales || '—'}</Descriptions.Item>
            <Descriptions.Item label="备注">{detailWo.planRemark || '—'}</Descriptions.Item>
          </Descriptions>
        )}
      </Modal>
    </div>
  );
}