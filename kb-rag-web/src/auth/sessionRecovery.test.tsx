// @vitest-environment jsdom
import { AxiosError, AxiosHeaders, type AxiosAdapter, type InternalAxiosRequestConfig } from 'axios';
import { message } from 'antd';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import client, { apiGet } from '../api/request';
import { getToken, setToken } from '../api/authStorage';
import { AuthProvider, useAuth } from './AuthContext';
import { RequireAuth } from './RouteGuards';

const ADDRESS = '/kb/kb_1?tab=documents#row-3';
const SESSION = 'session-under-test';
const originalAdapter = client.defaults.adapter;
const user = { username: 'test-user', permissions: ['kb:read'], must_change_password: false };
let toast: ReturnType<typeof vi.spyOn>;

function ok(config: InternalAxiosRequestConfig, data: unknown) {
  return { data: { code: 'OK', data }, status: 200, statusText: 'OK', headers: new AxiosHeaders(), config };
}

function failure(config: InternalAxiosRequestConfig, status: number) {
  return new AxiosError(`status ${status}`, AxiosError.ERR_BAD_RESPONSE, config, undefined, {
    ...ok(config, null), status, data: { code: 'FAILED', message: `status ${status}`, data: null },
  });
}

function Page() {
  const { username } = useAuth();
  return <p>当前账号 {username}</p>;
}

function LoginProbe() {
  const { from } = (useLocation().state ?? {}) as { from?: { pathname: string; search: string; hash: string } };
  return <output aria-label="登录后返回">{from ? `${from.pathname}${from.search}${from.hash}` : '无'}</output>;
}

function open() {
  return render(<MemoryRouter initialEntries={[ADDRESS]}><AuthProvider><Routes>
    <Route path="/login" element={<LoginProbe />} />
    <Route element={<RequireAuth />}><Route path="*" element={<Page />} /></Route>
  </Routes></AuthProvider></MemoryRouter>);
}

beforeEach(() => {
  localStorage.clear();
  setToken(SESSION);
  toast = vi.spyOn(message, 'error').mockImplementation(() => (() => undefined) as never);
  Object.defineProperty(window, 'matchMedia', { configurable: true, value: (media: string) => ({
    matches: false, media, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {},
  }) });
});
afterEach(() => {
  cleanup();
  client.defaults.adapter = originalAdapter;
  vi.restoreAllMocks();
  localStorage.clear();
});

describe('会话校验与恢复', () => {
  it.each([
    ['网络中断', (config: InternalAxiosRequestConfig) => new AxiosError('Network Error', AxiosError.ERR_NETWORK, config)],
    ['服务重启', (config: InternalAxiosRequestConfig) => failure(config, 503)],
  ])('%s时刷新页面不登出，重试成功后留在原页面', async (_name, reject) => {
    let available = false;
    client.defaults.adapter = async (config) => {
      if (!available) throw reject(config);
      return ok(config, user);
    };
    open();
    const retry = await screen.findByRole('button', { name: /重\s*试/ });
    expect(getToken()).toBe(SESSION);
    expect(screen.queryByLabelText('登录后返回')).toBeNull();

    available = true;
    fireEvent.click(retry);
    expect(await screen.findByText('当前账号 test-user')).toBeTruthy();
  });

  it('服务端明确否认会话时转到登录页，并记住原地址', async () => {
    client.defaults.adapter = async (config) => { throw failure(config, 401); };
    open();
    expect((await screen.findByLabelText('登录后返回')).textContent).toBe(ADDRESS);
    expect(getToken()).toBeNull();
  });

  it('使用中会话过期，并发请求只提示一次过期并带着原地址去登录', async () => {
    const adapter: AxiosAdapter = async (config) => {
      if (config.url === '/auth/me') return ok(config, user);
      throw failure(config, 401);
    };
    client.defaults.adapter = adapter;
    open();
    await screen.findByText('当前账号 test-user');

    await act(async () => { await Promise.allSettled([apiGet('/kb'), apiGet('/apps'), apiGet('/roles')]); });

    expect((await screen.findByLabelText('登录后返回')).textContent).toBe(ADDRESS);
    expect(toast.mock.calls).toEqual([[{ key: 'session-expired', content: '登录已过期，请重新登录' }]]);
  });

  it('旧会话迟到的 401 不清除重新登录后的新会话', async () => {
    let rejectOld: () => void = () => undefined;
    client.defaults.adapter = (config) => config.url === '/auth/me'
      ? Promise.resolve(ok(config, user))
      : new Promise((_resolve, reject) => { rejectOld = () => reject(failure(config, 401)); });
    open();
    await screen.findByText('当前账号 test-user');
    const pending = apiGet('/kb').catch(() => undefined);
    await waitFor(() => expect(rejectOld.length).toBe(0));
    await act(async () => { await Promise.resolve(); });

    setToken('new-session');
    await act(async () => { rejectOld(); await pending; });

    expect(getToken()).toBe('new-session');
    expect(screen.getByText('当前账号 test-user')).toBeTruthy();
    expect(toast).not.toHaveBeenCalled();
  });
});
