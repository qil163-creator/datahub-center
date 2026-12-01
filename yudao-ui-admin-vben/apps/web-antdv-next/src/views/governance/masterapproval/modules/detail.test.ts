/* eslint-disable vue/one-component-per-file -- 用独立的控件替身验证审批弹窗交互。 */
import { createApp, defineComponent, h, nextTick } from 'vue';

import { expect, it, vi } from 'vitest';

import Detail from './detail.vue';

const api = vi.hoisted(() => ({
  approve: vi.fn(),
  get: vi.fn(),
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
        getData: () => ({ id: '42' }),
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
    setup:
      (_, { slots }) =>
      () =>
        h('div', slots.status?.()),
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
