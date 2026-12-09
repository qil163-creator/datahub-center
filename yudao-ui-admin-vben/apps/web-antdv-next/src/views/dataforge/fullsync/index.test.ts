/* eslint-disable vue/one-component-per-file -- 使用组件替身验证列表网格与批量操作。 */
import type { App } from 'vue';

import { createApp, defineComponent, h, nextTick, ref } from 'vue';

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import FullSync from './index.vue';

const harness = vi.hoisted(() => ({
  options: undefined as any,
  confirm: undefined as any,
  page: vi.fn(),
  detail: vi.fn(),
  hasAccess: vi.fn<(codes: string[]) => boolean>(),
  save: vi.fn(),
  schedule: vi.fn(),
  stream: vi.fn(),
  instance: vi.fn(),
  run: vi.fn(),
  publish: vi.fn(),
  unpublish: vi.fn(),
  reconcile: vi.fn(),
  error: vi.fn(),
  warning: vi.fn(),
  success: vi.fn(),
  remove: vi.fn(),
  clear: vi.fn(),
  push: vi.fn(),
}));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: harness.push }) }));
vi.mock('@vben/access', () => ({ useAccess: () => ({ hasAccessByCodes: harness.hasAccess }) }));
vi.mock('@vben/common-ui', () => ({
  Page: defineComponent({ setup: (_, { slots }) => () => h('div', slots.default?.()) }),
}));
vi.mock('@vben/icons', () => ({ IconifyIcon: defineComponent({ setup: () => () => h('i') }) }));
vi.mock('@vben/utils', () => ({ formatDate: () => '-' }));
vi.mock('#/api/request', () => ({ requestClient: {} }));
vi.mock('./use-scope', () => ({
  useFullSyncScope: () => ({ active: ref(true), scope: ref('session') }),
}));
vi.mock('#/hooks/use-object-request', () => ({
  useObjectRequest: () => ({ begin: () => () => true }),
}));
vi.mock('#/api/dataforge/fullsync', async (importOriginal) => ({
  ...await importOriginal<typeof import('#/api/dataforge/fullsync')>(),
  publishWizard: harness.publish,
  unpublishWizard: harness.unpublish,
  reconcileWizard: harness.reconcile,
  runWizardOnce: harness.run,
  scheduleWizard: harness.schedule,
  streamWizard: harness.stream,
  getWizardInstance: harness.instance,
  getWizardPage: harness.page,
  deleteWizard: harness.remove,
  getDatabaseOptions: vi.fn(async () => [
    { id: '9007199254740994', name: '订单源库', productId: 'postgres', type: '订单关系库' },
    { id: 2, name: '汇总库', productId: 'mysql', type: '汇总关系库' },
    { id: 3, name: '自定义连接', productId: 'custom', type: '自定义类型' },
  ]),
  getResponsibleUsers: vi.fn(async () => []),
  getWizard: harness.detail,
  saveWizardStep: harness.save,
}));
vi.mock('antdv-next', () => {
  const Container = defineComponent({ setup: (_, { slots }) => () => h('div', slots.default?.()) });
  const Button = defineComponent({
    props: { disabled: Boolean },
    setup: (props, { slots }) => () => h('button', { disabled: props.disabled }, slots.default?.()),
  });
  const Switch = defineComponent({
    props: { checked: Boolean, disabled: Boolean, loading: Boolean },
    emits: ['change'],
    setup: (props, { emit }) => () => h('button', {
      role: 'switch',
      'aria-busy': props.loading,
      'aria-checked': props.checked,
      disabled: props.disabled,
      onClick: () => emit('change', !props.checked),
    }),
  });
  return {
    Alert: Container, Button, Dropdown: Container, Input: Container, Menu: Container,
    MenuItem: Button, Select: Container, Switch, Tooltip: Container,
    message: { success: harness.success, error: harness.error, warning: harness.warning },
    Modal: { confirm: (options: any) => { harness.confirm = options; } },
  };
});
vi.mock('#/adapter/vxe-table', async () => {
  const { ACTION_ICON } = await import('#/components/table-action/icons');
  const { TableActionStub } = await import('#/components/table-action/testing');
  return {
    ACTION_ICON,
    NativeVxeButton: defineComponent({ setup: () => () => h('button') }),
    TableAction: TableActionStub,
    useVbenVxeGrid: (options: any) => {
      harness.options = options;
      return [
        defineComponent({
          props: { tableData: { type: Array, default: () => [] } },
          setup: (props, { slots }) => () => h('div', [
            h('div', { class: 'test-toolbar' }, slots['toolbar-tools']?.()),
            props.tableData.map((row) => slots.info?.({ row })),
            props.tableData.map((row) => slots.link?.({ row })),
            props.tableData.map((row) => slots.state?.({ row })),
            props.tableData.map((row) => h('div', { class: 'test-strategy' }, slots.schedule?.({ row }))),
            props.tableData.map((row) =>
              h('div', { class: 'test-row-actions' }, slots.actions?.({ row })),
            ),
            slots.pager?.(),
          ]),
        }),
        { grid: { clearCheckboxRow: harness.clear }, setLoading: vi.fn() },
      ];
    },
  };
});
vi.mock('#/components/list-pagination/index.vue', () => ({
  default: defineComponent({ setup: () => () => null }),
}));
vi.mock('./modules/reference-icon.vue', () => ({
  default: defineComponent({ setup: () => () => h('i') }),
}));

