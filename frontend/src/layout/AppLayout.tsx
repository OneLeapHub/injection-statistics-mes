import { beijingToday } from '../beijingDate';
import React, { useEffect, useState } from 'react';
import { Layout, Menu, Dropdown, Avatar, Tag, Space, Button, Grid, message } from 'antd';
import {
  DashboardOutlined, ScheduleOutlined, ProjectOutlined, BarChartOutlined,
  FormOutlined, CalendarOutlined, ProfileOutlined, DatabaseOutlined,
  SettingOutlined, LogoutOutlined, MenuFoldOutlined, MenuUnfoldOutlined, UserOutlined,
  FileTextOutlined, CheckOutlined, DownOutlined, MobileOutlined,
} from '@ant-design/icons';
import { Outlet, useLocation, useNavigate } from 'react-router-dom';
import { useAuth, ROLE_LABEL } from '../auth';
import { api } from '../api/client';
import { useIsMobile, setViewMode } from '../mobile/useIsMobile';
import MobileShell from '../mobile/MobileShell';
import { confirmNavigation } from '../utils/navigationGuard';
import { currentH5Href } from '../mobile/h5Path';
import ScrollNav from '../components/ScrollNav';

const { Header, Sider, Content } = Layout;
const { useBreakpoint } = Grid;

export default function AppLayout() {
  const isMobile = useIsMobile();
  if (isMobile) return <MobileShell />;
  return <DesktopLayout />;
}

const SWITCHABLE_ROLES = ['SUPERVISOR', 'STAT', 'MANAGER', 'ADMIN', 'SALES', 'EMPLOYEE'];

