import type { App } from 'vue';

import { createApp, defineComponent, h, nextTick, reactive } from 'vue';

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import Workbench from './index.vue';

const api = vi.hoisted(() => ({
  getDraftOperations: vi.fn(),
  getDraftSnapshot: vi.fn(),
  getSubmissionsByWorkItem: vi.fn(),
  retryApprovalStart: vi.fn(),
  withdrawSubmission: vi.fn(),
  applyDraftOperations: vi.fn(),
  submitWorkItem: vi.fn(),
}));
const ctx = vi.hoisted(() => ({
  route: { path: '/workbench', query: { workItemId: '101' } },
  lock: vi.fn(), approvers: vi.fn(), success: vi.fn(), error: vi.fn(), warning: vi.fn(),
  leave: vi.fn(), update: vi.fn(),
}));
vi.mock('#/api/dataforge/fill', () => api);
vi.mock('#/api/system/user', () => ({ getSimpleUserList: vi.fn(async () => []) }));
vi.mock('./select-approver', () => ({ selectFillApprovers: ctx.approvers }));
vi.mock('vue-router', () => ({
  useRoute: () => ctx.route, useRouter: () => ({}),
  onBeforeRouteLeave: ctx.leave, onBeforeRouteUpdate: ctx.update,
}));
vi.mock('@vben/stores', () => ({ useAccessStore: () => ({}), useUserStore: () => ({ userInfo: { id: 7 } }) }));
vi.mock('@vben/access', () => ({ useAccess: () => ({ hasAccessByCodes: () => true }) }));
vi.mock('@vben/common-ui', () => ({ Page: defineComponent({ setup: (_, { slots }) => () => h('main', slots.default?.()) }) }));
vi.mock('@vben/icons', () => ({ IconifyIcon: defineComponent({ render: () => null }) }));
vi.mock('@vben/utils', () => ({ formatDateTime: () => '', downloadFileFromBlobPart: vi.fn() }));
vi.mock('./children-panel.vue', () => ({ default: defineComponent({ render: () => null }) }));
vi.mock('./collab-client', () => ({
  FillCollabClient: class {
    acquireLockAndWait = ctx.lock;
    constructor(private options: { callbacks: { onStatusChange: (open: boolean) => void } }) {}
    close() {}
    connect() { this.options.callbacks.onStatusChange(true); }
  },
}));
vi.mock('./SheetEditor.vue', () => ({
  default: defineComponent({
    props: { rows: { type: Array, required: true } }, emits: ['operation'],
    setup(props, { expose, emit }) {
      expose({ getAdapter: () => ({ getRows: () => props.rows }) });
      return () => h('button', { onClick: () => emit('operation', { type: 'setCell', fieldCode: 'qty', rowId: 'row-1', value: '20' }) }, '更改数量');
    },
  }),
}));
vi.mock('antdv-next', () => {
  const box = defineComponent({ setup: (_, { slots }) => () => h('div', slots.default?.()) });
  const modal = defineComponent({
    props: { open: Boolean, okText: { type: String, default: '' } }, emits: ['ok'],
    setup: (props, { slots, emit }) => () => props.open ? h('section', [slots.default?.(), h('button', { onClick: () => emit('ok') }, props.okText)]) : null,
  });
  return {
    Button: defineComponent({ setup: (_, { slots }) => () => h('button', slots.default?.()) }),
    Drawer: defineComponent({ props: { open: Boolean }, setup: (props, { slots }) => () => props.open ? h('section', slots.default?.()) : null }), Dropdown: box, Menu: box, MenuItem: box,
    Radio: box, RadioGroup: box, Select: box, Space: box, Tag: box,
    Empty: box, Form: box, Table: defineComponent({ render: () => null }),
    Alert: defineComponent({ props: { message: { type: String, default: '' } }, setup: (props) => () => h('p', props.message) }),
    Descriptions: defineComponent({ setup: (_, { slots }) => () => h('div', [slots.title?.(), slots.extra?.(), slots.default?.()]) }),
    DescriptionsItem: defineComponent({ props: { label: { type: String, default: '' } }, setup: (props, { slots }) => () => h('div', [props.label, slots.default?.()]) }),
    FormItem: defineComponent({ props: { label: { type: String, default: '' } }, setup: (props, { slots }) => () => h('div', [props.label, slots.default?.()]) }),
    Input: defineComponent({ emits: ['update:value'], setup: (_, { emit }) => () => h('input', { type: 'text', onInput: (e: Event) => emit('update:value', (e.target as HTMLInputElement).value) }) }),
    Modal: Object.assign(modal, { confirm: ({ onOk }: { onOk: () => void }) => onOk() }),
    message: { success: ctx.success, error: ctx.error, warning: ctx.warning },
  };
});