let app: App;
let host: HTMLDivElement;
const row = {
  id: '9007199254740993',
  revision: 7,
  status: 'DRAFT',
  config: { taskName: '测试', executionMethod: 'CRON', scheduleEnabled: false, taskStatus: 0 },
};
const published = {
  ...row,
  status: 'SUBMITTED',
  config: { ...row.config, executionMode: 'DOLPHIN_SEATUNNEL', taskStatus: 1 },
};
// 已发布、尚未启动的实时同步任务。
const realtime = {
  ...published,
  dsWorkflowCode: '601',
  config: { ...published.config, executionMethod: 'REALTIME', cdcStartupMode: 'INITIAL', cdcSyncDelete: true },
};
// 已启动的实时同步任务：期望运行，901 是最近一次启动产生的调度实例。
const started = { ...realtime, dsInstanceId: 901, config: { ...realtime.config, scheduleEnabled: true } };
const stopped = { ...started, config: { ...started.config, scheduleEnabled: false } };

function stateSwitch(label: string) {
  return host.querySelector<HTMLButtonElement>(`[role="switch"][aria-label^="${label}"]`)!;
}
function expectPublication(label: string, checked: boolean) {
  const control = stateSwitch('任务状态');
  expect(control.getAttribute('aria-checked')).toBe(String(checked));
  expect(control.getAttribute('aria-label')).toContain(label);
  expect(control.closest('.fs-state')?.getAttribute('title')).toContain(label);
}
function menu() {
  return [...host.querySelectorAll<HTMLButtonElement>('[data-more-action]')].map((item) => item.textContent);
}
function menuItem(label: string) {
  return host.querySelector<HTMLButtonElement>(`[data-more-action="${label}"]`)!;
}
async function refresh() {
  await harness.options.gridOptions.toolbarConfig.refreshOptions.queryMethod();
  await nextTick();
}
function instanceStatus(status: string) {
  harness.instance.mockResolvedValue({ id: 901, name: '实时同步', status });
}

beforeEach(async () => {
  vi.clearAllMocks();
  harness.confirm = undefined;
  harness.hasAccess.mockReturnValue(true);
  harness.page.mockResolvedValue({ list: [row], total: 1 });
  harness.remove.mockResolvedValue(undefined);
  instanceStatus('RUNNING');
  host = document.createElement('div');
  document.body.append(host);
  app = createApp(FullSync);
  app.mount(host);
  for (let i = 0; i < 4; i++) { await Promise.resolve(); await nextTick(); }
});
afterEach(() => { app.unmount(); host.remove(); vi.useRealTimers(); });

describe('整库同步列表列布局', () => {
  it.each(['info', 'schedule', 'responsible', 'creator'])('多行列 %s 左对齐', (field) => {
    expect(harness.options.gridOptions.columns).toContainEqual(
      expect.objectContaining({ field, align: 'left' }),
    );
  });
  it('策略与调度展示中文执行策略、每日执行时间，并可查看原始 Cron', async () => {
    const cron = '0 15 9 * * ?';
    harness.page.mockResolvedValue({ list: [{
      ...published, config: { ...published.config, cron, executionStrategy: 'SERIAL_WAIT' },
    }], total: 1 });
    await refresh();
    const cell = host.querySelector('.test-strategy')!;
    expect(cell.textContent).toContain('串行等待');
    const schedule = cell.querySelector('.fs-schedule')!;
    expect(schedule.textContent).toContain('每天 09:15 执行');
    expect(schedule.getAttribute('title')).toContain('每天 09:15 执行');
    expect(schedule.getAttribute('title')).toContain(cron);
  });
  it('复杂 Cron 原样保留，手动和实时任务显示各自的执行方式', async () => {
    const cron = '0 0 8 ? * MON-FRI';
    harness.page.mockResolvedValue({ list: [
      { ...published, config: { ...published.config, cron } },
      { ...published, id: '2', config: { ...published.config, cron, executionMethod: 'MANUAL' } },
      { ...realtime, id: '3' },
    ], total: 3 });
    await refresh();
    const [periodic, manual, stream] = host.querySelectorAll('.test-strategy');
    expect(periodic?.querySelector('.fs-schedule')?.getAttribute('title')).toContain(cron);
    expect(manual?.textContent).toContain('手动执行');
    expect(manual?.textContent).not.toContain(cron);
    expect(stream?.textContent).toContain('实时同步');
  });
});

