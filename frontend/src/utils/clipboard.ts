import { message } from 'antd';

/** 复制文本到剪贴板，兼容移动端/非安全上下文 */
export async function copyText(value?: string | null, label = '内容') {
  const text = String(value || '').trim();
  if (!text) return;
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
    } else {
      const ta = document.createElement('textarea');
      ta.value = text;
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      document.execCommand('copy');
      document.body.removeChild(ta);
    }
    message.success(`${label}已复制`);
  } catch {
    message.error('复制失败，请手动复制');
  }
}