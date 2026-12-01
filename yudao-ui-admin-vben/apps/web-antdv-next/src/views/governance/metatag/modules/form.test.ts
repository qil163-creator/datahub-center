import type { App, SetupContext } from 'vue';

import { createApp, h } from 'vue';

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import TagForm from './form.vue';

const harness = vi.hoisted(() => ({
  modal: {} as {
    onConfirm: () => Promise<void>;
    onOpenChange: (open: boolean) => Promise<void>;
  },
  data: undefined as undefined | { id: string },
  get: vi.fn(),
  update: vi.fn(),
  create: vi.fn(),
}));
vi.mock('@vben/stores', () => ({
  useAccessStore: () => ({ accessToken: 'a' }),
}));
vi.mock('@vben/common-ui', () => ({
  useVbenModal(options: typeof harness.modal) {
    harness.modal = options;
    return [
      (_: unknown, { slots }: SetupContext) => h('section', slots.default?.()),
      {
        getData: () => harness.data,
        lock: vi.fn(),
        unlock: vi.fn(),
        setState: vi.fn(),
        close: vi.fn(),
      },
    ];
  },
}));
vi.mock('antdv-next', () => ({ message: { success: vi.fn() } }));
vi.mock('#/adapter/form', () => ({
  useVbenForm: () => [
    () => null,
    {
      reset: vi.fn(),
      setValues: vi.fn(),
      getValues: async () => ({ name: '测试标签' }),
      validate: async () => ({ valid: true }),
    },
  ],
}));
vi.mock('#/api/governance/metatag', () => ({
  getMetaTag: harness.get,
  createMetaTag: harness.create,
  updateMetaTag: harness.update,
}));
vi.mock('../data', () => ({ useFormSchema: () => [] }));

let app: App;
const id = '9007199254740993';
beforeEach(() => {
  vi.resetAllMocks();
  harness.data = { id };
  app = createApp(TagForm);
  app.mount(document.createElement('div'));
});
afterEach(() => app.unmount());

describe('元数据标签提交', () => {
  it('编辑详情读取失败后不能将编辑提交为新增', async () => {
    harness.get.mockRejectedValueOnce(new Error('读取失败'));
    await harness.modal.onOpenChange(true).catch(() => {});
    await harness.modal.onConfirm();
    expect(harness.create).not.toHaveBeenCalled();
    expect(harness.update).not.toHaveBeenCalled();
  });

  it('编辑始终使用打开的标签编号，新增仍可正常提交', async () => {
    harness.get.mockResolvedValueOnce({ id, name: '旧名称' });
    await harness.modal.onOpenChange(true);
    await harness.modal.onConfirm();
    expect(harness.update).toHaveBeenCalledExactlyOnceWith({
      id,
      name: '测试标签',
    });
    await harness.modal.onOpenChange(false);
    harness.data = undefined;
    await harness.modal.onOpenChange(true);
    await harness.modal.onConfirm();
    expect(harness.create).toHaveBeenCalledExactlyOnceWith({
      name: '测试标签',
    });
  });
});
