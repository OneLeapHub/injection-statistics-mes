import React, { useEffect, useRef, useState } from 'react';
import { useLocation } from 'react-router-dom';
import { VerticalAlignTopOutlined, VerticalAlignBottomOutlined, EditOutlined } from '@ant-design/icons';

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

/** 全局回到顶部 / 底部悬浮按钮（PC 与移动端布局共用，每个页面都会显示）
 * 移动端额外提供「回到最后编辑的位置」：记录最近一次输入的控件或位置，随时一键返回。
 */
export default function ScrollNav({ mobile = false }: { mobile?: boolean }) {
  const location = useLocation();
  const lastEditRef = useRef<{ el: HTMLElement | null; y: number }>({ el: null, y: 0 });
  const [hasLastEdit, setHasLastEdit] = useState(false);
  const [mobileScrolled, setMobileScrolled] = useState(false);

  useEffect(() => {
    if (!mobile) return;
    lastEditRef.current = { el: null, y: 0 };
    setHasLastEdit(false);
    setMobileScrolled(false);
  }, [location.pathname, mobile]);

  useEffect(() => {
    if (!mobile) return;
    const onEdit = (e: Event) => {
      const target = e.target as HTMLElement | null;
      if (!target || typeof target.matches !== 'function') return;
      if (!target.closest('.m-app')) return;
      const editable = target.matches(
        'input:not([type="checkbox"]):not([type="radio"]):not([type="file"]):not([type="button"]):not([type="submit"]):not([type="hidden"]), textarea, select, [contenteditable="true"]',
      );
      if (!editable) return;
      lastEditRef.current = { el: target, y: window.scrollY || document.documentElement.scrollTop || 0 };
      setHasLastEdit(true);
    };
    document.addEventListener('focusin', onEdit, true);
    document.addEventListener('input', onEdit, true);
    document.addEventListener('change', onEdit, true);
    return () => {
      document.removeEventListener('focusin', onEdit, true);
      document.removeEventListener('input', onEdit, true);
      document.removeEventListener('change', onEdit, true);
    };
  }, [mobile, location.pathname]);

  useEffect(() => {
    if (!mobile) return;
    let ticking = false;
    const onScroll = () => {
      if (ticking) return;
      ticking = true;
      window.requestAnimationFrame(() => {
        setMobileScrolled((window.scrollY || document.documentElement.scrollTop || 0) > 120);
        ticking = false;
      });
    };
    window.addEventListener('scroll', onScroll, { passive: true });
    onScroll();
    return () => window.removeEventListener('scroll', onScroll);
  }, [mobile]);

  const backToLastEdit = () => {
    if (!mobile) return;
    const saved = lastEditRef.current;
    const el = saved.el;
    if (el && el.isConnected) {
      el.scrollIntoView({ behavior: 'smooth', block: 'center' });
      el.classList.add('m-last-edit-flash');
      window.setTimeout(() => el.classList.remove('m-last-edit-flash'), 1800);
      return;
    }
    if (saved.y > 0) {
      window.scrollTo({ top: saved.y, behavior: 'smooth' });
    }
  };

  if (mobile) {
    return (
      <div
        className="scroll-nav is-mobile"
        aria-label="页面快捷操作"
        style={{ position: 'fixed', left: 'auto', right: 12, bottom: 'calc(86px + env(safe-area-inset-bottom, 0px))', transform: 'none', zIndex: 9999 }}
      >
        <button
          type="button"
          title="回到顶部"
          aria-label="回到顶部"
          className={mobileScrolled ? '' : 'is-soft'}
          onClick={() => scrollAll(false)}
        >
          <VerticalAlignTopOutlined />
          <span>顶部</span>
        </button>
        <button
          type="button"
          title={hasLastEdit ? '回到最后编辑的位置' : '还没有编辑记录'}
          aria-label="回到最后编辑的位置"
          disabled={!hasLastEdit}
          onClick={backToLastEdit}
        >
          <EditOutlined />
          <span>编辑位置</span>
        </button>
      </div>
    );
  }

  return (
    <div className="scroll-nav" aria-label="页面滚动快捷操作">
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