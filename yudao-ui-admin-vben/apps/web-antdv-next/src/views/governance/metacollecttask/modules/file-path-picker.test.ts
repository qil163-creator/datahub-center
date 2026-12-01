import type { App, SetupContext } from 'vue';

import { createApp, h, nextTick } from 'vue';

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import Picker from './file-path-picker.vue';

const harness = vi.hoisted(() => ({
  modal: {} as {
    onConfirm: () => Promise<void>;
    onOpenChange: (open: boolean) => Promise<void>;
  },
  list: vi.fn(),
  select: vi.fn(),
  warn: vi.fn(),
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
        getData: () => ({
          connectionId: '9007199254740993',
          connectionName: '测试文件库',
        }),
        close: vi.fn(),
      },
    ];
  },
}));
vi.mock('antdv-next', () => ({
  Alert: (props: { message: string }, { slots }: SetupContext) =>
    h('aside', [props.message, slots.action?.()]),
  Button: (_: unknown, { attrs, slots }: SetupContext) =>
    h('button', attrs, slots.default?.()),
  Checkbox: () => null,
  Table: () => null,
  message: { warning: harness.warn },
}));
vi.mock('#/api/dataforge/datafile', () => ({ getDataFilePage: harness.list }));
vi.mock('../../metadata-common/metadata-icon.vue', () => ({
  default: () => null,
}));

let app: App;
let host: HTMLElement;
beforeEach(() => {
  vi.resetAllMocks();
  host = document.createElement('div');
  app = createApp(Picker, { onSelect: harness.select });
  app.mount(host);
});
afterEach(() => app.unmount());

describe('采集文件目录选择', () => {
  it('文件源没有子目录时仍能选取根目录', async () => {
    harness.list.mockResolvedValueOnce({ list: [], total: 0 });
    await harness.modal.onOpenChange(true);
    const select = [...host.querySelectorAll('button')].find(
      (button) => button.textContent?.trim() === '选择当前目录',
    );
    select!.click();
    await harness.modal.onConfirm();
    expect(harness.select).toHaveBeenCalledExactlyOnceWith('/');
  });

  it('读取失败时不可选取目录，重试恢复后可以选取', async () => {
    harness.list
      .mockRejectedValueOnce(new Error('读取失败'))
      .mockResolvedValueOnce({ list: [], total: 0 });
    await harness.modal.onOpenChange(true);
    const buttons = [...host.querySelectorAll('button')];
    const select = buttons.find(
      (button) => button.textContent?.trim() === '选择当前目录',
    )!;
    expect(select.disabled).toBe(true);
    expect(host.textContent).toContain('目录读取失败');
    await harness.modal.onConfirm();
    expect(harness.select).not.toHaveBeenCalled();
    buttons.find((button) => button.textContent === '重试')!.click();
    await vi.waitFor(() => expect(harness.list).toHaveBeenCalledTimes(2));
    await nextTick();
    expect(select.disabled).toBe(false);
    select.click();
    await harness.modal.onConfirm();
    expect(harness.select).toHaveBeenCalledExactlyOnceWith('/');
  });
});