function DesktopLayout() {
  const { user, actualRole, role, switchRole, logout, hasRole } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  const screens = useBreakpoint();
  const [collapsed, setCollapsed] = useState(false);
  const [today, setToday] = useState(beijingToday());
  const [openKeys, setOpenKeys] = useState<string[]>(['report-group']);

  useEffect(() => {
    api.get('/bootstrap').then((d: any) => d?.today && setToday(d.today)).catch(() => undefined);
  }, []);

  useEffect(() => {
    if (screens.lg === false) setCollapsed(true);
  }, [screens.lg]);

  useEffect(() => {
    if (location.pathname === '/reports' || location.pathname === '/worklogs' || (location.pathname === '/injection-reports' && hasRole('STAT'))) {
      setOpenKeys((keys) => (keys.includes('report-group') ? keys : [...keys, 'report-group']));
    }
  }, [location.pathname]);

  const canStat = hasRole('STAT', 'ADMIN');
  const isEmployee = hasRole('EMPLOYEE');
  const isManager = hasRole('MANAGER');
  const isSales = hasRole('SALES');
  const dashboardItem = { key: '/dashboard', icon: <DashboardOutlined />, label: '工作台' };
  const reportItem = canStat
    ? {
        key: 'report-group',
        icon: <BarChartOutlined />,
        label: '生产报表',
        onTitleClick: async () => {
          if (location.pathname === '/reports') return;
          if (await confirmNavigation()) navigate('/reports');
        },
        children: [
          { key: '/worklogs', icon: <FormOutlined />, label: '报工记录' },
          ...(hasRole('STAT') ? [
            { key: '/injection-reports', icon: <FileTextOutlined />, label: '注塑车间工作明细' },
          ] : []),
        ],
      }
    : { key: '/reports', icon: <BarChartOutlined />, label: '生产报表' };
  const planItem = { key: '/plans', icon: <ScheduleOutlined />, label: '生产计划' };
  const planningItems = hasRole('SUPERVISOR', 'ADMIN')
    ? [{ key: '/planning', icon: <ProjectOutlined />, label: '排产编制' }]
    : [];
  const archiveItem = { key: '/archives', icon: <DatabaseOutlined />, label: '基础档案' };
  const menuItems: any[] = isSales ? [
    { key: '/reports', icon: <BarChartOutlined />, label: '生产报表' },
  ] : isEmployee ? [
    { key: '/employee', icon: <FormOutlined />, label: '注塑报工' },
  ] : isManager ? [
    { key: '/injection-reports', icon: <FileTextOutlined />, label: '注塑报工管理' },
  ] : hasRole('SUPERVISOR') ? [
    // 车间主管端菜单顺序：生产计划 → 排产编制 → 生产报表 → 基础档案
    dashboardItem,
    planItem,
    ...planningItems,
    reportItem,
    archiveItem,
  ] : [
    dashboardItem,
    reportItem,
    ...(canStat ? [
      { key: '/attendance', icon: <CalendarOutlined />, label: '考勤管理' },
      { key: '/orders', icon: <ProfileOutlined />, label: '工单管理' },
    ] : []),
    ...(hasRole('ADMIN') ? [
      { key: '/injection-reports', icon: <FileTextOutlined />, label: '注塑报工管理' },
    ] : []),
    planItem,
    ...planningItems,
    archiveItem,
    ...(hasRole('ADMIN') ? [
      { type: 'divider' as const },
      { key: '/admin', icon: <SettingOutlined />, label: '系统管理' },
    ] : []),
  ];
  const selectedKeys = location.pathname === '/reports'
    ? ['report-group']
    : [location.pathname];
  const canSwitchRole = actualRole === 'ADMIN';
  const roleLabel = ROLE_LABEL[role] || role;
  const roleTagStyle = role === 'STAT'
    ? { background: '#e9f8f1', color: '#168064' }
    : role === 'ADMIN'
      ? { background: '#f1ebff', color: '#7b4ce0' }
      : role === 'SUPERVISOR'
        ? { background: '#eaf2ff', color: '#2f6fe4' }
        : role === 'SALES'
          ? { background: '#fff2e2', color: '#b96814' }
          : { background: '#eef1ff', color: '#5563e8' };

  const switchRoleView = async (nextRole: string) => {
    if (!canSwitchRole || nextRole === role) return;
    if (!(await confirmNavigation())) return;
    switchRole(nextRole);
    message.success(`已切换为「${ROLE_LABEL[nextRole] || nextRole}」视角`);
    const home = nextRole === 'MANAGER'
      ? '/injection-reports'
      : nextRole === 'SALES'
        ? '/reports'
        : nextRole === 'EMPLOYEE'
          ? '/employee'
          : '/dashboard';
    navigate(home, { replace: true });
  };

  return (
    <Layout style={{ minHeight: '100vh' }}>
      <Sider
        collapsible
        collapsed={collapsed}
        trigger={null}
        breakpoint="lg"
        collapsedWidth={0}
        width={232}
        onBreakpoint={(broken) => setCollapsed(broken)}
        style={{ position: 'sticky', top: 0, height: '100vh', zIndex: 20, background: '#fbfcff', borderRight: '1px solid #edf0f7' }}
      >
        <div style={{ height: 68, display: 'flex', alignItems: 'center', gap: 11, padding: '0 20px', color: '#1c2842', borderBottom: '1px solid #edf0f7' }}>
          <div style={{ width: 36, height: 36, borderRadius: 11, background: 'linear-gradient(135deg,#5b6cff,#9b5cff)', display: 'grid', placeItems: 'center', fontWeight: 800, fontSize: 16, color: '#fff', boxShadow: '0 6px 14px rgba(99,102,241,.26)' }}>塑</div>
          {!collapsed && (
            <div>
              <div style={{ fontSize: 17, fontWeight: 800, lineHeight: '21px', letterSpacing: .3 }}>注塑车间生产管理</div>
              <div style={{ fontSize: 11.5, color: '#8d97ae', letterSpacing: .2, marginTop: 1 }}>注塑车间生产管理</div>
            </div>
          )}
        </div>
        <Menu
          theme="light"
          mode="inline"
          selectedKeys={selectedKeys}
          openKeys={openKeys}
          onOpenChange={(keys) => setOpenKeys(keys as string[])}
          items={menuItems}
          onClick={async ({ key }) => {
            if (key === location.pathname) return;
            if (await confirmNavigation()) navigate(key);
          }}
          style={{ borderInlineEnd: 0, marginTop: 12, padding: '0 10px', background: 'transparent' }}
        />
        <div style={{ position: 'absolute', bottom: 14, left: 0, right: 0, textAlign: 'center', color: '#a5aec1', fontSize: 11 }}>
          {collapsed ? 'v1.0.0' : '注塑车间生产管理 v1.0.0'}
        </div>
      </Sider>
      <Layout>
        <Header style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', borderBottom: '1px solid #edf0f7', position: 'sticky', top: 0, zIndex: 15, background: 'rgba(255,255,255,.80)', backdropFilter: 'blur(18px)', height: 68, lineHeight: '68px' }}>
          <Space size={10}>
            <Button
              type="text"
              icon={collapsed ? <MenuUnfoldOutlined /> : <MenuFoldOutlined />}
              onClick={() => setCollapsed(!collapsed)}
              style={{ color: '#65718a' }}
            />
            <span style={{ fontWeight: 700, color: '#1d2842', fontSize: 16 }}>注塑车间生产管理系统</span>
            <Tag style={{ marginInlineStart: 4, background: '#f0f2ff', color: '#5a5ee8', border: 'none', borderRadius: 999, paddingInline: 10 }}>业务日期 {today}</Tag>
          </Space>
          <Space size={12}>
            <span style={{ color: '#8590a6', fontSize: 13 }} className="hide-mobile">{user?.department}</span>
            <Dropdown
              trigger={['click']}
              menu={{
                items: [
                  { key: 'role', label: `当前视角：${roleLabel}${canSwitchRole && role !== 'ADMIN' ? '（系统管理员）' : ''}`, disabled: true },
                  ...(canSwitchRole ? [
                    { type: 'divider' as const },
                    { key: 'switch-title', label: '切换角色视角', disabled: true },
                    ...SWITCHABLE_ROLES.map((r) => ({
                      key: `switch-${r}`,
                      label: ROLE_LABEL[r] || r,
                      icon: r === role ? <CheckOutlined /> : undefined,
                    })),
                  ] : []),
                  { type: 'divider' as const },
                  { key: 'mobile', icon: <MobileOutlined />, label: '移动端' },
                  { type: 'divider' as const },
                  { key: 'logout', icon: <LogoutOutlined />, label: '退出登录', onClick: async () => { if (await confirmNavigation()) { logout(); navigate('/login'); } } },
                ],
                onClick: ({ key }) => {
                  if (key.startsWith('switch-')) switchRoleView(key.slice('switch-'.length));
                  if (key === 'mobile') {
                    confirmNavigation().then((ok) => {
                      if (!ok) return;
                      setViewMode('mobile');
                      message.success('已切换到移动端');
                      window.location.assign(currentH5Href());
                    });
                  }
                },
              }}
            >
              <Space style={{ cursor: 'pointer' }}>
                <Avatar size={32} style={{ background: 'linear-gradient(135deg,#5b6cff,#9b5cff)', boxShadow: '0 4px 10px rgba(99,102,241,.22)' }} icon={<UserOutlined />} />
                <span style={{ fontWeight: 600, fontSize: 14, color: '#26324c' }}>{user?.displayName}</span>
                {canSwitchRole ? (
                  <Tag
                    title="点击切换角色视角"
                    style={{ ...roleTagStyle, marginInlineEnd: 0, borderRadius: 999, border: 'none', cursor: 'pointer', userSelect: 'none' }}
                  >
                    {roleLabel} <DownOutlined style={{ fontSize: 10 }} />
                  </Tag>
                ) : (
                  <Tag style={{ ...roleTagStyle, marginInlineEnd: 0, borderRadius: 999, border: 'none' }}>
                    {roleLabel}
                  </Tag>
                )}
              </Space>
            </Dropdown>
          </Space>
        </Header>
        <Content>
          <Outlet />
          <ScrollNav />
        </Content>
      </Layout>
    </Layout>
  );
}