let app: App;
let host: HTMLDivElement;
async function settle() {
  for (let i = 0; i < 20; i++) await Promise.resolve();
  await nextTick();
}
function click(label: string) {
  const button = [...host.querySelectorAll('button')].find((item) => item.textContent?.trim() === label);
  if (!button) throw new Error(`找不到按钮：${label}`);
  button.click();
}
async function mount() {
  host = document.createElement('div');
  document.body.append(host);
  app = createApp(Workbench);
  app.mount(host);
  await settle();
}
beforeEach(() => {
  vi.resetAllMocks();
  ctx.route = reactive({ path: '/workbench', query: { workItemId: '101' } });
  ctx.lock.mockResolvedValue({ granted: true });
  ctx.approvers.mockResolvedValue({ review: ['9007199254740993'] });
  api.getDraftOperations.mockResolvedValue([]);
  api.applyDraftOperations.mockResolvedValue({ serverVersion: 2 });
  api.submitWorkItem.mockResolvedValue({ success: true, attemptNo: 1, serverVersion: 3 });
  api.getDraftSnapshot.mockImplementation(async (id: string) => ({
    workItemId: id, serverVersion: id === '101' ? 1 : 8, editable: true, status: 1,
    fieldSchema: '[{"fieldCode":"qty","name":"数量"}]',
    rows: [{ rowId: 'row-1', data: { qty: '10' } }],
  }));
});
afterEach(() => { app?.unmount(); host?.remove(); });

