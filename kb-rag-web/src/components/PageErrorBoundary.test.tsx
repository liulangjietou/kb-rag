// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import PageErrorBoundary from './PageErrorBoundary';

let failure: Error | null;
function Page() {
  if (failure) throw failure;
  return <p>页面内容</p>;
}

beforeEach(() => { vi.spyOn(console, 'error').mockImplementation(() => undefined); });
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

describe('页面异常兜底', () => {
  it('渲染异常时给出重试，恢复后显示原页面', () => {
    failure = new Error('boom');
    render(<PageErrorBoundary><Page /></PageErrorBoundary>);
    expect(screen.getByText('页面出现异常')).toBeTruthy();
    expect(screen.queryByText(/boom/)).toBeNull();
    failure = null;
    fireEvent.click(screen.getByRole('button', { name: /重\s*试/ }));
    expect(screen.getByText('页面内容')).toBeTruthy();
  });

  it('切换页面后自动清除上一页的异常', () => {
    failure = new Error('boom');
    const view = render(<PageErrorBoundary resetKey="/a"><Page /></PageErrorBoundary>);
    failure = null;
    view.rerender(<PageErrorBoundary resetKey="/b"><Page /></PageErrorBoundary>);
    expect(screen.getByText('页面内容')).toBeTruthy();
  });

  it.each([
    'Failed to fetch dynamically imported module: https://example.com/assets/KbDetailPage-old.js',
    'Importing a module script failed.',
    'error loading dynamically imported module: /assets/a.js',
  ])('分包下载失败时提示刷新，不提供无效的重试：%s', (text) => {
    failure = new TypeError(text);
    render(<PageErrorBoundary><Page /></PageErrorBoundary>);
    expect(screen.getByText('页面没有加载完整')).toBeTruthy();
    expect(screen.getByRole('button', { name: '刷新页面' })).toBeTruthy();
    expect(screen.queryByRole('button', { name: /重\s*试/ })).toBeNull();
  });
});
