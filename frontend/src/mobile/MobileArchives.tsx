import React, { useEffect, useState } from 'react';
import { Spin, Input, message, Modal, Form, Button } from 'antd';
import { SearchOutlined, SyncOutlined, ReloadOutlined, DatabaseOutlined, RightOutlined, EditOutlined } from '@ant-design/icons';
import { api } from '../api/client';
import { useAuth } from '../auth';
import type { ArchiveItem } from '../types';
import { fmtDateTime } from '../utils/format';
import { archiveDetailRows, isInjectionFeishuPerson } from '../utils/archive';
import { Drawer } from 'antd';

const SEGMENTS = [
  { key: 'person', label: '人员', nameField: 'name', subFields: ['position', 'team', 'status'] },
  { key: 'product', label: '物料', nameField: 'name', subFields: ['spec', 'mold', 'status'] },
  { key: 'equipment', label: '设备', nameField: 'name', subFields: ['weight', 'manufacturer', 'status'] },
];

export default function MobileArchives() {
  const { hasRole, role } = useAuth();
  const canSync = hasRole('SUPERVISOR', 'ADMIN');
  const canEdit = role === 'ADMIN';
  const [seg, setSeg] = useState('person');
  const [keyword, setKeyword] = useState('');
  const [rows, setRows] = useState<ArchiveItem[]>([]);
  const [loading, setLoading] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const [detail, setDetail] = useState<ArchiveItem | null>(null);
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
      setDetail({ ...editing, ...values });
      setEditing(null);
      await load('person', keyword);
    } catch (e: any) {
      if (e?.errorFields) return;
      message.error(e?.message || '档案更新失败');
    } finally {
      setSaving(false);
    }
  };

  const config = SEGMENTS.find((s) => s.key === seg) || SEGMENTS[0];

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
      ? '同步后只保留注塑一部、注塑二部的飞书通讯录账号，演示人员、平台账号和其他部门档案会被清理。是否继续？'
      : seg === 'product'
        ? '将从金蝶工单重新汇总物料档案，旧的演示或失效物料档案会被清理。是否继续？'
        : `将重新同步${config.label}档案，已有记录会按来源更新。是否继续？`;
    Modal.confirm({
      title: `确认同步${config.label}档案？`,
      content: tip,
      okText: '开始同步',
      cancelText: '取消',
      onOk: async () => {
        setSyncing(true);
        try {
          const res = await api.post<any>('/archives/sync', undefined, { params: { type: seg } });
          message.success(res?.message || '档案同步完成', 5);
          await load(seg, keyword);
        } finally {
          setSyncing(false);
        }
      },
    });
  };

  const display = (v: any) => {
    if (v === null || v === undefined || v === '') return '—';
    if (typeof v === 'string' && /^\d{4}-\d{2}-\d{2}T/.test(v)) return fmtDateTime(v);
    return String(v);
  };

  const emptyText = seg === 'person'
    ? '暂无注塑车间人员档案'
    : `暂无${config.label}档案`;

  return (
    <div className="m-page">
      <div className="m-page-head">
        <div>
          <h1>基础档案</h1>
          <p>{config.label}档案 · 共 {rows.length} 条</p>
        </div>
        <button type="button" className="m-icon-btn" onClick={() => load()}><ReloadOutlined /></button>
      </div>

      <div className="m-pill-filter">
        {SEGMENTS.map((s) => (
          <button
            key={s.key}
            type="button"
            className={seg === s.key ? 'active' : ''}
            onClick={() => {
              if (s.key === seg) return;
              setSeg(s.key);
              setKeyword('');
            }}
          >
            {s.label}
          </button>
        ))}
      </div>

      <div className="m-search-row">
        <div className="m-search-input">
          <SearchOutlined />
          <input
            value={keyword}
            onChange={(e) => {
              const v = e.target.value;
              setKeyword(v);
              if (!v.trim()) load(seg, '');
            }}
            onKeyDown={(e) => { if (e.key === 'Enter') load(seg, keyword); }}
            placeholder={`搜索${config.label}档案`}
          />
        </div>
        <button type="button" className="m-icon-btn" onClick={() => load(seg, keyword)}><SearchOutlined /></button>
      </div>

      {canSync && (
        <div className="m-toolbar-row">
          <button type="button" className="m-soft-btn" disabled={syncing} onClick={doSync}>
            <SyncOutlined spin={syncing} /> 同步{config.label}档案
          </button>
        </div>
      )}

      <Spin spinning={loading}>
        {rows.length === 0 ? (
          <div className="m-empty">
            <div className="m-empty-icon"><DatabaseOutlined /></div>
            <div className="m-empty-title">{emptyText}</div>
            <div className="m-empty-desc">
              {seg === 'person'
                ? '点击「同步人员档案」拉取注塑一部、注塑二部飞书账号'
                : '可更换关键词或点击同步档案数据'}
            </div>
          </div>
        ) : (
          <div className="m-card-list">
            {rows.map((r) => {
              const title = r[config.nameField] || r.name || r.id || '未命名';
              return (
                <button type="button" className="m-archive-card" key={`${seg}-${r.id || title}`} onClick={() => setDetail(r)}>
                  <div className="m-archive-icon">{(config.label || '档').slice(0, 1)}</div>
                  <div className="m-archive-body">
                    <b>{display(title)}</b>
                    <span>
                      {config.subFields.map((f) => r[f] !== undefined && r[f] !== '' ? display(r[f]) : null).filter(Boolean).join(' · ') || r.id}
                    </span>
                  </div>
                  <RightOutlined className="m-shortcut-arrow" />
                </button>
              );
            })}
          </div>
        )}
      </Spin>

      <Drawer
        open={!!detail}
        onClose={() => setDetail(null)}
        placement="bottom"
        height="72%"
        title={`${config.label}档案详情`}
        className="m-drawer"
      >
        {detail && (
          <>
            {canEdit && seg === 'person' && (
              <div style={{ marginBottom: 12 }}>
                <Button type="primary" block icon={<EditOutlined />} onClick={() => setEditing(detail)}>编辑人员档案</Button>
              </div>
            )}
            <div className="m-detail-list">
              {archiveDetailRows(seg, detail).map((row) => (
                <div className="m-detail-row" key={row.key}>
                  <span>{row.label}</span>
                  <b>{display(row.value)}</b>
                </div>
              ))}
            </div>
          </>
        )}
      </Drawer>

      <Modal
        title={`编辑人员档案 · ${editing?.name || ''}`}
        open={!!editing}
        onCancel={() => setEditing(null)}
        onOk={submitEdit}
        okText="保存"
        cancelText="取消"
        confirmLoading={saving}
        forceRender
        width="94%"
      >
        <Form form={form} layout="vertical">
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
            <Input placeholder="请输入状态" />
          </Form.Item>
          <Form.Item name="email" label="邮箱">
            <Input placeholder="请输入邮箱" />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
}