describe('整库同步列表数据链路', () => {
  it.each([
    {
      label: '源库和目标库展示各自的产品图标',
      sourceDatabaseId: '9007199254740994',
      targetDatabaseId: '2',
      expected: [
        ['订单源库', '/connection-icons/postgresql.svg'],
        ['汇总库', '/connection-icons/mysql.svg'],
      ],
    },
    {
      label: '未知类型和缺失连接使用通用图标并保留名称回显',
      sourceDatabaseId: '3',
      targetDatabaseId: '4',
      expected: [
        ['自定义连接', '/connection-icons/database.png'],
        ['数据连接 4', '/connection-icons/database.png'],
      ],
    },
  ])('$label', async ({ sourceDatabaseId, targetDatabaseId, expected }) => {
    harness.page.mockResolvedValue({
      list: [{ ...row, config: { ...row.config, sourceDatabaseId, targetDatabaseId } }],
      total: 1,
    });
    await harness.options.gridOptions.toolbarConfig.refreshOptions.queryMethod();
    await nextTick();

    const endpoints = [...host.querySelectorAll('.fs-data-link .fs-db-name')];
    expect(endpoints.map((endpoint) => [
      endpoint.textContent?.trim(),
      endpoint.firstElementChild?.getAttribute('src'),
    ])).toEqual(expected);
  });
});

