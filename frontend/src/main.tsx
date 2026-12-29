import React from 'react';
import ReactDOM from 'react-dom/client';
import { BrowserRouter } from 'react-router-dom';
import { ConfigProvider, App as AntdApp } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import dayjs from 'dayjs';
import 'dayjs/locale/zh-cn';
import 'antd/dist/reset.css';
import './styles.css';
import './mobile/mobile.css';
import './mobile/theme-ref.css';
import AppRoutes from './App';
import { AuthProvider } from './auth';
import { appTheme } from './theme';
import { getH5Basename, normalizeInitialH5Location } from './mobile/h5Path';

dayjs.locale('zh-cn');
normalizeInitialH5Location();
const routerBasename = getH5Basename();

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <ConfigProvider locale={zhCN} theme={appTheme}>
      <AntdApp>
        <AuthProvider>
          <BrowserRouter basename={routerBasename}>
            <AppRoutes />
          </BrowserRouter>
        </AuthProvider>
      </AntdApp>
    </ConfigProvider>
  </React.StrictMode>,
);