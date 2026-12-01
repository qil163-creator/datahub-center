import type { App, SetupContext } from 'vue';

import { createApp, h, nextTick } from 'vue';

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import Form from './form.vue';

const harness = vi.hoisted(() => ({
  input: { collectType: 1 } as { collectType: 1 | 2; id?: string },
  modal: {} as {
    onConfirm: () => Promise<void>;
    onOpenChange: (open: boolean) => Promise<void>;
  },
  detail: vi.fn(),
  sources: vi.fn(),
  scopes: vi.fn(),
  update: vi.fn(),
}));
vi.mock('@vben/stores', () => ({
  useAccessStore: () => ({ accessToken: 'a' }),
}));
vi.mock('@vben/access', () => ({
  useAccess: () => ({ hasAccessByCodes: () => true }),
}));
vi.mock('@vben/common-ui', () => ({
  useVbenModal(options: typeof harness.modal) {
    if (!options.onOpenChange) return [() => null, {}];
    harness.modal = options;
    return [
      (_: unknown, { slots }: SetupContext) => h('section', slots.default?.()),
      {
        getData: () => harness.input,
        setState: vi.fn(),
        lock: vi.fn(),
        unlock: vi.fn(),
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
  Input: () => null,
  RadioGroup: () => null,
  Select: (
    props: { mode?: string; value?: string[] },
    { emit }: SetupContext,
  ) =>
    props.mode === 'tags'
      ? h('input', {
          value: props.value?.join(','),
          onInput: (event: Event) =>
            emit(
              'update:value',
              (event.target as HTMLInputElement).value.split(','),
            ),
        })
      : null,
  TextArea: () => null,
  Transfer: () => null,
  message: { success: vi.fn(), warning: vi.fn() },
}));
vi.mock('#/api/governance/metacollecttask', () => ({
  getMetaCollectTask: harness.detail,
  getMetaCollectScopeList: harness.scopes,
  getMetaCollectSourceOptions: harness.sources,
  updateMetaCollectTask: harness.update,
  createMetaCollectTask: vi.fn(),
}));
vi.mock('#/api/system/user', () => ({ getSimpleUserList: async () => [] }));
vi.mock('#/components/cron-tab', () => ({ CronTab: () => null }));
vi.mock('#/views/supply/dataapi/modules/database-select.vue', () => ({
  default: () => null,
}));
vi.mock('../../metadata-common/icons', () => ({
  metadataConnectionIconUrl: () => '',
}));
vi.mock('../../metadata-common/metadata-icon.vue', () => ({
  default: () => null,
}));
vi.mock('./file-path-picker.vue', () => ({ default: () => null }));

let app: App;
let host: HTMLElement;
const id = '9007199254740993';
const sources = {
  connections: [{ id, name: '测试库', collectType: 1 }],
  systems: [{ id: '10', name: '测试系统' }],
};
const task = {
  id: '13',
  name: '元数据采集',
  collectType: 1,
  datasourceId: id,
  sourceSystemId: '10',
  scopeConfig: '[{"db":"public","tables":["orders"]}]',
  blacklist: '["tmp_*"]',
  cron: '0 0 0 1 * ?',
  scopeType: 2,
};
beforeEach(() => {
  vi.resetAllMocks();
  harness.input = { id: task.id, collectType: 1 };
  harness.sources.mockResolvedValue(sources);
  host = document.createElement('div');
  app = createApp(Form);
  app.mount(host);
});
afterEach(() => app.unmount());

describe('采集任务配置', () => {
  it('整个数据源的黑名单可以回显、编辑并保存在原任务中', async () => {
    harness.detail.mockResolvedValue({ ...task, scopeType: 1 });
    await harness.modal.onOpenChange(true);
    expect(host.textContent).toContain('黑名单');
    const blacklist = host.querySelector('input')!;
    expect(blacklist.value).toBe('tmp_*');
    blacklist.value = 'tmp_*,audit_*';
    blacklist.dispatchEvent(new Event('input'));
    await harness.modal.onConfirm();
    expect(harness.update).toHaveBeenCalledWith(
      expect.objectContaining({
        id: task.id,
        scopeType: 1,
        blacklist: '["tmp_*","audit_*"]',
      }),
    );
  });

  it('来源和库表请求失败分别提示重试，重试保留已有的采集范围', async () => {
    harness.sources.mockRejectedValueOnce(new Error('连接暂不可用'));
    harness.detail.mockResolvedValue(task);
    harness.scopes
      .mockRejectedValueOnce(new Error('库表读取失败'))
      .mockResolvedValueOnce([{ db: 'public', tables: ['orders'] }]);
    await harness.modal.onOpenChange(true);
    expect(host.textContent).toContain('采集任务配置加载失败');
    host.querySelector('aside button')!.dispatchEvent(new Event('click'));
    await vi.waitFor(() =>
      expect(host.textContent).toContain('读取可选库表失败'),
    );
    host.querySelector('aside button')!.dispatchEvent(new Event('click'));
    await vi.waitFor(() => expect(host.querySelector('aside')).toBeNull());
    await nextTick();
    await harness.modal.onConfirm();
    expect(harness.scopes).toHaveBeenCalledWith(id);
    expect(harness.update).toHaveBeenCalledWith(
      expect.objectContaining({
        id: task.id,
        datasourceId: id,
        scopeType: 2,
        scopeConfig: task.scopeConfig,
      }),
    );
  });
});
