import { beijingToday } from '../beijingDate';
import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  DatePicker, Button, Input, InputNumber, Select, Table, Tooltip, Drawer, Modal, Spin, Empty, message, Tag,
} from 'antd';
import {
  SearchOutlined, ReloadOutlined, RightOutlined, LeftOutlined, UndoOutlined,
  CheckOutlined, CloseOutlined, DeleteOutlined, InfoCircleOutlined, CalendarOutlined,
  SaveOutlined, WarningOutlined, DownloadOutlined, FileExcelOutlined, SyncOutlined,
} from '@ant-design/icons';
import dayjs from 'dayjs';
import * as XLSX from 'xlsx';
import { api } from '../api/client';
import { useAuth } from '../auth';
import type { AttendanceCellData, AttendanceResponse } from '../types';
import { num } from '../utils/format';
import { useAutoRefresh } from '../utils/useAutoRefresh';
import { registerNavigationGuard } from '../utils/navigationGuard';
import {
  parseAttendanceWorkbook,
  type AttendanceGroup,
  type AttendanceImportPreview,
} from '../utils/attendanceImport';
import './attendance.css';

type GroupKey = 'mgmt' | 'worker';
type ViewMode = 'calendar' | 'week' | 'summary';

const GROUP_META: Record<GroupKey, { label: string; short: string; defaultStd: number }> = {
  mgmt: { label: '管理技术支持岗', short: '管理技术支持岗', defaultStd: 12 },
  worker: { label: '注塑打击工', short: '注塑打击工', defaultStd: 12 },
};
const DEFAULT_HOURS = 12;
const HOUR_PRESETS = [0, 6, 12];
/** 快速改单击循环顺序：出勤 → 事假 → 病假 → 休息 → 其余状态 */
const QUICK_CYCLE = ['present', 'personal', 'sick', 'rest', 'away', 'official', 'late', 'early', 'off', 'absent', 'empty'];

const STATUS_ORDER = [
  'present', 'rest', 'away', 'official', 'personal', 'sick', 'late', 'early', 'off', 'absent', 'empty',
];

const STATUS_META: Record<string, { label: string; short: string; hint: string }> = {
  present: { label: '出勤', short: '✓', hint: '正常出勤' },
  rest: { label: '休息', short: '休', hint: '休息日' },
  away: { label: '外出', short: '外', hint: '外出' },
  official: { label: '公出', short: '市', hint: '公出' },
  personal: { label: '事假', short: '事', hint: '事假' },
  sick: { label: '病假', short: '病', hint: '病假' },
  late: { label: '迟到', short: '迟', hint: '迟到' },
  early: { label: '早退', short: '早', hint: '早退' },
  off: { label: '脱岗', short: '脱', hint: '脱岗 / 未报工' },
  absent: { label: '旷工', short: '旷', hint: '旷工' },
  empty: { label: '未填', short: '—', hint: '未填' },
};

const WEEKDAYS = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];
const AVATAR_COLORS = ['#4d7c6b', '#b7843c', '#7169a9', '#3e806f', '#587ba9', '#3d7970', '#a67449', '#856657'];

const EMPTY_CELL: AttendanceCellData = { status: 'empty', hours: 0, report: 0, remark: '', orders: [], manual: false };

interface UndoItem {
  group: GroupKey;
  empId: string;
  date: string;
  prev: AttendanceCellData;
}

