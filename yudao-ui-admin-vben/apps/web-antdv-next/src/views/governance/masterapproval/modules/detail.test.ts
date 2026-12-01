/* eslint-disable vue/one-component-per-file -- 用独立的控件替身验证审批弹窗交互。 */
import type { PropType } from 'vue';

import type { DetailFieldItem } from '#/views/modeling/modelcommon/detail-field-form.vue';

import { createApp, defineComponent, h, nextTick } from 'vue';

import { beforeEach, expect, it, vi } from 'vitest';

import Detail from './detail.vue';

const api = vi.hoisted(() => ({
  approve: vi.fn(),
  get: vi.fn(),
  id: '42',
  open: undefined as ((open: boolean) => Promise<void>) | undefined,
  reconcile: vi.fn(),
  success: vi.fn(),
  warning: vi.fn(),
}));

vi.mock('@vben/icons', () => ({
  IconifyIcon: defineComponent(() => () => null),
}));
vi.mock('#/api/system/user', () => ({ getSimpleUserList: async () => [] }));
vi.mock('@vben/stores', () => ({
  useAccessStore: () => ({}),
  useUserStore: () => ({}),
}));
vi.mock('@vben/common-ui', () => ({
  useVbenModal: (options: {
    onOpenChange: (open: boolean) => Promise<void>;
  }) => {
    api.open = options.onOpenChange;
    return [
      defineComponent({
        setup:
          (_, { slots }) =>
          () =>
            h('div', slots.default?.()),
      }),
      {
        getData: () => ({ id: api.id }),
        lock: vi.fn(),
        unlock: vi.fn(),
        setState: vi.fn(),
      },
    ];
  },
}));
vi.mock('#/api/governance/mastermanage', () => ({
  approveMasterData: api.approve,
  getMasterApproval: api.get,
  reconcileMasterApproval: api.reconcile,
  rejectMasterData: vi.fn(),
  resolveMasterApproval: vi.fn(),
}));
vi.mock('#/views/modeling/modelcommon/detail-field-form.vue', () => ({
  default: defineComponent({
    props: {
      fields: { type: Array as PropType<DetailFieldItem[]>, required: true },
    },
    setup: (props, { slots }) => () =>
      h('div', [
        slots.status?.(),
        ...props.fields.map((field) => h('div', String(field.value ?? ''))),
      ]),
  }),
}));
vi.mock('antdv-next', () => {
  const container = defineComponent({
    setup:
      (_, { slots }) =>
      () =>
        h('div', slots.default?.()),
  });
  return {
    Alert: defineComponent({
      props: { message: { type: String, default: '' } },
      setup: (props) => () => h('p', props.message),
    }),
    Button: defineComponent({
      setup:
        (_, { slots }) =>
        () =>
          h('button', slots.default?.()),
    }),
    Form: container,
    FormItem: container,
    Input: { TextArea: container },
    Modal: {},
    Select: container,
    Tag: container,
    message: { success: api.success, warning: api.warning },
  };
});

beforeEach(() => {
  vi.clearAllMocks();
  api.id = '42';
});

it('打开时按申请编号加载前后快照，忽略上一次打开的迟到响应', async () => {
  const host = document.createElement('div');
  const app = createApp(Detail);
  app.directive('access', {});
  app.mount(host);
  try {
    expect(api.get).not.toHaveBeenCalled();
    let finishFirst!: (detail: object) => void;
    api.get.mockReturnValueOnce(
      new Promise((resolve) => {
        finishFirst = resolve;
      }),
    );
    const first = api.open!(true);
    expect(api.get).toHaveBeenCalledWith('42');
    await api.open!(false);
    api.id = '9007199254740997';
    api.get.mockResolvedValueOnce({
      id: api.id,
      status: 'APPLIED',
      operation: 'UPDATE',
      beforeRows: [{ region: '原区域' }],
      rows: [{ region: '新区域' }],
    });
    await api.open!(true);
    expect(api.get).toHaveBeenLastCalledWith('9007199254740997');
    finishFirst({ id: '42', rows: [{ region: '上一申请的区域' }] });
    await first;
    await nextTick();
    expect(host.textContent).toContain('原区域');
    expect(host.textContent).toContain('新区域');
    expect(host.textContent).not.toContain('上一申请的区域');

    await api.open!(false);
    api.get.mockRejectedValueOnce(new Error('详情请求失败'));
    await api.open!(true);
    await nextTick();
    expect(host.textContent).toContain('审批详情加载失败');
    expect(host.textContent).not.toContain('新区域');
  } finally {
    app.unmount();
  }
});

it('人工审批按实际写入结果提示，执行中允许同步查看最终状态', async () => {
  const pending = { id: '42', status: 'PENDING', operation: 'CREATE' };
  api.get.mockResolvedValue(pending);
  api.approve.mockResolvedValue({ ...pending, status: 'APPLYING' });
  api.reconcile.mockResolvedValue({
    ...pending,
    status: 'UNKNOWN',
    lastError: '外部写入结果待核查',
  });
  const host = document.createElement('div');
  const app = createApp(Detail);
  app.directive('access', {});
  app.mount(host);
  try {
    await api.open!(true);
    await nextTick();
    const button = (label: string) =>
      [...host.querySelectorAll('button')].find((item) =>
        item.textContent?.includes(label),
      );
    button('通过')!.click();
    await vi.waitFor(() => expect(api.warning).toHaveBeenCalledWith('执行中'));
    expect(api.success).not.toHaveBeenCalled();
    button('同步审批结果')!.click();
    await vi.waitFor(() =>
      expect(host.textContent).toContain('外部写入结果待核查'),
    );
    expect(api.reconcile).toHaveBeenCalledWith('42');
    expect(api.get).toHaveBeenCalledTimes(1);
  } finally {
    app.unmount();
  }
});