describe('整库同步列表运行状态', () => {
  it('已发布的 SeaTunnel 周期任务通过实际调度接口开关', async () => {
    const task = { ...published, dsWorkflowCode: '501' };
    const scheduled = {
      ...task,
      config: { ...task.config, scheduleEnabled: true },
    };
    harness.page.mockResolvedValue({ list: [task], total: 1 });
    harness.detail.mockResolvedValue(task);
    harness.schedule.mockImplementation(async () => {
      harness.page.mockResolvedValue({ list: [scheduled], total: 1 });
      return scheduled;
    });
    await harness.options.gridOptions.toolbarConfig.refreshOptions.queryMethod();
    await nextTick();

    expectPublication('已发布', true);
    expect(stateSwitch('任务状态').disabled).toBe(false);
    stateSwitch('调度状态').click();
    await nextTick();
    expect(stateSwitch('调度状态').getAttribute('aria-busy')).toBe('true');

    await vi.waitFor(() => {
      expect(stateSwitch('调度状态').getAttribute('aria-checked')).toBe('true');
    });
    expect(harness.schedule).toHaveBeenCalledWith(row.id, row.revision, true);
    expect(stateSwitch('任务状态').disabled).toBe(true);
    expect(stateSwitch('任务状态').closest('.fs-state')?.getAttribute('title')).toContain('请先关闭周期调度');
    expect(harness.save).not.toHaveBeenCalled();
    expect(harness.unpublish).not.toHaveBeenCalled();
    expect(harness.run).not.toHaveBeenCalled();
  });
  it('草稿不能开启调度', () => {
    expectPublication('草稿', false);
    expect(stateSwitch('任务状态').disabled).toBe(false);
    expect(stateSwitch('调度状态').disabled).toBe(true);
    expect(harness.save).not.toHaveBeenCalled();
    expect(harness.schedule).not.toHaveBeenCalled();
  });
  it('缺少调度权限时仍可取消发布，周期调度开关不可用', async () => {
    harness.hasAccess.mockImplementation((codes) => !codes.includes('dataforge:full-sync:schedule'));
    harness.page.mockResolvedValue({ list: [{ ...published, dsWorkflowCode: '501' }], total: 1 });
    await refresh();
    expect(stateSwitch('任务状态').disabled).toBe(false);
    expect(stateSwitch('调度状态').disabled).toBe(true);
    stateSwitch('调度状态').click();
    expect(harness.schedule).not.toHaveBeenCalled();
  });

  it('已发布的手动 SeaTunnel 任务可执行一次，周期调度开关不可用', async () => {
    const managed = {
      ...published,
      config: { ...published.config, executionMethod: 'MANUAL' },
    };
    harness.page.mockResolvedValue({ list: [managed], total: 1 });
    harness.run.mockResolvedValue(managed);
    await harness.options.gridOptions.toolbarConfig.refreshOptions.queryMethod();
    await nextTick();

    expect(stateSwitch('调度状态').disabled).toBe(true);
    const run = [...host.querySelectorAll('button')].find((button) => button.textContent === '执行一次');
    expect(run?.disabled).toBe(false);
    run?.click();
    await harness.confirm.onOk();

    expect(harness.run).toHaveBeenCalledWith(row.id, row.revision);
    expect(harness.schedule).not.toHaveBeenCalled();
  });

  describe('执行过的手动任务', () => {
    // 手动任务只做一次全量追加；901 是上一次执行产生的调度实例。
    const executed = {
      ...published,
      dsWorkflowCode: '501',
      dsInstanceId: 901,
      repeatable: false,
      config: { ...published.config, executionMethod: 'MANUAL' },
    };
    beforeEach(async () => {
      harness.page.mockResolvedValue({ list: [executed], total: 1 });
      harness.run.mockResolvedValue(executed);
      await refresh();
    });

    it('上次失败时，确认后带确认标记重新执行，并提醒目标数据不会自动清理', async () => {
      instanceStatus('FAILURE');

      expect(menuItem('执行一次').disabled).toBe(false);
      menuItem('执行一次').click();
      await vi.waitFor(() => expect(harness.confirm).toBeDefined());
      expect(harness.instance).toHaveBeenCalledWith(executed.id, 901, { silentError: true });
      expect(harness.confirm.content).toContain('再追加一遍');
      await harness.confirm.onOk();

      expect(harness.run).toHaveBeenCalledWith(executed.id, executed.revision, true);
    });

    it('上次已成功或仍在运行时不再执行，只说明原因', async () => {
      for (const [status, reason] of [['SUCCESS', '已经成功'], ['RUNNING', '尚未结束']] as const) {
        instanceStatus(status);
        menuItem('执行一次').click();
        await vi.waitFor(() =>
          expect(harness.warning).toHaveBeenCalledWith(expect.stringContaining(reason)));
      }

      expect(harness.confirm).toBeUndefined();
      expect(harness.run).not.toHaveBeenCalled();
    });

    it('读不到上次实例时仍可确认重新执行，由服务端判断', async () => {
      harness.instance.mockRejectedValue(new Error('实例已被清理'));

      menuItem('执行一次').click();
      await vi.waitFor(() => expect(harness.confirm).toBeDefined());
      await harness.confirm.onOk();

      expect(harness.run).toHaveBeenCalledWith(executed.id, executed.revision, true);
    });
  });

  it('发现最新配置已改为手动执行时，刷新并禁用调度开关', async () => {
    harness.page.mockResolvedValue({ list: [published], total: 1 });
    await harness.options.gridOptions.toolbarConfig.refreshOptions.queryMethod();
    await nextTick();
    const manual = { ...published, config: { ...published.config, executionMethod: 'MANUAL', scheduleEnabled: true } };
    harness.detail.mockResolvedValue(manual);
    harness.page.mockResolvedValue({ list: [manual], total: 1 });

    stateSwitch('调度状态').click();
    await vi.waitFor(() => {
      expect(stateSwitch('调度状态').closest('.fs-state')?.getAttribute('title'))
        .toBe('手动执行任务无需开启调度');
    });

    expect(harness.save).not.toHaveBeenCalled();
    expect(harness.schedule).not.toHaveBeenCalled();
    expect(stateSwitch('调度状态').disabled).toBe(true);
    expect(stateSwitch('调度状态').getAttribute('aria-checked')).toBe('false');
  });
});

