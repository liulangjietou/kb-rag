// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { IndexConfig } from '../../../api/types';
import IndexConfigDrawer from './IndexConfigDrawer';

// 每项都渲染完整抽屉表单，单独运行约 3 秒，并行负载下会越过默认的 5 秒。
vi.setConfig({ testTimeout: 20_000 });

const mocks = vi.hoisted(() => ({ update: vi.fn() }));
vi.mock('../../../api/kb', () => ({ updateIndexConfig: mocks.update }));
vi.mock('../../../context/ModelStatusContext', () => ({
  useModelStatus: () => ({ modelStatus: { chat_configured: true, embedding_configured: true, multimodal_configured: true } }),
}));

const stored = { split_strategy: 'separator', split_separator: '---', split_separator_is_regex: false, chunk_max_tokens: 600,
  chunk_overlap: 100, parent_child: { enabled: false, parent_max_tokens: 1200, child_max_tokens: 400, child_overlap: 50 },
} as unknown as IndexConfig;

beforeEach(() => {
  vi.resetAllMocks();
  mocks.update.mockResolvedValue({ stale_documents: 0 });
  Object.defineProperty(window, 'matchMedia', { configurable: true, value: vi.fn().mockImplementation((query) => ({
    matches: false, media: query, addListener: vi.fn(), removeListener: vi.fn(), addEventListener: vi.fn(), removeEventListener: vi.fn(),
  })) });
});
afterEach(cleanup);

async function save(config: IndexConfig, change?: () => void) {
  render(<IndexConfigDrawer kbId="kb" open indexConfig={config} onClose={() => {}} onSaved={() => {}} />);
  change?.();
  fireEvent.click(screen.getByRole('button', { name: /保\s*存/ }));
  await waitFor(() => expect(mocks.update).toHaveBeenCalledTimes(1));
  return mocks.update.mock.calls[0][1];
}

it('清空分隔符时明确提交空串，而不是省略字段让服务端保留旧值', async () => {
  const body = await save(stored, () => fireEvent.change(screen.getByLabelText('分隔符'), { target: { value: '' } }));
  expect(body.split_separator).toBe('');
});

it('没有改动时原样提交已存的分隔符', async () => {
  expect((await save(stored)).split_separator).toBe('---');
});

it('选用其他策略时不触碰已存的分隔符', async () => {
  expect((await save({ ...stored, split_strategy: 'fixed_length' })).split_separator).toBeUndefined();
});

it('清空语义骤降阈值时提交 0 以恢复默认', async () => {
  const body = await save({ ...stored, split_strategy: 'embedding_semantic', split_semantic_drop_threshold: 0.6 },
    () => fireEvent.change(screen.getByLabelText('语义骤降阈值'), { target: { value: '' } }));
  expect(body.split_semantic_drop_threshold).toBe(0);
});
