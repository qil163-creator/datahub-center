import type { App } from 'vue';

import { createApp, h } from 'vue';

import { App as AntApp } from 'antdv-next';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import DatabaseTree from './database-tree-panel.vue';

const api = vi.hoisted(() => ({ databases: vi.fn(), tables: vi.fn() }));
vi.mock('#/api/governance/permission', () => ({
  getPermissionDatabaseList: api.databases,
  getPermissionTableList: api.tables,
}));
vi.mock('@vben/icons', () => ({ IconifyIcon: () => null }));

const orders = {
  schemaName: 'sales',
  tableName: 'orders',
  tableReference: 'sales.orders',
};
const customers = {
  schemaName: 'sales',
  tableName: 'customers',
  tableReference: 'sales.customers',
};
let app: App;
let host: HTMLDivElement;

async function click(selector: string) {
  const element = await vi.waitFor(() => {
    const found = host.querySelector<HTMLElement>(selector);
    expect(host.querySelector('.ant-tree-treenode-motion')).toBeNull();
    expect(found, selector).toBeTruthy();
    expect(found!.closest('.ant-tree-treenode-loading')).toBeNull();
    return found!;
  });
  element.click();
}

beforeEach(async () => {
  api.databases.mockReset().mockResolvedValue([{ id: '9', name: '业务库' }]);
  api.tables.mockReset().mockResolvedValue([orders, customers]);
  host = document.createElement('div');
  document.body.append(host);
  app = createApp({
    render: () =>
      h(
        AntApp,
        { message: { getContainer: () => host } },
        { default: () => h(DatabaseTree) },
      ),
  });
  app.mount(host);
  await vi.waitFor(() => expect(host.textContent).toContain('业务库'));
});
afterEach(() => {
  app.unmount();
  host.remove();
});

it('按库名搜索保留全部子表，改为表名搜索仅显示命中的表', async () => {
  const input = host.querySelector('input')!;
  input.value = '业务';
  input.dispatchEvent(new Event('input', { bubbles: true }));
  await click('.ant-tree-switcher_close');
  await vi.waitFor(() => {
    expect(host.textContent).toContain('sales.orders');
    expect(host.textContent).toContain('sales.customers');
  });
  input.value = 'customers';
  input.dispatchEvent(new Event('input', { bubbles: true }));
  await vi.waitFor(() => {
    expect(host.textContent).toContain('sales.customers');
    expect(host.textContent).not.toContain('sales.orders');
  });
  expect(api.tables).toHaveBeenCalledOnce();
});

it('首次读取失败后收起再展开重试，成功的清单在刷新前复用', async () => {
  api.tables.mockRejectedValueOnce(new Error('连接不可用'));
  await click('.ant-tree-switcher_close');
  await vi.waitFor(() => {
    expect(
      host.querySelector('.ant-message-notice')?.textContent,
    ).toContain('数据源「业务库」表清单加载失败，请稍后点击刷新重试');
  });
  await click('.ant-tree-switcher_open');
  await click('.ant-tree-switcher_close');
  await vi.waitFor(() => expect(host.textContent).toContain('sales.orders'));
  await click('.ant-tree-switcher_open');
  await click('.ant-tree-switcher_close');
  await vi.waitFor(() => expect(host.textContent).toContain('sales.orders'));
  expect(api.tables).toHaveBeenCalledTimes(2);
});

it('刷新已收起的数据源后再次展开会读取新的表清单', async () => {
  api.tables.mockResolvedValueOnce([orders]).mockResolvedValueOnce([customers]);
  await click('.ant-tree-switcher_close');
  await vi.waitFor(() => expect(host.textContent).toContain('sales.orders'));
  await click('.ant-tree-switcher_open');
  await click('[aria-label="刷新树"]');
  await vi.waitFor(() => expect(host.textContent).toContain('未加载'));
  await click('.ant-tree-switcher_close');
  await vi.waitFor(() => expect(host.textContent).toContain('sales.customers'));
  expect(host.textContent).not.toContain('sales.orders');
  expect(api.tables).toHaveBeenCalledTimes(2);
});