describe('整库同步列表实时同步', () => {
  it('已发布的实时任务用启停接口启动，不提供调度开关和执行一次', async () => {
    harness.page.mockResolvedValue({ list: [realtime], total: 1 });
    harness.detail.mockResolvedValue(realtime);
    harness.stream.mockImplementation(async () => {
      harness.page.mockResolvedValue({ list: [started], total: 1 });
      return started;
    });
    await refresh();

    expect(stateSwitch('调度状态')).toBeNull();
    expectPublication('已发布', true);
    expect(host.querySelectorAll('.fs-state')).toHaveLength(2);
    expect(stateSwitch('实时同步').closest('.fs-state')?.textContent).toContain('未启动');
    expect(menu()).toEqual(['重新同步', '同步实例', '删除任务']);
    expect(harness.instance).not.toHaveBeenCalled();
    stateSwitch('实时同步').click();
    await vi.waitFor(() => expect(stateSwitch('实时同步').getAttribute('aria-checked')).toBe('true'));

    expect(harness.stream).toHaveBeenCalledWith(row.id, row.revision, true);
    expect(harness.schedule).not.toHaveBeenCalled();
    expect(harness.run).not.toHaveBeenCalled();
    await vi.waitFor(() => expect(host.textContent).toContain('运行中'));
    expect(harness.instance).toHaveBeenCalledWith(row.id, 901, { silentError: true });
  });

  it('运行中的实时任务关闭开关即停止，运行和停止期间不能重新同步或取消发布', async () => {
    harness.page.mockResolvedValue({ list: [started], total: 1 });
    harness.detail.mockResolvedValue(started);
    harness.stream.mockImplementation(async () => {
      harness.page.mockResolvedValue({ list: [stopped], total: 1 });
      instanceStatus('STOP_REQUESTED');
      return stopped;
    });
    await refresh();
    await vi.waitFor(() => expect(host.textContent).toContain('运行中'));
    expect(menu()).toEqual(['重新同步', '同步实例', '删除任务']);
    expect(menuItem('重新同步').disabled).toBe(true);
    expect(stateSwitch('任务状态').disabled).toBe(true);
    expect(stateSwitch('任务状态').closest('.fs-state')?.getAttribute('title')).toContain('请先停止实时同步');

    stateSwitch('实时同步').click();
    await vi.waitFor(() => expect(stateSwitch('实时同步').getAttribute('aria-checked')).toBe('false'));

    expect(harness.stream).toHaveBeenCalledWith(row.id, row.revision, false);
    await vi.waitFor(() => expect(host.textContent).toContain('停止中'));
    expect(menuItem('重新同步').disabled).toBe(true);
    expect(stateSwitch('任务状态').disabled).toBe(true);
  });

  it('停止过程中定时刷新实例状态，实例结束后显示已停止并允许重新同步', async () => {
    vi.useFakeTimers();
    harness.page.mockResolvedValue({ list: [stopped], total: 1 });
    instanceStatus('STOP_REQUESTED');
    await refresh();
    await vi.waitFor(() => expect(host.textContent).toContain('停止中'));
    const pageCalls = harness.page.mock.calls.length;

    instanceStatus('STOPPED');
    await vi.advanceTimersByTimeAsync(3000);
    await vi.waitFor(() => expect(host.textContent).toContain('已停止'));

    expect(harness.page).toHaveBeenCalledTimes(pageCalls);
    expect(menuItem('重新同步').disabled).toBe(false);
    const instanceCalls = harness.instance.mock.calls.length;
    await vi.advanceTimersByTimeAsync(9000);
    expect(harness.instance).toHaveBeenCalledTimes(instanceCalls);
  });

  it('期望运行但实例已结束时显示已中断，可从断点恢复运行', async () => {
    harness.page.mockResolvedValue({ list: [started], total: 1 });
    harness.stream.mockResolvedValue(started);
    instanceStatus('FAILURE');
    await refresh();
    await vi.waitFor(() => expect(host.textContent).toContain('已中断'));

    expect(menu()).toEqual(['恢复运行', '重新同步', '同步实例', '删除任务']);
    expect(stateSwitch('实时同步').getAttribute('aria-checked')).toBe('true');
    menuItem('恢复运行').click();
    expect(harness.stream).not.toHaveBeenCalled();
    expect(harness.confirm.content).toContain('从上次同步到的位置继续');
    await harness.confirm.onOk();

    expect(harness.stream).toHaveBeenCalledTimes(1);
    expect(harness.stream).toHaveBeenCalledWith(row.id, row.revision, true);
  });

  it.each([
    { mode: 'INITIAL', warning: '重新同步全部现有数据后继续同步变更' },
    { mode: 'LATEST', warning: '停止期间的变更不会补上' },
  ])('已停止的任务重新同步前按启动方式 $mode 说明后果，确认后放弃断点启动', async ({ mode, warning }) => {
    const task = { ...stopped, config: { ...stopped.config, cdcStartupMode: mode } };
    harness.page.mockResolvedValue({ list: [task], total: 1 });
    harness.stream.mockResolvedValue(task);
    instanceStatus('STOPPED');
    await refresh();
    await vi.waitFor(() => expect(host.textContent).toContain('已停止'));

    expect(menu()).toEqual(['重新同步', '同步实例', '删除任务']);
    menuItem('重新同步').click();
    expect(harness.confirm.content).toContain(warning);
    expect(harness.stream).not.toHaveBeenCalled();
    await harness.confirm.onOk();

    expect(harness.stream).toHaveBeenCalledWith(row.id, row.revision, true, true);
  });

  it('实例状态读取失败时按期望状态显示，期望运行的任务不能重新同步', async () => {
    harness.page.mockResolvedValue({ list: [started], total: 1 });
    harness.instance.mockRejectedValue(new Error('调度器不可用'));
    await refresh();
    await vi.waitFor(() => expect(harness.instance).toHaveBeenCalled());
    await nextTick();

    expect(host.textContent).toContain('已启动');
    expect(menu()).toEqual(['重新同步', '同步实例', '删除任务']);
    expect(menuItem('重新同步').disabled).toBe(true);
    expect(stateSwitch('实时同步').disabled).toBe(false);
  });

  it('没有运行权限时不能启停实时同步，也不提供重新同步', async () => {
    harness.hasAccess.mockImplementation((codes) => !codes.includes('dataforge:full-sync:run'));
    harness.page.mockResolvedValue({ list: [stopped], total: 1 });
    instanceStatus('STOPPED');
    await refresh();
    await vi.waitFor(() => expect(host.textContent).toContain('已停止'));

    expect(stateSwitch('实时同步').disabled).toBe(true);
    expect(menu()).toEqual(['同步实例', '删除任务']);
    stateSwitch('实时同步').click();
    await nextTick();
    expect(harness.stream).not.toHaveBeenCalled();
  });

  it('开关操作前发现任务已改为周期执行时只刷新，不调用启停接口', async () => {
    harness.page.mockResolvedValue({ list: [realtime], total: 1 });
    await refresh();
    const periodic = { ...published, dsWorkflowCode: '601' };
    harness.detail.mockResolvedValue(periodic);
    harness.page.mockResolvedValue({ list: [periodic], total: 1 });

    stateSwitch('实时同步').click();
    await vi.waitFor(() => expect(stateSwitch('调度状态')).not.toBeNull());

    expect(harness.stream).not.toHaveBeenCalled();
    expect(harness.schedule).not.toHaveBeenCalled();
  });

  it('历史已下线的实时任务通过任务状态开关重新发布，保留同步实例且不启动同步', async () => {
    const offline = { ...realtime, config: { ...realtime.config, taskStatus: 0 } };
    harness.page.mockResolvedValue({ list: [offline], total: 1 });
    await refresh();

    expect(stateSwitch('实时同步').disabled).toBe(true);
    expect(host.textContent).not.toContain('运行状态');
    expect(menu()).toEqual(['同步实例', '删除任务']);
    expectPublication('已下线', false);
    expect(menuItem('删除任务').disabled).toBe(true);
    expect(harness.instance).not.toHaveBeenCalled();
    stateSwitch('任务状态').click();
    expect(harness.confirm.okText).toBe('重新发布');
    expect(harness.publish).not.toHaveBeenCalled();
    harness.publish.mockResolvedValueOnce(realtime);
    harness.page.mockResolvedValue({ list: [realtime], total: 1 });
    await harness.confirm.onOk();
    await nextTick();
    expect(harness.publish).toHaveBeenCalledExactlyOnceWith(offline.id, offline.revision);
    expectPublication('已发布', true);
    expect(stateSwitch('实时同步').getAttribute('aria-checked')).toBe('false');
    expect(harness.stream).not.toHaveBeenCalled();
    expect(harness.schedule).not.toHaveBeenCalled();
  });
});

