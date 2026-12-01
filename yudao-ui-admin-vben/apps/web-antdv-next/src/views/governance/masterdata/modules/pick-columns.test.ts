import { createApp } from 'vue';

import { expect, it, vi } from 'vitest';

import PickColumns from './pick-columns.vue';

const harness = vi.hoisted(() => ({
  modal: {} as { onOpenChange: (open: boolean) => Promise<void> },
  reset: vi.fn(),
  list: vi.fn(),
  lock: vi.fn(),
  unlock: vi.fn(),
}));

vi.mock('@vben/common-ui', () => ({
  useVbenModal(options: typeof harness.modal) {
    harness.modal = options;
    return [() => null, {
      getData: () => ({ databaseId: 7 }),
      lock: harness.lock,
      unlock: harness.unlock,
    }];
  },
}));
vi.mock('@vben/stores', () => ({
  useAccessStore: () => ({}),
  useUserStore: () => ({}),
}));
vi.mock('antdv-next', () => ({ message: {}, Tag: () => null }));
vi.mock('#/adapter/form', () => ({
  useVbenForm: () => [() => null, { reset: harness.reset }],
}));
vi.mock('#/adapter/business-vxe-table', () => ({
  useVbenVxeGrid: () => [
    () => null, { setGridOptions: vi.fn(), setLoading: vi.fn() },
  ],
}));
vi.mock('#/api/dataforge/database', () => ({ getDatabaseTableList: harness.list }));
vi.mock('#/api/governance/masterdata', () => ({ getMasterTableColumns: vi.fn() }));
vi.mock('../data', () => ({ fieldTypeLabel: vi.fn() }));

it('打开时仍在重置表单，关闭后返回的旧回调不会锁定弹窗或读取表', async () => {
  let finishReset!: () => void;
  harness.reset.mockImplementationOnce(() => new Promise<void>((resolve) => { finishReset = resolve; }));
  harness.list.mockResolvedValue([]);
  const app = createApp(PickColumns);
  app.mount(document.createElement('div'));
  try {
    const opening = harness.modal.onOpenChange(true);
    await harness.modal.onOpenChange(false);
    finishReset();
    await opening;
    expect(harness.list).not.toHaveBeenCalled();
    expect(harness.lock).not.toHaveBeenCalled();
    await harness.modal.onOpenChange(true);
    expect(harness.list).toHaveBeenCalledExactlyOnceWith(7);
  } finally {
    app.unmount();
  }
});