export default function AttendancePage() {
  const { hasRole } = useAuth();
  const canEdit = hasRole('STAT', 'ADMIN');

  const [month, setMonth] = useState('2026-12');
  const [today, setToday] = useState(beijingToday());
  const [att, setAtt] = useState<AttendanceResponse | null>(null);
  const [group, setGroup] = useState<GroupKey>('mgmt');
  const [loading, setLoading] = useState(false);
  const [importing, setImporting] = useState(false);
  const [savingStd, setSavingStd] = useState(false);
  const [importOpen, setImportOpen] = useState(false);
  const [importPreview, setImportPreview] = useState<AttendanceImportPreview | null>(null);
  const [importParsing, setImportParsing] = useState(false);
  const fileInputRef = useRef<HTMLInputElement | null>(null);

  const [search, setSearch] = useState('');
  const [statusFilter, setStatusFilter] = useState('all');
  const [empFilter, setEmpFilter] = useState('all');
  const [quickMode, setQuickMode] = useState(true);
  const [showHours, setShowHours] = useState(true);
  const [viewMode, setViewMode] = useState<ViewMode>('calendar');
  const [weekOffset, setWeekOffset] = useState(0);
  const [stdInput, setStdInput] = useState<number>(12);

  const [undoStack, setUndoStack] = useState<UndoItem[]>([]);
  const [drawer, setDrawer] = useState<{ empId: string; date: string } | null>(null);
  const [draft, setDraft] = useState<{ status: string; hours: number; remark: string }>({ status: 'empty', hours: 0, remark: '' });
  const [draftSaving, setDraftSaving] = useState(false);
  const [dirtyCells, setDirtyCells] = useState<Record<string, { group: GroupKey; empId: string; date: string; cell: AttendanceCellData }>>({});
  const [savingAll, setSavingAll] = useState(false);
  const [leavePrompt, setLeavePrompt] = useState<{ text: string; confirmText: string } | null>(null);
  const [anomalyOpen, setAnomalyOpen] = useState(false);
  const [jumpCell, setJumpCell] = useState('');
  const jumpTimer = useRef<number | null>(null);
  const [anomalies, setAnomalies] = useState<any[]>([]);
  const [anomalyLoading, setAnomalyLoading] = useState(false);
  const [syncLoading, setSyncLoading] = useState(false);

  const clickTimer = useRef<number | null>(null);
  const leaveResolveRef = useRef<((ok: boolean) => void) | null>(null);
  const leaveActionRef = useRef<(() => void | Promise<void>) | null>(null);
  const dirtyCount = Object.keys(dirtyCells).length;
  const dirtyRef = useRef(false);
  dirtyRef.current = dirtyCount > 0;

  const askLeave = (text: string, confirmText: string, action?: () => void | Promise<void>) => (
    new Promise<boolean>((resolve) => {
      leaveResolveRef.current = resolve;
      leaveActionRef.current = action || null;
      setLeavePrompt({ text, confirmText });
    })
  );

  const cancelLeave = () => {
    setLeavePrompt(null);
    const resolve = leaveResolveRef.current;
    leaveResolveRef.current = null;
    leaveActionRef.current = null;
    resolve?.(false);
  };

  const confirmLeave = async () => {
    const resolve = leaveResolveRef.current;
    const action = leaveActionRef.current;
    leaveResolveRef.current = null;
    leaveActionRef.current = null;
    setLeavePrompt(null);
    if (action) await action();
    resolve?.(true);
  };

  useEffect(() => {
    const unregister = registerNavigationGuard(() => {
      if (!dirtyRef.current) return true;
      return askLeave('离开页面将丢失尚未保存的考勤修改，是否继续离开？', '放弃修改并离开');
    });
    const onBeforeUnload = (e: BeforeUnloadEvent) => {
      if (!dirtyRef.current) return;
      e.preventDefault();
      e.returnValue = '';
    };
    window.addEventListener('beforeunload', onBeforeUnload);
    return () => {
      unregister();
      window.removeEventListener('beforeunload', onBeforeUnload);
      leaveResolveRef.current?.(false);
      leaveResolveRef.current = null;
    };
  }, []);

  const load = async (m = month) => {
    setLoading(true);
    try {
      const data = await api.get<AttendanceResponse>('/attendance', { params: { month: m } });
      setAtt(data);
      setUndoStack([]);
      setDirtyCells({});
    } catch {
      message.error('考勤数据加载失败');
    } finally {
      setLoading(false);
    }
  };

  const syncFromReports = async () => {
    if (!canEdit || syncLoading) return;
    setSyncLoading(true);
    try {
      const res = await api.post<any>('/attendance/sync-reports', { month });
      await load(month);
      const attRes = res?.sync?.attendance;
      const repRes = res?.sync?.report;
      const extra: string[] = [];
      if (attRes) extra.push(`考勤 ${attRes.total} 人次`);
      if (repRes) extra.push(`报表 ${repRes.rows} 行`);
      message.success(`${res?.message || '同步完成'}${extra.length ? `：${extra.join('，')}` : ''}`, 5);
      if (attRes && Number(attRes.unmatched) > 0) {
        message.warning(`以下操作人未匹配人员档案：${(attRes.unmatchedNames || []).join('、')}`, 6);
      }
    } catch (e: any) {
      message.error(e?.message || '同步报工失败');
    } finally {
      setSyncLoading(false);
    }
  };

  useEffect(() => {
    api.get('/bootstrap').then((b: any) => {
      const m = b?.attendanceMonth || '2026-12';
      const t = b?.today || beijingToday();
      setToday(t);
      setMonth(m);
      load(m);
    }).catch(() => load(month));
    return () => {
      if (clickTimer.current) window.clearTimeout(clickTimer.current);
    };
  }, []);
  useAutoRefresh(() => load(month),
    !loading && !savingStd && !savingAll && !draftSaving && !syncLoading && !importing
      && Object.keys(dirtyCells).length === 0, 15000);

  const days = useMemo(() => {
    const n = dayjs(`${month}-01`).daysInMonth();
    return Array.from({ length: n }, (_, i) => i + 1);
  }, [month]);

  const weeks = useMemo(() => {
    const firstWeekday = (dayjs(`${month}-01`).day() + 6) % 7; // 周一为一周第一天
    const cells: (number | null)[] = [...Array(firstWeekday).fill(null), ...days];
    while (cells.length % 7 !== 0) cells.push(null);
    const list: (number | null)[][] = [];
    for (let i = 0; i < cells.length; i += 7) list.push(cells.slice(i, i + 7));
    return list;
  }, [month, days]);

  const dateKey = (day: number) => `${month}-${String(day).padStart(2, '0')}`;

  const getCellFrom = (source: AttendanceResponse | null, g: GroupKey, empId: string, date: string): AttendanceCellData => {
    return source?.data?.[g]?.[empId]?.[date] || EMPTY_CELL;
  };

  const getCell = (empId: string, day: number) => getCellFrom(att, group, empId, dateKey(day));

  const groupData = att?.data?.[group] || {};
  const empIdsAll = useMemo(() => Object.keys(groupData).sort(), [groupData]);
  const names = att?.names || {};
  const existingGroups = useMemo(() => {
    const map: Record<string, AttendanceGroup> = {};
    (['mgmt', 'worker'] as GroupKey[]).forEach((g) => {
      Object.keys(att?.data?.[g] || {}).forEach((empId) => { map[empId] = g; });
    });
    return map;
  }, [att]);

  const standardHoursFor = (empId: string) => {
    const direct = (att?.std as any)?.[empId];
    if (direct !== undefined && direct !== null && direct !== '') return num(direct, 12);
    const g = existingGroups[empId] || group;
    return num((att?.std as any)?.[g], GROUP_META[g].defaultStd);
  };

  const stdForGroup = num((att?.std as any)?.[group], GROUP_META[group].defaultStd);
  const stdForEmp = (empId: string) => num((att?.std as any)?.[empId], stdForGroup);

  useEffect(() => {
    setStdInput(stdForGroup);
  }, [stdForGroup, group]);

  useEffect(() => {
    if (!today.startsWith(month)) {
      setWeekOffset(0);
      return;
    }
    const todayDay = dayjs(today).date();
    const firstWeekday = (dayjs(`${month}-01`).day() + 6) % 7;
    const idx = Math.floor((firstWeekday + todayDay - 1) / 7);
    setWeekOffset(Math.max(0, Math.min(idx, weeks.length - 1)));
  }, [today, month, weeks.length]);

  const roleOf = (empId: string) => att?.positions?.[empId] || (group === 'mgmt' ? '管理岗' : '注塑打击工');
  const teamOf = (empId: string) => att?.teams?.[empId] || '';
  const roleWithTeam = (empId: string) => {
    const role = roleOf(empId);
    const team = teamOf(empId);
    return team ? `${role}·${team}` : role;
  };
  const avatarColor = (key: string) => {
    let h = 0;
    for (let i = 0; i < key.length; i++) h = (h * 31 + key.charCodeAt(i)) & 0xffff;
    return AVATAR_COLORS[h % AVATAR_COLORS.length];
  };
  const weekdayOf = (day: number) => WEEKDAYS[dayjs(`${month}-${String(day).padStart(2, '0')}`).day()];

  const isAnomaly = (c: AttendanceCellData, std: number) => {
    if (c.manual) return false;
    if (!['present', 'late', 'early', 'off'].includes(c.status)) return false;
    const report = num(c.report);
    return Math.abs(report - std) > 0.001;
  };

  const hasAnomaly = (empId: string) => {
    const std = stdForEmp(empId);
    return days.some((d) => isAnomaly(getCell(empId, d), std));
  };

  const filteredEmpIds = useMemo(() => {
    const kw = search.trim().toLowerCase();
    return empIdsAll.filter((empId) => {
      const name = names[empId] || empId;
      if (kw && !`${name} ${empId}`.toLowerCase().includes(kw)) return false;
      if (empFilter === 'abnormal' && !hasAnomaly(empId)) return false;
      if (empFilter === 'missing') {
        const hasEmpty = days.some((d) => getCell(empId, d).status === 'empty');
        if (!hasEmpty) return false;
      }
      if (statusFilter !== 'all') {
        const matched = days.some((d) => getCell(empId, d).status === statusFilter);
        if (!matched) return false;
      }
      return true;
    });
  }, [empIdsAll, names, search, empFilter, statusFilter, days, att, group]); // eslint-disable-line react-hooks/exhaustive-deps

  const reportCount = useMemo(() => {
    let n = 0;
    empIdsAll.forEach((empId) => {
      days.forEach((d) => {
        if (num(getCellFrom(att, group, empId, dateKey(d)).report) > 0) n++;
      });
    });
    return n;
  }, [att, group, empIdsAll, days, month]); // eslint-disable-line react-hooks/exhaustive-deps

  const anomalyCount = useMemo(() => {
    let n = 0;
    empIdsAll.forEach((empId) => {
      const std = stdForEmp(empId);
      days.forEach((d) => {
        if (isAnomaly(getCellFrom(att, group, empId, dateKey(d)), std)) n++;
      });
    });
    return n;
  }, [att, group, empIdsAll, days, month, stdForGroup]); // eslint-disable-line react-hooks/exhaustive-deps

  const visibleDays = useMemo(() => {
    if (viewMode !== 'week') return days;
    const safeIdx = Math.max(0, Math.min(weekOffset, weeks.length - 1));
    return (weeks[safeIdx] || []).filter((d): d is number => d !== null);
  }, [viewMode, days, weeks, weekOffset]);

  const weekRangeLabel = useMemo(() => {
    if (!visibleDays.length) return '';
    return `${month}-${String(visibleDays[0]).padStart(2, '0')} ~ ${String(visibleDays[visibleDays.length - 1]).padStart(2, '0')}`;
  }, [visibleDays, month]);

  const updateLocalCell = (g: GroupKey, empId: string, date: string, next: AttendanceCellData) => {
    setAtt((prev) => {
      if (!prev) return prev;
      const copy: AttendanceResponse = { ...prev, data: { ...prev.data } };
      const gd = { ...(copy.data[g] || {}) };
      gd[empId] = { ...(gd[empId] || {}), [date]: next };
      copy.data[g] = gd;
      return copy;
    });
  };

  const cellKey = (g: GroupKey, empId: string, date: string) => `${g}|${empId}|${date}`;

  const applyCell = (
    g: GroupKey,
    empId: string,
    date: string,
    next: AttendanceCellData,
    opts: { success?: string; pushUndo?: boolean } = {},
  ) => {
    const prev = getCellFrom(att, g, empId, date);
    updateLocalCell(g, empId, date, next);
    if (opts.pushUndo !== false) {
      setUndoStack((s) => [...s.slice(-19), { group: g, empId, date, prev }]);
    }
    setDirtyCells((dirty) => ({
      ...dirty,
      [cellKey(g, empId, date)]: { group: g, empId, date, cell: next },
    }));
    if (opts.success) message.success(opts.success);
    return true;
  };

  const saveAll = async () => {
    if (!canEdit || savingAll) return;
    const entries = Object.values(dirtyCells);
    if (!entries.length) {
      message.info('当前没有需要保存的修改');
      return;
    }
    setSavingAll(true);
    try {
      const cells = entries.map(({ group: g, empId, date, cell }) => ({
        workerGroup: g,
        empId,
        empName: names[empId] || empId,
        date,
        status: cell.status,
        hours: num(cell.hours),
        report: num(cell.report),
        remark: cell.remark || '',
        orders: cell.orders || [],
        manual: !!cell.manual,
      }));
      const res = await api.put<any>('/attendance/cells', { month, cells });
      setAtt((prev) => (prev ? { ...prev, savedAt: res?.savedAt || prev.savedAt } : prev));
      setDirtyCells({});
      setUndoStack([]);
      message.success(`考勤已保存，共提交 ${entries.length} 处修改`);
    } catch {
      message.error('考勤保存失败，请检查网络后重试');
    } finally {
      setSavingAll(false);
    }
  };

  const quickToggle = async (empId: string, day: number) => {
    const date = dateKey(day);
    const prev = getCell(empId, day);
    const curIdx = QUICK_CYCLE.indexOf(prev.status);
    const nextStatus = QUICK_CYCLE[(curIdx + 1) % QUICK_CYCLE.length];
    const nextHours = nextStatus === 'present' ? DEFAULT_HOURS : 0;
    const next: AttendanceCellData = {
      ...prev,
      status: nextStatus,
      hours: nextHours,
      manual: true,
    };
    await applyCell(group, empId, date, next);
  };

  const openDrawer = (empId: string, day: number) => {
    const date = dateKey(day);
    const data = getCell(empId, day);
    setDrawer({ empId, date });
    setDraft({ status: data.status || 'empty', hours: num(data.hours), remark: data.remark || '' });
  };

  const closeDrawer = () => setDrawer(null);

  const handleCellClick = (e: React.MouseEvent, empId: string, day: number) => {
    e.stopPropagation();
    if (!canEdit || !quickMode) {
      openDrawer(empId, day);
      return;
    }
    if (clickTimer.current) window.clearTimeout(clickTimer.current);
    clickTimer.current = window.setTimeout(() => {
      clickTimer.current = null;
      quickToggle(empId, day);
    }, 220);
  };

  const handleCellDoubleClick = (e: React.MouseEvent, empId: string, day: number) => {
    e.stopPropagation();
    if (clickTimer.current) {
      window.clearTimeout(clickTimer.current);
      clickTimer.current = null;
    }
    openDrawer(empId, day);
  };

  const chooseDraftStatus = (status: string) => {
    if (!drawer) return;
    const hours = status === 'present' ? DEFAULT_HOURS : 0;
    setDraft((d) => ({ ...d, status, hours }));
  };

  const saveDraft = async () => {
    if (!drawer) return;
    const g = group;
    const cell = getCellFrom(att, g, drawer.empId, drawer.date);
    const next: AttendanceCellData = {
      ...cell,
      status: draft.status,
      hours: num(draft.hours),
      remark: (draft.remark || '').trim(),
      manual: true,
    };
    applyCell(g, drawer.empId, drawer.date, next);
    setDrawer(null);
    message.success('已修改，请点击“保存考勤”提交');
  };

  const clearDraft = async () => {
    if (!drawer) return;
    const g = group;
    const cell = getCellFrom(att, g, drawer.empId, drawer.date);
    const next: AttendanceCellData = {
      ...cell,
      status: 'empty',
      hours: 0,
      remark: '',
      manual: true,
    };
    applyCell(g, drawer.empId, drawer.date, next);
    setDrawer(null);
    message.success('该格已清空，请点击“保存考勤”提交');
  };

  const undoLast = async () => {
    if (!undoStack.length) return;
    const last = undoStack[undoStack.length - 1];
    setUndoStack((s) => s.slice(0, -1));
    updateLocalCell(last.group, last.empId, last.date, last.prev);
    setDirtyCells((dirty) => ({
      ...dirty,
      [cellKey(last.group, last.empId, last.date)]: {
        group: last.group, empId: last.empId, date: last.date, cell: last.prev,
      },
    }));
    message.success('已撤销上一步');
  };

  const saveStd = async () => {
    if (!canEdit) return;
    const value = num(stdInput, stdForGroup);
    if (value === stdForGroup) return;
    setSavingStd(true);
    try {
      await api.put('/attendance/std', { month, empId: group, workerGroup: group, stdHours: value });
      setAtt((prev) => {
        if (!prev) return prev;
        return { ...prev, std: { ...prev.std, [group]: value } };
      });
      message.success(`${GROUP_META[group].label}标准工时已更新为 ${value}h`, 1.5);
    } catch {
      setStdInput(stdForGroup);
      message.error('标准工时保存失败');
    } finally {
      setSavingStd(false);
    }
  };

  const openImport = async () => {
    const open = () => {
      setImportPreview(null);
      if (fileInputRef.current) fileInputRef.current.value = '';
      setImportOpen(true);
    };
    if (dirtyCount > 0) {
      await askLeave(
        '导入 Excel 前需要先放弃当前未保存的考勤修改，是否继续？',
        '放弃修改并继续',
        open,
      );
      return;
    }
    open();
  };

  const pickImportFile = () => {
    if (importParsing) return;
    fileInputRef.current?.click();
  };

  const handleImportFile = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    e.target.value = '';
    if (!file) return;
    if (!/\.(xlsx|xls|csv)$/i.test(file.name)) {
      message.warning('请选择 .xlsx / .xls / .csv 格式的考勤表');
      return;
    }
    setImportParsing(true);
    setImportPreview(null);
    try {
      const preview = await parseAttendanceWorkbook(file, {
        month,
        defaultGroup: group,
        names,
        existingGroups,
        getExistingCell: (g, empId, date) => getCellFrom(att, g, empId, date),
        getStd: standardHoursFor,
      });
      setImportPreview(preview);
      if (!preview.validCount) message.warning('没有可导入的有效数据，请查看校验提示');
    } catch (err: any) {
      message.error(err?.message || 'Excel 解析失败，请检查文件格式');
    } finally {
      setImportParsing(false);
    }
  };

  const confirmImport = async () => {
    if (!importPreview || !importPreview.cells.length) return;
    setImporting(true);
    try {
      const res = await api.post<any>('/attendance/import-excel', {
        month,
        fileName: importPreview.fileName,
        cells: importPreview.cells,
      });
      message.success(res?.message || `已导入 ${res?.imported ?? importPreview.cells.length} 人次考勤数据`);
      setImportOpen(false);
      setImportPreview(null);
      await load(month);
    } catch (err: any) {
      message.error(err?.message || '考勤 Excel 导入失败');
    } finally {
      setImporting(false);
    }
  };

  const downloadImportTemplate = () => {
    const header = ['日期', '工号', '姓名', '考勤组', '考勤状态', '出勤工时', '报工工时', '备注', '工单号', '产品名称'];
    const sheet = XLSX.utils.aoa_to_sheet([header]);
    sheet['!cols'] = [14, 12, 12, 18, 12, 10, 10, 22, 16, 24].map((wch) => ({ wch }));
    const notes = XLSX.utils.aoa_to_sheet([
      ['考勤 Excel 导入说明'],
      ['1. 第一行表头不要修改，至少填写日期、工号（或姓名）。'],
      ['2. 日期格式：YYYY-MM-DD，且日期必须在导入的月份内（当前月份：' + month + '）。'],
      ['3. 考勤组可填：管理技术支持岗 / 注塑打击工，留空按员工现有分组。'],
      ['4. 考勤状态可填：出勤、休息、外出、公出、事假、病假、迟到、早退、脱岗、旷工、未填，也可直接填 ✓ / 休 / 外 / 事 / 病 等简写。'],
      ['5. 出勤工时、报工工时填 0~24 的数字，可带 h；报工工时少于/高于标准工时系统会自动标记异常。'],
      ['6. 同一员工同一天有多条报工记录时可填多行，填写工单号、产品名称、报工工时，系统自动合并汇总报工工时。'],
    ]);
    notes['!cols'] = [{ wch: 110 }];
    const wb = XLSX.utils.book_new();
    XLSX.utils.book_append_sheet(wb, sheet, '考勤导入');
    XLSX.utils.book_append_sheet(wb, notes, '填写说明');
    XLSX.writeFile(wb, `考勤导入模板-${month}.xlsx`);
  };

  // 导出当前考勤组、当前月份的考勤明细到 Excel
  const exportAttendanceExcel = () => {
    const header = ['序号', '工号', '姓名', '岗位/班制', '考勤组', ...days.map((d) => `${d}日`), '出勤天数', '出勤工时', '报工工时', '报工异常次数'];
    const rows: any[][] = [];
    empIdsAll.forEach((empId, idx) => {
      const name = names[empId] || empId;
      const std = stdForEmp(empId);
      let presentDays = 0, totalHours = 0, totalReport = 0, anomalyCnt = 0;
      const dayValues = days.map((d) => {
        const c = getCellFrom(att, group, empId, dateKey(d));
        const meta = STATUS_META[c.status] || STATUS_META.empty;
        const h = num(c.hours), r = num(c.report);
        if (['present', 'late', 'early', 'off'].includes(c.status)) presentDays++;
        totalHours += h;
        totalReport += r;
        if (isAnomaly(c, std)) anomalyCnt++;
        const val = r > 0 ? r : h;
        if (!c.status || c.status === 'empty') return '';
        return `${meta.label}${val > 0 ? ` ${Number(val.toFixed(2))}h` : ''}`;
      });
      rows.push([idx + 1, empId, name, roleWithTeam(empId), GROUP_META[group]?.label || group, ...dayValues, presentDays, Number(totalHours.toFixed(2)), Number(totalReport.toFixed(2)), anomalyCnt]);
    });
    const sheet = XLSX.utils.aoa_to_sheet([header, ...rows]);
    sheet['!cols'] = [6, 12, 12, 16, 14, ...days.map(() => 12), 10, 10, 10, 12].map((wch) => ({ wch }));
    const wb = XLSX.utils.book_new();
    XLSX.utils.book_append_sheet(wb, sheet, '考勤明细');
    XLSX.writeFile(wb, `考勤明细-${GROUP_META[group]?.label || group}-${month}.xlsx`);
  };

  const openAnomalies = async () => {
    setAnomalyOpen(true);
    setAnomalyLoading(true);
    try {
      const list = await api.get<any[]>('/attendance/anomalies', { params: { month } });
      setAnomalies((list || []).filter((a: any) => groupData[a.empId]));
    } catch {
      setAnomalies([]);
    } finally {
      setAnomalyLoading(false);
    }
  };

  // 点击报工异常行：关闭抽屉并滚动到考勤表对应员工、对应日期的单元格并高亮
  const jumpToAnomaly = (r: any) => {
    if (!r?.empId || !r?.date) return;
    setAnomalyOpen(false);
    setSearch('');
    setStatusFilter('all');
    setEmpFilter('all');
    setViewMode('calendar');
    setJumpCell(`${r.empId}|${r.date}`);
    if (jumpTimer.current) window.clearTimeout(jumpTimer.current);
    window.setTimeout(() => {
      const cells = Array.from(document.querySelectorAll<HTMLElement>('.attp-table [data-att-emp]'));
      const el = cells.find((c) => c.dataset.attEmp === r.empId && c.dataset.attDate === r.date);
      el?.scrollIntoView({ behavior: 'smooth', block: 'center', inline: 'center' });
    }, 240);
    jumpTimer.current = window.setTimeout(() => setJumpCell(''), 2800);
  };

  const switchGroup = async (g: GroupKey) => {
    if (g === group) return;
    const applySwitch = async () => {
      setGroup(g);
      setSearch('');
      setStatusFilter('all');
      setEmpFilter('all');
      setUndoStack([]);
      setDrawer(null);
      if (dirtyCount > 0) await load(month);
    };
    if (dirtyCount > 0) {
      await askLeave(
        '切换后将丢失尚未保存的考勤修改，是否继续？',
        '放弃修改并切换',
        async () => { setDirtyCells({}); await applySwitch(); },
      );
      return;
    }
    await applySwitch();
  };

  const changeMonth = async (m: string) => {
    if (m === month) return;
    const applyMonth = async () => {
      setMonth(m);
      setUndoStack([]);
      setDrawer(null);
      await load(m);
    };
    if (dirtyCount > 0) {
      await askLeave(
        '切换月份后将丢失尚未保存的修改，是否继续？',
        '放弃修改并切换',
        async () => { setDirtyCells({}); await applyMonth(); },
      );
      return;
    }
    await applyMonth();
  };

  const refreshWithGuard = async () => {
    if (dirtyCount > 0) {
      await askLeave(
        '刷新将丢失尚未保存的考勤修改，是否继续？',
        '放弃修改并刷新',
        async () => { setDirtyCells({}); setUndoStack([]); await load(); },
      );
      return;
    }
    await load();
  };

  const renderCell = (empId: string, day: number) => {
    const date = dateKey(day);
    const c = getCell(empId, day);
    const meta = STATUS_META[c.status] || STATUS_META.empty;
    const std = stdForEmp(empId);
    const abnormal = isAnomaly(c, std);
    const dHours = num(c.report) > 0 ? num(c.report) : num(c.hours);
    const displayHours = ['present', 'late', 'early', 'off', 'official', 'away'].includes(c.status) && dHours > 0;

    const tipTitle = (
      <div className="attp-tip-body">
        <div className="attp-tip-head">
          <b>{names[empId] || empId}</b>
          <span>{dayjs(date).format('M月D日')} {weekdayOf(day)}</span>
        </div>
        <div className="attp-tip-line">考勤：{meta.label} · {num(c.hours)}h</div>
        <div className="attp-tip-line">报工工时：{num(c.report) > 0 ? `${num(c.report)}h` : '暂无记录'}</div>
        {c.remark ? <div className="attp-tip-line">备注：{c.remark}</div> : null}
        <div className="attp-tip-tip">单击快速切换 · 双击打开编辑</div>
      </div>
    );

    return (
      <Tooltip title={tipTitle} color="#414a54" overlayClassName="attp-tip" mouseEnterDelay={0.15}>
        <div
          className={`attp-cell attp-s-${c.status} ${abnormal ? 'is-anomaly' : ''} ${jumpCell === `${empId}|${date}` ? 'is-jump-target' : ''} ${canEdit ? '' : 'readonly'}`}
          data-att-emp={empId}
          data-att-date={date}
          onClick={(e) => handleCellClick(e, empId, day)}
          onDoubleClick={(e) => handleCellDoubleClick(e, empId, day)}
        >
          <span className={`attp-mark ${c.status === 'present' ? 'is-check' : ''}`}>
            {c.status === 'present' ? <CheckOutlined /> : meta.short}
          </span>
          {showHours && displayHours && <span className="attp-h">{dHours}h</span>}
          {abnormal && <i className="attp-anomaly-dot" />}
          {c.remark && <i className="attp-remark-mark" />}
        </div>
      </Tooltip>
    );
  };

  const dayColumns: any[] = visibleDays.map((day) => {
    const isWeekend = [0, 6].includes(dayjs(`${month}-${String(day).padStart(2, '0')}`).day());
    const isToday = today === `${month}-${String(day).padStart(2, '0')}`;
    return {
      title: (
        <div className={`attp-dayhead ${isToday ? 'today' : ''} ${isWeekend ? 'weekend' : ''}`}>
          <span className="attp-daynum">{day}</span>
          <span className="attp-dayweek">{weekdayOf(day).replace('周', '')}</span>
        </div>
      ),
      key: `day_${day}`,
      width: 52,
      align: 'center',
      onHeaderCell: () => ({
        className: `attp-day-th ${isWeekend ? 'weekend' : ''} ${isToday ? 'today' : ''}`,
        style: isToday ? { background: '#2f4d89' } : isWeekend ? { background: '#eaf0f9' } : undefined,
      }),
      onCell: () => ({
        className: `attp-day-td ${isWeekend ? 'weekend' : ''} ${isToday ? 'today' : ''}`,
        style: isToday ? { background: '#f1f5fc' } : isWeekend ? { background: '#f8fafd' } : undefined,
      }),
      render: (_: any, empId: string) => renderCell(empId, day),
    };
  });

  const columns: any[] = [
    {
      title: '序号',
      key: 'idx',
      width: 54,
      fixed: 'left',
      align: 'center',
      onHeaderCell: () => ({ className: 'attp-index-th' }),
      onCell: () => ({ className: 'attp-index-td' }),
      render: (_: any, __: string, idx: number) => <span className="attp-rowno">{idx + 1}</span>,
    },
    {
      title: '姓名 / 岗位 / 班制',
      key: 'emp',
      width: 150,
      fixed: 'left',
      onHeaderCell: () => ({ className: 'attp-name-th' }),
      onCell: () => ({ className: 'attp-name-td' }),
      render: (_: any, empId: string) => {
        const name = names[empId] || empId;
        return (
          <div className="attp-person">
            <span className="attp-avatar" style={{ background: avatarColor(empId) }}>{name.slice(0, 1)}</span>
            <div className="attp-person-text">
              <b>{name}</b>
              <span>{roleWithTeam(empId)}</span>
            </div>
          </div>
        );
      },
    },
    ...dayColumns,
  ];

  const dayAttendanceCount = (day: number) => {
    const date = dateKey(day);
    return filteredEmpIds.filter((empId) => {
      const c = getCellFrom(att, group, empId, date);
      return ['present', 'late', 'early'].includes(c.status);
    }).length;
  };

  const summaryRows = useMemo(() => {
    return filteredEmpIds.map((empId) => {
      const cells = days.map((d) => getCell(empId, d));
      const count = (...statuses: string[]) => cells.filter((c) => statuses.includes(c.status)).length;
      const std = stdForEmp(empId);
      const normalDays = cells.filter((c) => c.status === 'present' && !isAnomaly(c, std)).length;
      return {
        empId,
        name: names[empId] || empId,
        role: roleOf(empId),
        present: count('present'),
        rest: count('rest'),
        out: count('away', 'official'),
        leave: count('personal', 'sick'),
        lateEarly: count('late', 'early'),
        absent: count('off', 'absent'),
        empty: count('empty'),
        hours: cells.reduce((s, c) => s + num(c.hours), 0),
        report: cells.reduce((s, c) => s + num(c.report), 0),
        abnormal: cells.filter((c) => isAnomaly(c, std)).length,
        normalDays,
      };
    });
  }, [filteredEmpIds, days, att, group, names, stdForGroup]); // eslint-disable-line react-hooks/exhaustive-deps

  const drawerEmpId = drawer?.empId || '';
  const drawerCell = drawer ? getCellFrom(att, group, drawer.empId, drawer.date) : EMPTY_CELL;
  const drawerOrders: any[] = Array.isArray(drawerCell.orders) ? drawerCell.orders : [];
  const drawerReportTotal = drawerOrders.reduce((s, o) => s + num(o.hours), 0) || num(drawerCell.report);
  const drawerStd = drawer ? stdForEmp(drawer.empId) : stdForGroup;

  const renderDrawer = () => {
    if (!drawer) return null;
    const name = names[drawer.empId] || drawer.empId;
    const d = dayjs(drawer.date);
    const cellMeta = STATUS_META[draft.status] || STATUS_META.empty;

    return (
      <Modal
        open={!!drawer}
        onCancel={closeDrawer}
        width={520}
        centered
        closable={false}
        footer={null}
        className="attp-modal"
        rootClassName="attp-modal-root"
        styles={{
          content: { padding: 0, borderRadius: 18, overflow: 'hidden', background: '#f8f5ee' },
          header: { display: 'none' },
          body: { padding: 0, display: 'flex', flexDirection: 'column', background: '#f8f5ee', maxHeight: 'calc(100vh - 48px)' },
          footer: { display: 'none' },
        }}
      >
        <div className="attp-dhead">
          <span className="attp-davatar" style={{ background: avatarColor(drawer.empId) }}>{name.slice(0, 1)}</span>
          <div className="attp-dwho">
            <div className="attp-dname-row">
              <b>{name}</b>
              <span>{roleWithTeam(drawerEmpId)}</span>
            </div>
            <p>{d.format('M月D日')} {WEEKDAYS[d.day()]} · {d.format('YYYY年M月')} · {GROUP_META[group].label}</p>
          </div>
          <span className="attp-manual-tag">手动修改</span>
          <button type="button" className="attp-dclose" onClick={closeDrawer} aria-label="关闭"><CloseOutlined /></button>
        </div>

        <div className="attp-dbody">
          <div className="attp-dsec-head">
            <span>报工明细</span>
            <em>标准工时 {drawerStd}h</em>
          </div>
          <div className="attp-fb-card">
            <div className="attp-fb-top">
              <span>报工记录 · {drawerOrders.length} 条工单</span>
              <span className={`attp-fb-chip ${drawerReportTotal > 0 ? 'on' : ''}`}>
                <i />{drawerReportTotal > 0 ? `已报工 ${drawerReportTotal}h` : '暂无报工'}
              </span>
            </div>
            {drawerOrders.length > 0 ? drawerOrders.map((o: any, i: number) => (
              <div className="attp-order" key={`${o.no || i}`}>
                <div className="attp-order-main">
                  <b>{o.product || o.no || '报工工单'}</b>
                  <span>{o.no || `工单 ${i + 1}`}</span>
                </div>
                <em>{num(o.hours)}h</em>
              </div>
            )) : (
              <div className="attp-fb-empty">当天暂无报工记录</div>
            )}
          </div>

          <div className="attp-dsec-head">
            <span>考勤状态</span>
            <em>{cellMeta.hint}</em>
          </div>
          <div className="attp-status-grid">
            {STATUS_ORDER.map((key) => {
              const meta = STATUS_META[key];
              const selected = draft.status === key;
              return (
                <button
                  type="button"
                  key={key}
                  disabled={!canEdit}
                  className={`attp-stbtn ${selected ? 'sel' : ''}`}
                  onClick={() => chooseDraftStatus(key)}
                >
                  <span className={`attp-sticon attp-sicon-${key}`}>
                    {key === 'present' ? <CheckOutlined /> : meta.short}
                  </span>
                  <span>{meta.label}</span>
                </button>
              );
            })}
          </div>

          <div className="attp-dsec-head">
            <span>工时</span>
          </div>
          <div className="attp-hour-row">
            {HOUR_PRESETS.map((h) => (
              <button
                type="button"
                key={h}
                disabled={!canEdit}
                className={`attp-hour-chip ${num(draft.hours) === h ? 'sel' : ''}`}
                onClick={() => setDraft((x) => ({ ...x, hours: h }))}
              >
                {h}h
              </button>
            ))}
            <div className="attp-hour-custom">
              <span>自定义</span>
              <InputNumber
                min={0}
                max={24}
                step={1}
                disabled={!canEdit}
                value={draft.hours}
                onChange={(v) => setDraft((x) => ({ ...x, hours: num(v) }))}
                controls={false}
              />
              <span>h</span>
            </div>
          </div>

          <div className="attp-dsec-head">
            <span>备注（选填）</span>
            <em>{(draft.remark || '').length}/30</em>
          </div>
          <Input.TextArea
            className="attp-remark-input"
            rows={3}
            maxLength={30}
            disabled={!canEdit}
            value={draft.remark}
            placeholder="如：上午请假半天 / 补卡说明"
            onChange={(e) => setDraft((x) => ({ ...x, remark: e.target.value }))}
          />
        </div>

        <div className="attp-dfoot">
          <button type="button" className="attp-clear-btn" disabled={!canEdit || draftSaving} onClick={clearDraft}>
            <DeleteOutlined /> 清空该格
          </button>
          <div className="attp-dfoot-right">
            <button type="button" className="attp-cancel-btn" onClick={closeDrawer}>取消</button>
            <button type="button" className="attp-save-btn" disabled={!canEdit || draftSaving} onClick={saveDraft}>
              <CheckOutlined /> {draftSaving ? '保存中…' : '保存'}
            </button>
          </div>
        </div>
      </Modal>
    );
  };

  return (
    <div className="page-shell attp-page">
      <div className="attp-topbar">
        <div className="attp-group-tabs">
          {(['mgmt', 'worker'] as GroupKey[]).map((g) => {
            const cnt = Object.keys(att?.data?.[g] || {}).length;
            return (
              <button
                type="button"
                key={g}
                className={group === g ? 'active' : ''}
                onClick={() => switchGroup(g)}
              >
                <span>{GROUP_META[g].label}</span>
                <em>{cnt}</em>
              </button>
            );
          })}
        </div>
        <div className="attp-top-tools">
          <div className="attp-month-picker">
            <CalendarOutlined />
            <DatePicker
              picker="month"
              value={dayjs(`${month}-01`)}
              allowClear={false}
              format="YYYY年MM月"
              variant="borderless"
              inputReadOnly
              onChange={(d) => { if (d) changeMonth(d.format('YYYY-MM')); }}
            />
          </div>
          <Input
            className="attp-search"
            prefix={<SearchOutlined />}
            placeholder="搜索姓名 / 工号"
            allowClear
            value={search}
            onChange={(e) => setSearch(e.target.value)}
          />
          <Button icon={<SyncOutlined />} loading={syncLoading} disabled={!canEdit || syncLoading} onClick={syncFromReports} title="按本月已提交的注塑报工重算考勤和生产报表">
            同步报工
          </Button>
          <Button className="attp-save-all" type="primary" icon={<SaveOutlined />} loading={savingAll} disabled={!canEdit || !dirtyCount || savingAll} onClick={saveAll}>
            {dirtyCount ? `保存考勤（${dirtyCount}）` : '保存考勤'}
          </Button>
          <Button className="attp-refresh" shape="circle" icon={<ReloadOutlined />} loading={loading} onClick={refreshWithGuard} />
        </div>
      </div>

      <div className="attp-sync-bar">
        <div className="attp-sync-left">
          <span className="attp-sync-badge"><i />Excel导入 已校验</span>
          <span className="attp-sync-desc">
            最近导入 {att?.importLastSync || '—'} · 数据来源：考勤 Excel 表 · 校验规则：按标准工时比对报工工时
          </span>
        </div>
        <div className="attp-sync-right">
          <div className="attp-metric">
            <span>报工记录</span>
            <b>{reportCount}</b>
          </div>
          <button type="button" className="attp-metric attp-metric-warn" onClick={openAnomalies}>
            <span>报工异常</span>
            <b>{anomalyCount}</b>
            <RightOutlined />
          </button>
          <div className="attp-std-box">
            <span>标准工时</span>
            <InputNumber
              min={0}
              max={24}
              step={1}
              disabled={!canEdit || savingStd}
              value={stdInput}
              controls={false}
              onChange={(v) => setStdInput(num(v))}
              onBlur={saveStd}
              onPressEnter={(e) => (e.target as HTMLInputElement).blur()}
            />
          </div>
          <Button className="attp-sync-btn" type="primary" icon={<DownloadOutlined />} onClick={exportAttendanceExcel}>
            导出 Excel
          </Button>
          <input
            ref={fileInputRef}
            type="file"
            accept=".xlsx,.xls,.csv"
            style={{ display: 'none' }}
            onChange={handleImportFile}
          />
        </div>
      </div>

      <div className="attp-card">
        <div className="attp-card-head">
          <div className="attp-card-title">
            <h2>
              {GROUP_META[group].label} · 考勤明细
              {dirtyCount > 0 && <span className="attp-dirty-flag"><i />有未保存修改 · {dirtyCount} 处</span>}
            </h2>
            <p>
              {GROUP_META[group].label} {empIdsAll.length} 人 · {dayjs(`${month}-01`).format('YYYY年M月')} · 当前显示 {filteredEmpIds.length} 人 · 上次保存 {att?.savedAt || '—'}
            </p>
          </div>
          <div className="attp-head-controls">
            <label className="attp-toggle">
              <button
                type="button"
                className={`attp-switch ${quickMode ? 'on' : ''}`}
                onClick={() => setQuickMode((v) => !v)}
                aria-pressed={quickMode}
              ><i /></button>
              <span>快速改</span>
            </label>
            <label className="attp-toggle">
              <button
                type="button"
                className={`attp-switch ${showHours ? 'on' : ''}`}
                onClick={() => setShowHours((v) => !v)}
                aria-pressed={showHours}
              ><i /></button>
              <span>工时</span>
            </label>
            <Select
              className="attp-emp-filter"
              value={empFilter}
              onChange={setEmpFilter}
              options={[
                { value: 'all', label: '全部员工' },
                { value: 'abnormal', label: '仅异常员工' },
                { value: 'missing', label: '有未填员工' },
              ]}
            />
            <div className="attp-view-tabs">
              {([
                ['calendar', '日历明细'],
                ['week', '周视图'],
                ['summary', '汇总统计'],
              ] as [ViewMode, string][]).map(([key, label]) => (
                <button
                  type="button"
                  key={key}
                  className={viewMode === key ? 'active' : ''}
                  onClick={() => setViewMode(key)}
                >{label}</button>
              ))}
            </div>
          </div>
        </div>

        <div className="attp-toolbar">
          <div className="attp-status-filter">
            <span>考勤状态：</span>
            <Select
              variant="borderless"
              value={statusFilter}
              onChange={setStatusFilter}
              options={[
                { value: 'all', label: '全部' },
                ...STATUS_ORDER.map((key) => ({ value: key, label: STATUS_META[key].label })),
              ]}
            />
          </div>
          <span className="attp-hint"><InfoCircleOutlined /> 单击快速切换状态，双击打开编辑面板</span>
          <div className="attp-toolbar-right">
            {viewMode === 'week' && (
              <div className="attp-week-nav">
                <Button size="small" icon={<LeftOutlined />} disabled={weekOffset <= 0} onClick={() => setWeekOffset((v) => Math.max(0, v - 1))} />
                <span>{weekRangeLabel}</span>
                <Button size="small" icon={<RightOutlined />} disabled={weekOffset >= weeks.length - 1} onClick={() => setWeekOffset((v) => Math.min(weeks.length - 1, v + 1))} />
              </div>
            )}
            <Button
              className="attp-undo"
              icon={<UndoOutlined />}
              disabled={!undoStack.length}
              onClick={undoLast}
            >撤销</Button>
          </div>
        </div>

        <Spin spinning={loading}>
          {viewMode === 'summary' ? (
            <div className="attp-summary-wrap">
              <table className="attp-summary-table">
                <thead>
                  <tr>
                    <th>#</th>
                    <th>姓名 / 岗位</th>
                    <th>出勤</th>
                    <th>休息</th>
                    <th>外出 / 公出</th>
                    <th>事假 / 病假</th>
                    <th>迟到 / 早退</th>
                    <th>脱岗 / 旷工</th>
                    <th>未填</th>
                    <th>出勤工时</th>
                    <th>报工工时</th>
                    <th>报工异常</th>
                  </tr>
                </thead>
                <tbody>
                  {summaryRows.length === 0 ? (
                    <tr><td colSpan={12}><Empty description="暂无符合条件的员工" /></td></tr>
                  ) : summaryRows.map((r, i) => (
                    <tr key={r.empId}>
                      <td className="center">{i + 1}</td>
                      <td>
                        <div className="attp-person">
                          <span className="attp-avatar" style={{ background: avatarColor(r.empId) }}>{r.name.slice(0, 1)}</span>
                          <div className="attp-person-text"><b>{r.name}</b><span>{r.role}</span></div>
                        </div>
                      </td>
                      <td className="center"><span className="attp-sum-pill green">{r.present}</span></td>
                      <td className="center">{r.rest}</td>
                      <td className="center">{r.out}</td>
                      <td className="center">{r.leave}</td>
                      <td className="center">{r.lateEarly}</td>
                      <td className="center">{r.absent}</td>
                      <td className="center muted">{r.empty}</td>
                      <td className="center"><b>{r.hours}h</b></td>
                      <td className="center">{r.report}h</td>
                      <td className="center">
                        <span className={`attp-sum-pill ${r.abnormal > 0 ? 'warn' : 'ok'}`}>{r.abnormal > 0 ? `${r.abnormal} 次` : '正常'}</span>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : (
            <Table<string>
              className="attp-table"
              rowKey={(empId) => empId}
              size="small"
              bordered={false}
              pagination={false}
              dataSource={filteredEmpIds}
              locale={{ emptyText: <Empty description="没有符合条件的员工，试试切换筛选条件" /> }}
              scroll={{ x: 54 + 150 + visibleDays.length * 52, y: 'calc(100vh - 430px)' }}
              columns={columns}
              rowClassName={() => 'attp-row'}
              summary={() => (
                <Table.Summary fixed>
                  <Table.Summary.Row className="attp-sum-row">
                    <Table.Summary.Cell index={0} colSpan={2} className="attp-sum-label">
                      合计 {filteredEmpIds.length} 人 · 每日出勤人数
                    </Table.Summary.Cell>
                    {visibleDays.map((day, i) => (
                      <Table.Summary.Cell key={day} index={i + 2} align="center">
                        {dayAttendanceCount(day) || '—'}
                      </Table.Summary.Cell>
                    ))}
                  </Table.Summary.Row>
                </Table.Summary>
              )}
            />
          )}
        </Spin>

        <div className="attp-legend">
          {STATUS_ORDER.map((key) => (
            <span className="attp-legend-item" key={key}>
              <i className={`attp-swatch attp-s-${key}`}>{key === 'present' ? '✓' : STATUS_META[key].short}</i>
              {STATUS_META[key].label}
            </span>
          ))}
          <span className="attp-legend-note">单元格数值：出勤工时 · 右上角小点表示报工异常或备注 · 修改后请点击“保存考勤”提交</span>
        </div>
      </div>

      {renderDrawer()}

      <Drawer
        title={`报工异常 · ${GROUP_META[group].label} · ${month}`}
        open={anomalyOpen}
        onClose={() => setAnomalyOpen(false)}
        width={760}
        className="attp-anomaly-drawer"
      >
        <div className="attp-anomaly-tip">
          判定口径：出勤 / 迟到 / 早退 / 脱岗状态下，报工 0h 为“应报未报”，低于标准工时为“工时不足”，高于标准工时为“超额报工”。<br />
          点击任意一行可跳转到考勤表中对应的员工、日期位置。
        </div>
        <Table
          rowKey={(r: any) => `${r.empId}-${r.date}-${r.type}`}
          size="small"
          loading={anomalyLoading}
          dataSource={anomalies}
          pagination={{ pageSize: 12, size: 'small' }}
          locale={{ emptyText: <Empty description="本月暂无报工异常" /> }}
          onRow={(r: any) => ({
            onClick: () => jumpToAnomaly(r),
            style: { cursor: 'pointer' },
            title: '点击跳转到对应考勤位置',
          })}
          columns={[
            { title: '日期', dataIndex: 'date', width: 100 },
            { title: '工号', dataIndex: 'empId', width: 84 },
            { title: '姓名', dataIndex: 'empName', width: 90 },
            {
              title: '异常类型', dataIndex: 'type', width: 104,
              render: (v) => <Tag color={v === '应报未报' ? 'red' : v === '工时不足' ? 'orange' : 'blue'}>{v}</Tag>,
            },
            { title: '状态', dataIndex: 'status', width: 76, render: (v) => STATUS_META[v]?.label || v },
            { title: '标准工时', dataIndex: 'stdHours', width: 84, align: 'right', render: (v) => `${v}h` },
            { title: '报工工时', dataIndex: 'reportHours', width: 84, align: 'right', render: (v) => `${v}h` },
          ]}
        />
      </Drawer>

      <Modal
        open={importOpen}
        onCancel={() => { if (!importing && !importParsing) { setImportOpen(false); setImportPreview(null); } }}
        width={940}
        centered
        footer={null}
        closable={!importing}
        className="attp-import-modal"
        rootClassName="attp-import-root"
        title={(
          <div className="attp-import-title">
            <span className="attp-import-title-icon"><FileExcelOutlined /></span>
            <div>
              <b>导入考勤 Excel</b>
              <p>{GROUP_META[group].label} · {month} · 自动校验并汇总报工工时</p>
            </div>
          </div>
        )}
      >
        <div className="attp-import-body">
          <div className="attp-import-tip">
            表头支持：日期、工号、姓名、考勤组、考勤状态、出勤工时、报工工时、备注、工单号、产品名称。
            日期填写 YYYY-MM-DD；同一员工同一天多条报工记录可填多行，系统会自动合并工时并按标准工时校验异常。
          </div>
          <div className="attp-import-actions">
            <Button icon={<DownloadOutlined />} onClick={downloadImportTemplate}>下载模板</Button>
            <Button type="primary" icon={<FileExcelOutlined />} loading={importParsing} onClick={pickImportFile}>
              选择 Excel 文件
            </Button>
            {importPreview && (
              <span className="attp-import-file">
                <FileExcelOutlined /> {importPreview.fileName}
              </span>
            )}
          </div>

          {importPreview ? (
            <>
              <div className="attp-import-stats">
                <div><span>解析数据行</span><b>{importPreview.rawRowCount}</b></div>
                <div><span>有效人次</span><b>{importPreview.validCount}</b></div>
                <div className={importPreview.anomalyCount ? 'warn' : ''}><span>报工异常</span><b>{importPreview.anomalyCount}</b></div>
                <div className={importPreview.errorCount ? 'bad' : ''}><span>无效行</span><b>{importPreview.errorCount}</b></div>
                <div><span>汇总范围</span><b>{importPreview.employees} 人 / {importPreview.dates} 天</b></div>
              </div>
              <Table
                className="attp-import-table"
                rowKey="key"
                size="small"
                dataSource={importPreview.rows}
                pagination={{ pageSize: 8, size: 'small', showTotal: (t) => `共 ${t} 人次` }}
                scroll={{ y: 300 }}
                locale={{ emptyText: <Empty description="没有解析到数据行" /> }}
                columns={[
                  { title: '日期', dataIndex: 'date', width: 104 },
                  { title: '工号', dataIndex: 'empId', width: 86 },
                  { title: '姓名', dataIndex: 'empName', width: 86 },
                  {
                    title: '考勤组', dataIndex: 'workerGroup', width: 86,
                    render: (v: GroupKey) => GROUP_META[v]?.short || v,
                  },
                  { title: '考勤状态', dataIndex: 'statusLabel', width: 82 },
                  { title: '出勤工时', dataIndex: 'hours', width: 82, align: 'right', render: (v: number) => `${v}h` },
                  { title: '报工工时', dataIndex: 'report', width: 82, align: 'right', render: (v: number) => `${v}h` },
                  {
                    title: '校验结果', key: 'result', width: 190,
                    render: (_: any, r: any) => {
                      if (!r.valid) return <Tag color="red">无效：{r.issue}</Tag>;
                      if (r.anomaly) return <Tag color={r.anomaly === '应报未报' ? 'red' : r.anomaly === '工时不足' ? 'orange' : 'blue'}>{r.anomaly}</Tag>;
                      return <Tag color="green">校验通过</Tag>;
                    },
                  },
                ]}
              />
            </>
          ) : (
            <div className="attp-import-empty">
              <FileExcelOutlined />
              <b>{importParsing ? '正在解析 Excel…' : '选择考勤 Excel 文件后，将在此预览校验结果'}</b>
              <span>支持 .xlsx / .xls / .csv，建议先下载模板按格式填写</span>
            </div>
          )}
        </div>
        <div className="attp-import-footer">
          <Button
            disabled={importing || importParsing}
            onClick={() => { setImportOpen(false); setImportPreview(null); }}
          >取消</Button>
          <Button
            type="primary"
            loading={importing}
            disabled={!importPreview || !importPreview.cells.length || importParsing}
            onClick={confirmImport}
          >
            确认导入{importPreview?.cells.length ? `（${importPreview.cells.length} 人次）` : ''}
          </Button>
        </div>
      </Modal>

      <Modal
        open={!!leavePrompt}
        onCancel={cancelLeave}
        width={468}
        centered
        closable={false}
        footer={null}
        maskClosable={false}
        className="attp-leave-modal"
        rootClassName="attp-modal-root attp-leave-root"
      >
        <div className="attp-leave-box">
          <div className="attp-leave-icon"><WarningOutlined /></div>
          <h3>当前考勤有未保存的修改</h3>
          <p>{leavePrompt?.text || '离开页面将丢失尚未保存的考勤修改，是否继续离开？'}</p>
          <div className="attp-leave-actions">
            <button type="button" className="attp-leave-cancel" onClick={cancelLeave}>取消</button>
            <button type="button" className="attp-leave-confirm" onClick={confirmLeave}>{leavePrompt?.confirmText || '放弃修改并离开'}</button>
          </div>
        </div>
      </Modal>
    </div>
  );
}