describe('整库同步列表行操作', () => {
  it('通过任务状态开关确认发布及取消发布，任务按服务端状态切换且不启动同步', async () => {
    const released = { ...published, dsWorkflowCode: '88', revision: '9007199254740995' };
    const restored = { ...row, dsWorkflowCode: released.dsWorkflowCode, revision: '9007199254740996' };
    const edit = () => host.querySelector<HTMLButtonElement>('[data-row-action="配置任务"]')!;
    expectPublication('草稿', false);
    expect(edit().disabled).toBe(false);
    stateSwitch('任务状态').click();
    expect(harness.confirm.title).toContain('发布');
    expectPublication('草稿', false);
    expect(harness.publish).not.toHaveBeenCalled();
    let release!: (result: typeof released) => void;
    harness.publish.mockImplementationOnce(() => new Promise((resolve) => { release = resolve; }));
    const submission = harness.confirm.onOk();
    await nextTick();
    expect(stateSwitch('任务状态').disabled).toBe(true);
    expect(edit().disabled).toBe(true);
    await harness.confirm.onOk();
    expect(harness.publish).toHaveBeenCalledExactlyOnceWith(row.id, row.revision);
    harness.page.mockResolvedValue({ list: [released], total: 1 });
    release(released);
    await submission;
    await nextTick();
    expect(harness.success).toHaveBeenCalledWith('任务已发布');
    expectPublication('已发布', true);
    expect(edit().disabled).toBe(true);
    expect(menuItem('删除任务').disabled).toBe(true);
    expect(menu()).toEqual(['执行一次', '同步实例', '删除任务']);
    stateSwitch('任务状态').click();
    expect(harness.confirm.title).toContain('取消发布');
    expect(harness.unpublish).not.toHaveBeenCalled();
    harness.unpublish.mockResolvedValueOnce(restored);
    harness.page.mockResolvedValue({ list: [restored], total: 1 });
    await harness.confirm.onOk();
    await nextTick();
    expect(harness.unpublish).toHaveBeenCalledExactlyOnceWith(row.id, released.revision);
    expect(harness.success).toHaveBeenCalledWith('已取消发布，任务已返回草稿');
    expectPublication('草稿', false);
    expect(edit().disabled).toBe(false);
    expect(menuItem('删除任务').disabled).toBe(false);
    expect(menu()).toEqual(['同步实例', '删除任务']);
    expect(harness.run).not.toHaveBeenCalled();
    expect(harness.stream).not.toHaveBeenCalled();
    expect(harness.schedule).not.toHaveBeenCalled();
  });

  it('撤销发布权限后确认不提交，重新读取列表后禁用任务状态开关', async () => {
    stateSwitch('任务状态').click();
    harness.hasAccess.mockImplementation((codes) => !codes.includes('dataforge:full-sync:release'));
    await harness.confirm.onOk();
    expect(harness.publish).not.toHaveBeenCalled();
    harness.page.mockResolvedValue({ list: [{ ...row }], total: 1 });
    await refresh();
    expect(menuItem('发布')).toBeNull();
    expect(stateSwitch('任务状态').disabled).toBe(true);
  });

  it('发布异常后不重复请求层错误提示，刷新为待核对并禁用删除', async () => {
    stateSwitch('任务状态').click();
    harness.publish.mockRejectedValueOnce(new Error('调度端未确认'));
    harness.page.mockResolvedValue({ list: [{ ...row, status: 'UNKNOWN' }], total: 1 });
    await harness.confirm.onOk();
    await nextTick();
    expect(harness.success).not.toHaveBeenCalled();
    expect(harness.error).not.toHaveBeenCalled();
    expect(menuItem('删除任务').disabled).toBe(true);
    expectPublication('结果待核对', false);
    expect(stateSwitch('任务状态').disabled).toBe(true);
  });

  it('点击任务名称和详情都打开当前任务详情', () => {
    const buttons = [...host.querySelectorAll('button')];
    const title = buttons.find((button) => button.textContent?.trim() === row.config.taskName);
    const details = buttons.find((button) => button.textContent === '详情');
    const route = {
      name: 'DataforgeFullSyncDetail',
      params: { id: row.id },
      query: {},
    };

    expect(title).toBeDefined();
    title!.click();
    expect(harness.push).toHaveBeenNthCalledWith(1, route);
    details!.click();
    expect(harness.push).toHaveBeenNthCalledWith(2, route);
  });

  it('依次展示配置任务、详情和更多，删除草稿需要确认', async () => {
    const group = host.querySelector('.test-row-actions')!;
    const direct = [...group.querySelectorAll('[data-row-action]')];
    expect(direct.map((button) => button.textContent)).toEqual(['配置任务', '详情']);

    const menu = [...group.querySelectorAll<HTMLButtonElement>('[data-more-action]')];
    expect(menu.map((button) => button.textContent)).toEqual(['删除任务']);
    expect(menu[0]!.dataset.danger).toBeDefined();
    menu[0]!.click();
    expect(harness.remove).not.toHaveBeenCalled();
    await harness.confirm.onOk();
    expect(harness.remove).toHaveBeenCalledWith(row.id, row.revision);
  });

  it('删除启动过的实时任务时，确认框写明需要另行清理的复制槽和发布', async () => {
    const stream = {
      ...row,
      dsWorkflowCode: '601',
      streamRunNo: 2,
      streamSlotName: 'dh_full_sync_42',
      config: { ...row.config, executionMethod: 'REALTIME' },
    };
    harness.page.mockResolvedValue({ list: [stream], total: 1 });
    await refresh();

    menuItem('删除任务').click();

    expect(harness.confirm.content).toContain('dh_full_sync_42');
    expect(harness.confirm.content).toContain('数据库管理员');
  });

  it('没有启动过的任务删除时不提复制槽', async () => {
    const never = { ...row, streamRunNo: 0, streamSlotName: 'dh_full_sync_42', config: { ...row.config, executionMethod: 'REALTIME' } };
    harness.page.mockResolvedValue({ list: [never], total: 1 });
    await refresh();

    menuItem('删除任务').click();

    expect(harness.confirm.content).toBe('确认删除选中的 1 个整库同步配置？');
  });

  it('更多操作按状态显示对应图标，已提交或待核对任务的删除项位于末尾且禁用', async () => {
    const tasks = [
      { ...published, dsWorkflowCode: '501' },
      { ...published, id: '2', dsWorkflowCode: '502', config: { ...published.config, taskStatus: 0 } },
      { ...published, id: '3', status: 'UNKNOWN' },
    ];
    harness.page.mockResolvedValue({ list: tasks, total: tasks.length });
    await harness.options.gridOptions.toolbarConfig.refreshOptions.queryMethod();
    await nextTick();

    const groups = [...host.querySelectorAll('.test-row-actions')];
    const items = groups.map((group) =>
      [...group.querySelectorAll<HTMLButtonElement>('[data-more-action]')],
    );
    const history = ['同步实例', 'lucide:clock'];
    const remove = ['删除任务', 'lucide:trash-2'];
    expect(items.map((menu) => menu.map((button) => [
      button.textContent, button.querySelector('svg')?.dataset.icon,
    ]))).toEqual([
      [['执行一次', 'lucide:play'], history, remove],
      [history, remove],
      [['核对结果', 'lucide:file-check'], remove],
    ]);
    for (const menu of items) {
      expect(menu.at(-1)?.disabled).toBe(true);
      menu.at(-1)?.click();
    }
    expect(harness.confirm).toBeUndefined();
    expect(harness.remove).not.toHaveBeenCalled();
  });

  it('长时间停在提交中的任务按服务端标记提供核对结果，刚提交的不提供', async () => {
    const stuck = { ...published, id: '4', status: 'SUBMITTING', dsWorkflowCode: '504', reconcilable: true };
    const tasks = [stuck, { ...stuck, id: '5', reconcilable: false }];
    harness.page.mockResolvedValue({ list: tasks, total: tasks.length });
    harness.reconcile.mockResolvedValue({ ...stuck, status: 'SUBMITTED', reconcilable: false });
    await refresh();

    const menus = [...host.querySelectorAll('.test-row-actions')].map((group) =>
      [...group.querySelectorAll<HTMLButtonElement>('[data-more-action]')].map((item) => item.textContent));
    expect(menus[0]).toContain('核对结果');
    expect(menus[1]).not.toContain('核对结果');

    menuItem('核对结果').click();
    await harness.confirm.onOk();

    expect(harness.reconcile).toHaveBeenCalledWith('4', published.revision);
    expect(harness.success).toHaveBeenCalledWith('任务状态已恢复');
  });

  it('删除权限撤销后已有确认框不能提交，刷新后隐藏删除操作', async () => {
    host.querySelector<HTMLButtonElement>('[data-more-action="删除任务"]')!.click();
    harness.hasAccess.mockImplementation((codes) => !codes.includes('dataforge:full-sync:delete'));
    await harness.confirm.onOk();
    expect(harness.remove).not.toHaveBeenCalled();

    harness.page.mockResolvedValue({ list: [{ ...row }], total: 1 });
    await harness.options.gridOptions.toolbarConfig.refreshOptions.queryMethod();
    await nextTick();
    expect(host.querySelector('[data-more-action="删除任务"]')).toBeNull();
  });
});

