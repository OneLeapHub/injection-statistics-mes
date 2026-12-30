import React from 'react';
import { VerticalAlignTopOutlined, VerticalAlignBottomOutlined } from '@ant-design/icons';

function scrollAll(toBottom: boolean) {
  const top = toBottom ? document.documentElement.scrollHeight : 0;
  window.scrollTo({ top, behavior: 'smooth' });
  // 同时处理表格内部滚动区（如生产报表、报工明细表格），保证有内部滚动条的页面也能回到底部/顶部
  document.querySelectorAll<HTMLElement>('*').forEach((el) => {
    if (el.scrollHeight <= el.clientHeight + 20) return;
    const style = window.getComputedStyle(el);
    if (/(auto|scroll)/.test(style.overflowY)) {
      el.scrollTo({ top: toBottom ? el.scrollHeight : 0, behavior: 'smooth' });
    }
  });
}

/** 全局回到顶部 / 底部悬浮按钮（PC 与移动端布局共用，每个页面都会显示） */
export default function ScrollNav({ mobile = false }: { mobile?: boolean }) {
  return (
    <div className={`scroll-nav ${mobile ? 'is-mobile' : ''}`} aria-label="页面滚动快捷操作">
      <button type="button" title="回到顶部" onClick={() => scrollAll(false)}>
        <VerticalAlignTopOutlined />
        <span>顶部</span>
      </button>
      <button type="button" title="回到底部" onClick={() => scrollAll(true)}>
        <VerticalAlignBottomOutlined />
        <span>底部</span>
      </button>
    </div>
  );
}