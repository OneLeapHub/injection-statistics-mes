import axios, { AxiosRequestConfig } from 'axios';
import { message } from 'antd';
import { toH5AwareHref } from '../mobile/h5Path';
import { notifyDataChanged } from '../utils/useAutoRefresh';

export const TOKEN_KEY = 'injection_statistics_mes_token';
export const USER_KEY = 'injection_statistics_mes_user';

const instance = axios.create({ baseURL: '/api/v1', timeout: 30000 });

instance.interceptors.request.use((config) => {
  const token = localStorage.getItem(TOKEN_KEY);
  if (token) config.headers.Authorization = `Bearer ${token}`;
  return config;
});

instance.interceptors.response.use(
  (resp) => {
    const body = resp.data;
    if (body && typeof body === 'object' && 'code' in body) {
      if (body.code !== 0) {
        message.error(body.message || '请求失败');
        return Promise.reject(new Error(body.message || '请求失败'));
      }
      const method = String(resp.config.method || '').toLowerCase();
      if (['post', 'put', 'patch', 'delete'].includes(method)) {
        // 写操作成功后通知其它端/标签页刷新（如移动端报工开工 -> PC端工单管理变生产中）
        notifyDataChanged();
      }
      return body.data;
    }
    return body;
  },
  (err) => {
    const status = err.response?.status;
    const msg = err.response?.data?.message || err.message || '网络异常';
    if (status === 401) {
      localStorage.removeItem(TOKEN_KEY);
      localStorage.removeItem(USER_KEY);
      const loginPath = toH5AwareHref('/login');
      if (window.location.pathname !== loginPath) {
        window.location.href = loginPath;
      }
    }
    message.error(msg);
    return Promise.reject(err);
  },
);

export const api = {
  get<T = any>(url: string, config?: AxiosRequestConfig): Promise<T> {
    return instance.get(url, config) as unknown as Promise<T>;
  },
  post<T = any>(url: string, data?: any, config?: AxiosRequestConfig): Promise<T> {
    return instance.post(url, data, config) as unknown as Promise<T>;
  },
  put<T = any>(url: string, data?: any, config?: AxiosRequestConfig): Promise<T> {
    return instance.put(url, data, config) as unknown as Promise<T>;
  },
  patch<T = any>(url: string, data?: any, config?: AxiosRequestConfig): Promise<T> {
    return instance.patch(url, data, config) as unknown as Promise<T>;
  },
  delete<T = any>(url: string, config?: AxiosRequestConfig): Promise<T> {
    return instance.delete(url, config) as unknown as Promise<T>;
  },
};