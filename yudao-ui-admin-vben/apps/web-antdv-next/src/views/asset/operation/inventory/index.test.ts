import type { SetupContext } from 'vue';

import { createApp, h, nextTick } from 'vue';

import { expect, it, vi } from 'vitest';

import Inventory from './index.vue';

const { getAssetInventory } = vi.hoisted(() => ({ getAssetInventory: vi.fn() }));
vi.mock('#/api/asset/operation', () => ({ getAssetInventory }));
vi.mock('@vben/access', () => ({ useAccess: () => ({ hasAccessByCodes: () => false }) }));
vi.mock('@vben/common-ui', () => ({
  Page: (_: unknown, { slots }: SetupContext) => h('div', slots.default?.()),
}));
vi.mock('antdv-next', () => ({
  Alert: (props: { message: string }, { slots }: SetupContext) =>
    h('div', [props.message, slots.action?.()]),
  Button: (_: unknown, { slots }: SetupContext) => h('button', slots.default?.()),
  Card: (_: unknown, { slots }: SetupContext) => h('div', slots.default?.()),
  Empty: (props: { description: string }) => h('div', props.description),
  message: { success: vi.fn() },
  Progress: () => null,
  Table: () => null,
  Tag: () => null,
}));
vi.mock('../../../dashboard/shared/chart-card.vue', () => ({ default: () => null }));
vi.mock('../../../dashboard/shared/metric-cards.vue', () => ({ default: () => null }));

it('盘点读取失败后可重新加载，服务确认没有快照时才显示空状态', async () => {
  getAssetInventory.mockRejectedValueOnce(new Error('读取失败')).mockResolvedValueOnce({
    statDate: null, categoryDistribution: [], typeDistribution: {},
  });
  const root = document.createElement('div');
  const app = createApp(Inventory);
  app.mount(root);
  try {
    await vi.waitFor(() => expect(root.textContent).toContain('盘点报告读取失败'));
    expect(root.textContent).not.toContain('尚未生成运营指标');
    root.querySelector('button')!.click();
    await nextTick();
    await vi.waitFor(() => expect(root.textContent).toContain('尚未生成运营指标'));
    expect(root.textContent).not.toContain('读取失败');
    expect(getAssetInventory).toHaveBeenCalledTimes(2);
  } finally {
    app.unmount();
  }
});
