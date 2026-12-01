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
  save: vi.fn(),
  remove: vi.fn(),
  clear: vi.fn(),
}));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('@vben/access', () => ({ useAccess: () => ({ hasAccessByCodes: () => true }) }));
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
  LIST_PATH: '/full-sync',
  getWizardPage: harness.page,
  deleteWizard: harness.remove,
  getDatabaseOptions: vi.fn(async () => []),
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
vi.mock('#/adapter/vxe-table', () => ({
  ACTION_ICON: { ADD: 'add', DELETE: 'delete' },
  NativeVxeButton: defineComponent({ setup: () => () => h('button') }),
  TableAction: defineComponent({
    props: { actions: { type: Array, required: true } },
    setup: (props) => () => props.actions.filter((action: any) => action.ifShow !== false).map((action: any) => h('button', { disabled: action.disabled, onClick: action.onClick }, action.label)),
  }),
  useVbenVxeGrid: (options: any) => {
    harness.options = options;
    return [
      defineComponent({
        props: { tableData: { type: Array, default: () => [] } },
        setup: (props, { slots }) => () => h('div', [
          h('div', { class: 'test-toolbar' }, slots['toolbar-tools']?.()),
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
}));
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

function stateSwitch(label: string) {
  return host.querySelector<HTMLButtonElement>(`[role="switch"][aria-label="${label}"]`)!;
}

beforeEach(async () => {
  vi.clearAllMocks();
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
  it.each(['schedule', 'responsible', 'creator'])('多行列 %s 左对齐', (field) => {
    expect(harness.options.gridOptions.columns).toContainEqual(
      expect.objectContaining({ field, align: 'left' }),
    );
  });
});

describe('整库同步列表运行状态', () => {
  it('手动任务可更新任务状态，调度开关保持禁用', async () => {
    const manual = { ...row, config: { ...row.config, executionMethod: 'MANUAL' } };
    harness.page.mockResolvedValue({ list: [manual], total: 1 });
    harness.detail.mockResolvedValue(manual);
    await harness.options.gridOptions.toolbarConfig.refreshOptions.queryMethod();
    await nextTick();

    const saved = { ...manual, config: { ...manual.config, taskStatus: 1 } };
    harness.page.mockResolvedValue({ list: [saved], total: 1 });
    harness.save.mockResolvedValue(saved);
    stateSwitch('任务状态').click();

    await vi.waitFor(() => {
      expect(stateSwitch('任务状态').getAttribute('aria-checked')).toBe('true');
      expect(stateSwitch('任务状态').disabled).toBe(false);
    });
    expect(stateSwitch('调度状态').disabled).toBe(true);
    expect(harness.save).toHaveBeenCalledWith(row.id, 1, saved.config, row.revision);
  });

  it('只在正在保存的开关上显示加载，保存后回显最新状态', async () => {
    const saved = { ...row, revision: 8, config: { ...row.config, scheduleEnabled: true } };
    harness.detail.mockResolvedValue(row);
    harness.save.mockImplementation(async () => {
      harness.page.mockResolvedValue({ list: [saved], total: 1 });
      return saved;
    });

    stateSwitch('调度状态').click();
    await nextTick();
    expect(stateSwitch('调度状态').getAttribute('aria-busy')).toBe('true');
    expect(stateSwitch('任务状态').getAttribute('aria-busy')).toBe('false');
    expect(stateSwitch('任务状态').disabled).toBe(true);

    await vi.waitFor(() => {
      expect(stateSwitch('调度状态').getAttribute('aria-checked')).toBe('true');
      expect(stateSwitch('任务状态').disabled).toBe(false);
    });
    expect(harness.save).toHaveBeenCalledWith(row.id, 1, saved.config, row.revision);
  });

  it('发现最新配置已改为手动执行时，刷新并禁用调度开关', async () => {
    const manual = { ...row, config: { ...row.config, executionMethod: 'MANUAL', scheduleEnabled: true } };
    harness.detail.mockResolvedValue(manual);
    harness.page.mockResolvedValue({ list: [manual], total: 1 });

    stateSwitch('调度状态').click();
    await vi.waitFor(() => {
      expect(stateSwitch('调度状态').closest('.fs-state')?.getAttribute('title'))
        .toBe('手动执行任务无需开启调度');
    });

    expect(harness.save).not.toHaveBeenCalled();
    expect(stateSwitch('调度状态').disabled).toBe(true);
    expect(stateSwitch('调度状态').getAttribute('aria-checked')).toBe('false');
    expect(stateSwitch('任务状态').disabled).toBe(false);
  });
});

describe('整库同步列表行操作', () => {
  it('直接显示详情、配置和删除任务，确认后才删除', async () => {
    const buttons = [
      ...host.querySelectorAll<HTMLButtonElement>('.test-row-actions button'),
    ];
    expect(buttons.map((button) => button.textContent)).toEqual([
      '详情', '配置', '删除任务',
    ]);

    buttons[2]!.click();
    expect(harness.remove).not.toHaveBeenCalled();
    await harness.confirm.onOk();
    expect(harness.remove).toHaveBeenCalledWith(row.id, row.revision);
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
