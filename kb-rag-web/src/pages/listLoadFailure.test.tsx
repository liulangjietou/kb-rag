// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { ComponentType } from 'react';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const api = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock('../api/request', () => ({
  apiGet: api.get, apiPost: vi.fn(), apiPut: vi.fn(), apiDelete: vi.fn(), apiUpload: vi.fn(), default: {},
}));
vi.mock('../auth/AuthContext', () => ({
  useAuth: () => ({ can: () => true, canAny: () => true, permissions: [], user: null }),
}));

import KbListPage from './kb/KbListPage';
import AppListPage from './apps/AppListPage';
import EvalCenterPage from './eval/EvalCenterPage';
import MemoryLibraryListPage from './memory/MemoryLibraryListPage';
import OperationAuditPage from './settings/OperationAuditPage';
import RoleManagePage from './settings/RoleManagePage';
import TenantManagePage from './settings/TenantManagePage';
import UserManagePage from './settings/UserManagePage';

const paged = { items: [], total: 0, page: 1, size: 10 };
const cases: Array<[string, ComponentType, string, RegExp, unknown]> = [
  ['知识库列表', KbListPage, '/kb', /还没有知识库/, []],
  ['应用列表', AppListPage, '/apps', /还没有应用/, []],
  ['记忆库列表', MemoryLibraryListPage, '/memory-libraries', /还没有记忆库/, paged],
  ['账号列表', UserManagePage, '/users', /暂无数据|No data/, paged],
  ['角色列表', RoleManagePage, '/roles', /暂无数据|No data/, []],
  ['租户列表', TenantManagePage, '/tenants', /暂无数据|No data/, []],
  ['审计记录', OperationAuditPage, '/operation-audits', /暂无数据|No data/, paged],
  ['知识库列表', EvalCenterPage, '/kb', /请先创建知识库/, []],
];

beforeEach(() => {
  Object.defineProperty(window, 'matchMedia', { configurable: true, value: (media: string) => ({
    matches: false, media, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {},
  }) });
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
});
afterEach(() => { cleanup(); vi.unstubAllGlobals(); api.get.mockReset(); });

describe('列表加载失败', () => {
  it.each(cases)('%s：失败时不显示成没有数据，重试成功后恢复', async (subject, Page, path, emptyText, empty) => {
    let available = false;
    api.get.mockImplementation((url: string) => {
      if (url !== path) return Promise.resolve([]);
      return available ? Promise.resolve(empty) : Promise.reject(new Error('unavailable'));
    });
    render(<MemoryRouter><Page /></MemoryRouter>);
    expect(await screen.findByText(`${subject}加载失败`)).toBeTruthy();
    expect(screen.queryAllByText(emptyText)).toEqual([]);

    available = true;
    fireEvent.click(screen.getByRole('button', { name: /^重\s*试$/ }));
    await waitFor(() => expect(screen.queryByText(`${subject}加载失败`)).toBeNull());
    expect((await screen.findAllByText(emptyText)).length).toBeGreaterThan(0);
  });
});
