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
  run: vi.fn(),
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
vi.mock('./use-scope', () => ({
  useFullSyncScope: () => ({ active: ref(true), scope: ref('session') }),
}));
vi.mock('#/hooks/use-object-request', () => ({
  useObjectRequest: () => ({ begin: () => () => true }),
}));
vi.mock('#/api/dataforge/fullsync', () => ({
  fullSyncEngineLabel: () => 'SeaTunnel Zeta',
  hasFullSyncInstanceHistory: (task: { dsWorkflowCode?: string }) => task.dsWorkflowCode != null,
  isActiveFullSync: (row: any) => (row.managed ?? false) && row.config.executionMode === 'DOLPHIN_SEATUNNEL',
  isConvertibleFullSyncDraft: (row: any) => ['DRAFT', 'FAILED'].includes(row.status) && row.dsWorkflowCode == null,
  isRetiredFullSyncMode: (mode: string) => ['DOLPHIN_DATAX', 'DOLPHIN_DBSWITCH'].includes(mode),
  isManagedExecutionMode: (mode: string) => ['DOLPHIN_DATAX', 'DOLPHIN_DBSWITCH', 'DOLPHIN_SEATUNNEL'].includes(mode),
  isManagedFullSync: (row: any) => row.managed ?? row.nativeDatax ?? false,
  isPublishedFullSync: (row: any) => row.status === 'SUBMITTED' && row.config.taskStatus === 1,
  offlineWizard: vi.fn(),
  publishWizard: vi.fn(),
  reconcileWizard: vi.fn(),
  runWizardOnce: harness.run,
  scheduleWizard: harness.schedule,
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
    message: { success: vi.fn() },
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
  managed: true,
  status: 'SUBMITTED',
  config: { ...row.config, executionMode: 'DOLPHIN_SEATUNNEL', taskStatus: 1 },
};
// 升级前发布的 DataX、DB Switch 任务：引擎已停用，只能收尾。
const retired = [
  { ...published, nativeDatax: true, config: { ...published.config, executionMode: 'DOLPHIN_DATAX' } },
  { ...published, config: { ...published.config, executionMode: 'DOLPHIN_DBSWITCH' } },
];

function stateSwitch(label: string) {
  return host.querySelector<HTMLButtonElement>(`[role="switch"][aria-label="${label}"]`)!;
}

beforeEach(async () => {
  vi.clearAllMocks();
  harness.confirm = undefined;
  harness.hasAccess.mockReturnValue(true);
  harness.page.mockResolvedValue({ list: [row], total: 1 });
  harness.remove.mockResolvedValue(undefined);
  host = document.createElement('div');
  document.body.append(host);
  app = createApp(FullSync);
  app.mount(host);
  for (let i = 0; i < 4; i++) { await Promise.resolve(); await nextTick(); }
});
afterEach(() => { app.unmount(); host.remove(); });

describe('整库同步列表列布局', () => {
  it.each(['info', 'schedule', 'responsible', 'creator'])('多行列 %s 左对齐', (field) => {
    expect(harness.options.gridOptions.columns).toContainEqual(
      expect.objectContaining({ field, align: 'left' }),
    );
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
    const task = published;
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

    expect(stateSwitch('任务状态')).toBeNull();
    stateSwitch('调度状态').click();
    await nextTick();
    expect(stateSwitch('调度状态').getAttribute('aria-busy')).toBe('true');

    await vi.waitFor(() => {
      expect(stateSwitch('调度状态').getAttribute('aria-checked')).toBe('true');
    });
    expect(harness.schedule).toHaveBeenCalledWith(row.id, row.revision, true);
    expect(harness.save).not.toHaveBeenCalled();
  });
  it('历史任务保留状态展示，关闭模拟调度开关', () => {
    expect(stateSwitch('任务状态')).toBeNull();
    expect(stateSwitch('调度状态').disabled).toBe(true);
    expect(harness.save).not.toHaveBeenCalled();
    expect(harness.schedule).not.toHaveBeenCalled();
  });

  it.each(retired)('已停用的 $config.executionMode 任务只能关闭调度，不能再开启或执行', async (task) => {
    const scheduled = { ...task, dsWorkflowCode: '501', config: { ...task.config, scheduleEnabled: true } };
    const paused = { ...scheduled, config: { ...scheduled.config, scheduleEnabled: false } };
    harness.page.mockResolvedValue({ list: [scheduled], total: 1 });
    harness.detail.mockResolvedValue(scheduled);
    harness.schedule.mockImplementation(async () => {
      harness.page.mockResolvedValue({ list: [paused], total: 1 });
      return paused;
    });
    await harness.options.gridOptions.toolbarConfig.refreshOptions.queryMethod();
    await nextTick();

    const menu = () => [...host.querySelectorAll<HTMLButtonElement>('[data-more-action]')].map((item) => item.textContent);
    expect(menu()).toEqual(['同步实例', '下线', '删除任务']);
    expect(stateSwitch('调度状态').disabled).toBe(false);
    stateSwitch('调度状态').click();
    await vi.waitFor(() => expect(stateSwitch('调度状态').getAttribute('aria-checked')).toBe('false'));

    expect(harness.schedule).toHaveBeenCalledTimes(1);
    expect(harness.schedule).toHaveBeenCalledWith(row.id, row.revision, false);
    expect(stateSwitch('调度状态').disabled).toBe(true);
    stateSwitch('调度状态').click();
    await nextTick();
    expect(harness.schedule).toHaveBeenCalledTimes(1);
    expect(menu()).toEqual(['同步实例', '下线', '删除任务']);
    expect(harness.run).not.toHaveBeenCalled();
  });

  it('已下线的停用引擎任务不能重新发布', async () => {
    const offline = retired.map((task, index) => ({
      ...task, id: String(index + 1), dsWorkflowCode: '501', config: { ...task.config, taskStatus: 0 },
    }));
    harness.page.mockResolvedValue({ list: offline, total: offline.length });
    await harness.options.gridOptions.toolbarConfig.refreshOptions.queryMethod();
    await nextTick();

    expect([...host.querySelectorAll('[data-more-action]')].map((item) => item.textContent))
      .toEqual(['同步实例', '删除任务', '同步实例', '删除任务']);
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

describe('整库同步列表行操作', () => {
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

  it('详情和配置平铺，更多中确认后才删除草稿', async () => {
    const group = host.querySelector('.test-row-actions')!;
    const direct = [...group.querySelectorAll('[data-row-action]')];
    expect(direct.map((button) => button.textContent)).toEqual(['详情', '配置']);

    const menu = [...group.querySelectorAll<HTMLButtonElement>('[data-more-action]')];
    expect(menu.map((button) => button.textContent)).toEqual(['删除任务']);
    expect(menu[0]!.dataset.danger).toBeDefined();
    menu[0]!.click();
    expect(harness.remove).not.toHaveBeenCalled();
    await harness.confirm.onOk();
    expect(harness.remove).toHaveBeenCalledWith(row.id, row.revision);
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
      [['执行一次', 'lucide:play'], history, ['下线', 'lucide:circle-arrow-down'], remove],
      [history, ['重新发布', 'lucide:send'], remove],
      [['核对结果', 'lucide:file-check'], remove],
    ]);
    for (const menu of items) {
      expect(menu.at(-1)?.disabled).toBe(true);
      menu.at(-1)?.click();
    }
    expect(harness.confirm).toBeUndefined();
    expect(harness.remove).not.toHaveBeenCalled();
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