describe('整库同步列表工具栏', () => {
  it('使用真实网格的列设置和刷新，并按状态限制复选框', async () => {
    const { gridOptions } = harness.options;
    expect(gridOptions.toolbarConfig.custom).toBe(true);
    expect(gridOptions.toolbarConfig.zoom).toBe(false);
    expect(gridOptions.columns.find((column: any) => column.field === 'actions').fixed).toBe('right');
    expect(gridOptions.checkboxConfig.checkMethod({ row })).toBe(true);
    expect(gridOptions.checkboxConfig.checkMethod({ row: { ...row, status: 'RUNNING' } })).toBe(false);
    const previous = harness.page.mock.calls.length;
    await gridOptions.toolbarConfig.refreshOptions.queryMethod();
    expect(harness.page).toHaveBeenCalledTimes(previous + 1);
    expect(harness.page.mock.lastCall?.[0]).toMatchObject({ pageNo: 1, pageSize: 10 });
  });

  it('保留无损编号的选中删除与成功后清空选择', async () => {
    const deleteButton = [
      ...host.querySelectorAll<HTMLButtonElement>('.test-toolbar button'),
    ].find((button) => button.textContent === '批量删除')!;
    expect(deleteButton.disabled).toBe(true);
    harness.options.gridEvents.checkboxChange({ records: [row] });
    await nextTick();
    expect(deleteButton.disabled).toBe(false);
    deleteButton.click();
    await harness.confirm.onOk();
    await nextTick();
    expect(harness.remove).toHaveBeenCalledWith(row.id, row.revision);
    expect(harness.clear).toHaveBeenCalled();
    expect(deleteButton.disabled).toBe(true);
  });
});