describe('填报工作台保存和提交', () => {
  it('保存失败后阻止提交，保留整批操作并以原操作号重试', async () => {
    api.applyDraftOperations.mockRejectedValueOnce(new Error('请求失败')).mockRejectedValueOnce(new Error('请求失败'));
    await mount();
    click('更改数量');
    click('提交审批');
    await settle();
    expect(api.submitWorkItem).not.toHaveBeenCalled();
    expect(host.textContent).toContain('未同步 1');
    expect(api.getDraftSnapshot).toHaveBeenCalledTimes(1);
    click('重试保存');
    await settle();
    expect(api.applyDraftOperations.mock.calls[2]).toEqual(api.applyDraftOperations.mock.calls[0]);
    expect(host.textContent).toContain('未同步 0');
    click('提交审批');
    await settle();
    expect(api.submitWorkItem).toHaveBeenCalledWith('101', expect.objectContaining({ expectedVersion: 2, startUserSelectAssignees: { review: ['9007199254740993'] } }));
  });

  it('切换工作项时等待原工作项的保存，迟到的确认不能更改另一工作项版本', async () => {
    let acknowledge!: (r: { serverVersion: number }) => void;
    api.applyDraftOperations.mockReturnValueOnce(new Promise((resolve) => { acknowledge = resolve; }));
    await mount();
    click('更改数量');
    const guard = ctx.update.mock.calls[0]![0];
    const navigation = guard({ query: { workItemId: '102' } }, { query: { workItemId: '101' } });
    await settle();
    expect(api.applyDraftOperations).toHaveBeenCalledWith('101', expect.objectContaining({ expectedVersion: 1 }));
    // 强制触发路由变化，验证迟到的旧请求确认也无法回写新视图。
    ctx.route.query.workItemId = '102';
    await settle();
    acknowledge({ serverVersion: 50 });
    await navigation;
    await settle();
    expect(host.textContent).toContain('版本 8');
    expect(api.applyDraftOperations).toHaveBeenCalledTimes(1);
  });

  it('保存等待编辑锁期间强制切换，旧批次永远不会发送给新工作项', async () => {
    let release!: (result: { granted: boolean }) => void;
    ctx.lock.mockReturnValueOnce(new Promise((resolve) => { release = resolve; }));
    await mount();
    click('更改数量');
    const guard = ctx.update.mock.calls[0]![0];
    const saving = guard({ query: { workItemId: '102' } }, { query: { workItemId: '101' } });
    await settle();
    expect(ctx.lock).toHaveBeenCalledTimes(1);
    ctx.route.query.workItemId = '102';
    await settle();
    release({ granted: true });
    await saving;
    expect(api.applyDraftOperations).not.toHaveBeenCalled();
    expect(host.textContent).toContain('版本 8');
  });

  it('允许提交人撤回待启动的提交，同一工作项的其他提交人不能代为撤回', async () => {
    api.getSubmissionsByWorkItem.mockResolvedValue([
      { id: 5, approvalStatus: 0, submitterUserId: 7 },
      { id: 6, approvalStatus: 0, submitterUserId: 8 },
      { id: 7, approvalStatus: 2, submitterUserId: 7 },
    ]);
    await mount();
    click('提交历史');
    await settle();
    expect([...host.querySelectorAll('button')].filter((item) => item.textContent?.trim() === '撤回')).toHaveLength(1);
    click('撤回');
    await settle();
    expect(api.withdrawSubmission).toHaveBeenCalledWith(5, '提交人撤回');
  });

  it('审批人选择取消后保留草稿，不发送提交请求', async () => {
    ctx.approvers.mockResolvedValueOnce(null);
    await mount();
    click('提交审批');
    await settle();
    expect(ctx.approvers).toHaveBeenCalledWith('101', false);
    expect(api.submitWorkItem).not.toHaveBeenCalled();
  });

  it('提交历史显示启动失败原因及重试时间，仅本人失败的提交允许重新投递', async () => {
    const id = '9007199254740993';
    api.getSubmissionsByWorkItem.mockResolvedValueOnce([
      { id, approvalStatus: 0, submitterUserId: 7, startDeliveryStatus: 3, startFailureReason: '流程服务超时', startNextRetryTime: 1000 },
      { id: 6, approvalStatus: 0, submitterUserId: 8, startDeliveryStatus: 3 },
      { id: 7, approvalStatus: 0, submitterUserId: 7, startDeliveryStatus: 1 },
    ]).mockResolvedValue([{ id, approvalStatus: 0, submitterUserId: 7, startDeliveryStatus: 0 }]);
    await mount();
    click('提交历史');
    await settle();
    expect(host.textContent).toContain('流程服务超时');
    expect(host.textContent).toContain('下次重试');
    expect(host.textContent).toContain('正在启动审批');
    expect([...host.querySelectorAll('button')].filter((item) => item.textContent?.trim() === '重试启动审批')).toHaveLength(1);
    click('重试启动审批');
    await settle();
    expect(api.retryApprovalStart).toHaveBeenCalledWith(id);
    expect(host.textContent).toContain('等待投递审批请求');
    expect(host.textContent).not.toContain('重试启动审批');
  });

  it('校验失败后按服务端新版本保存第一次修正', async () => {
    api.submitWorkItem.mockResolvedValueOnce({ success: false, serverVersion: 2, issues: [{ severity: 1, message: '数量必填' }] });
    await mount();
    click('提交审批');
    await settle();
    click('更改数量');
    click('提交审批');
    await settle();
    expect(api.applyDraftOperations).toHaveBeenCalledWith('101', expect.objectContaining({ expectedVersion: 2 }));
  });

  it('有草稿的零上报只提交一次清空意图，失败时不删除行或重载编辑器', async () => {
    api.submitWorkItem.mockRejectedValueOnce(new Error('下级未完成'));
    await mount();
    click('零上报');
    await settle();
    const input = host.querySelector<HTMLInputElement>('section input')!;
    input.value = '本期无数据';
    input.dispatchEvent(new Event('input'));
    click('确认清空并零上报');
    await settle();
    expect(api.applyDraftOperations).not.toHaveBeenCalled();
    expect(api.submitWorkItem).toHaveBeenCalledWith('101', {
      clearDraftRows: true, expectedVersion: 1, emptyReason: '本期无数据', submissionType: 2,
      startUserSelectAssignees: { review: ['9007199254740993'] },
    });
    expect(ctx.approvers).toHaveBeenCalledWith('101', true);
    expect(api.getDraftSnapshot).toHaveBeenCalledTimes(1);
    expect(host.textContent).toContain('1 行数据');
  });
});
