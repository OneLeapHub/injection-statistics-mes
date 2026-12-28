import React, { createContext, useContext, useMemo, useState } from 'react';
import { TOKEN_KEY, USER_KEY, api } from './api/client';
import type { LoginResult, User } from './types';

interface AuthContextValue {
  user: User | null;
  /** 登录账号的真实角色（系统管理员切换角色视角时不变） */
  actualRole: string;
  /** 当前生效角色（仅系统管理员可在顶部切换视角） */
  role: string;
  switchRole: (role: string) => void;
  token: string | null;
  login: (result: LoginResult) => void;
  logout: () => void;
  hasRole: (...roles: string[]) => boolean;
}

const VIEW_ROLE_KEY = 'injection_statistics_mes_view_role';

const AuthContext = createContext<AuthContextValue | null>(null);

function readUser(): User | null {
  try {
    const raw = localStorage.getItem(USER_KEY);
    return raw ? JSON.parse(raw) : null;
  } catch {
    return null;
  }
}

export function AuthProvider({ children }: { children: React.ReactNode }) {
  const [user, setUser] = useState<User | null>(readUser);
  const [token, setToken] = useState<string | null>(() => localStorage.getItem(TOKEN_KEY));
  const [viewRole, setViewRole] = useState<string | null>(() => {
    try {
      const storedUser = readUser();
      const raw = sessionStorage.getItem(VIEW_ROLE_KEY) || '';
      return storedUser?.role === 'ADMIN' && raw ? raw : null;
    } catch {
      return null;
    }
  });

  const login = (result: LoginResult) => {
    localStorage.setItem(TOKEN_KEY, result.token);
    localStorage.setItem(USER_KEY, JSON.stringify(result.user));
    try { sessionStorage.removeItem(VIEW_ROLE_KEY); } catch { /* ignore */ }
    setViewRole(null);
    setToken(result.token);
    setUser(result.user);
  };

  const logout = () => {
    api.post('/auth/logout').catch(() => undefined);
    localStorage.removeItem(TOKEN_KEY);
    localStorage.removeItem(USER_KEY);
    try {
      sessionStorage.removeItem('feishuAutoTried');
      sessionStorage.removeItem(VIEW_ROLE_KEY);
    } catch { /* ignore */ }
    setViewRole(null);
    setToken(null);
    setUser(null);
  };

  const actualRole = user?.role || '';
  const role = actualRole === 'ADMIN' && viewRole ? viewRole : actualRole;

  const switchRole = (nextRole: string) => {
    if (!user || user.role !== 'ADMIN') return;
    if (!nextRole || nextRole === 'ADMIN') {
      setViewRole(null);
      try { sessionStorage.removeItem(VIEW_ROLE_KEY); } catch { /* ignore */ }
      return;
    }
    setViewRole(nextRole);
    try { sessionStorage.setItem(VIEW_ROLE_KEY, nextRole); } catch { /* ignore */ }
  };

  const effectiveUser = useMemo<User | null>(() => {
    if (!user) return null;
    return { ...user, role: (role || user.role) as User['role'] };
  }, [user, role]);

  const value = useMemo<AuthContextValue>(() => ({
    user: effectiveUser,
    actualRole,
    role,
    switchRole,
    token,
    login,
    logout,
    hasRole: (...roles: string[]) => !!role && roles.includes(role),
  }), [effectiveUser, actualRole, role, token, user]);

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth() {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error('useAuth must be used inside AuthProvider');
  return ctx;
}

export const ROLE_LABEL: Record<string, string> = {
  SUPERVISOR: '车间主管',
  STAT: '车间统计',
  MANAGER: '管理员',
  ADMIN: '系统管理员',
  EMPLOYEE: '车间员工',
  VIEWER: '只读观察员',
  SALES: '销售',
};