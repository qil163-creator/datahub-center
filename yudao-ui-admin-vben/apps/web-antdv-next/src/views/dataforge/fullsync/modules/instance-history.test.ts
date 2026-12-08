/* eslint-disable vue/one-component-per-file -- 使用组件替身验证停止操作与状态刷新。 */
import type { App } from 'vue';

import { createApp, defineComponent, h, nextTick, ref } from 'vue';

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import InstanceHistory from './instance-history.vue';

const harness = vi.hoisted(() => ({
  canRun: true,
  confirm: vi.fn(),
  instance: vi.fn(),
  log: vi.fn(),
  page: vi.fn(),
  stop: vi.fn(),
}));

vi.mock('@vben/access', () => ({
  useAccess: () => ({ hasAccessByCodes: () => harness.canRun }),
}));
vi.mock('#/api/dataforge/fullsync', () => ({
  getWizardInstance: harness.instance,
  getWizardInstanceLog: harness.log,
  getWizardInstances: harness.page,
  stopWizardInstance: harness.stop,
}));
vi.mock('../use-scope', () => ({
  useFullSyncScope: () => ({ active: ref(true), scope: ref('session') }),
}));
vi.mock('#/hooks/use-object-request', () => ({
  useObjectRequest: () => ({ begin: () => () => true }),
}));
vi.mock('#/components/list-pagination/index.vue', () => ({
  default: defineComponent({ setup: () => () => null }),
}));
vi.mock('../../ops/modules/status-badge.vue', () => ({
  default: defineComponent({ props: { status: { type: String, required: true } }, setup: (props) => () => h('span', props.status) }),
}));
vi.mock('antdv-next', () => {
  const Container = defineComponent({ setup: (_, { slots }) => () => h('div', slots.default?.()) });
  return {
    Alert: Container,
    Button: defineComponent({ setup: (_, { slots }) => () => h('button', slots.default?.()) }),
    message: { success: vi.fn() },
    Modal: Object.assign(Container, { confirm: harness.confirm }),
    Spin: Container,
    Table: defineComponent({
      props: { columns: { type: Array, required: true }, dataSource: { type: Array, required: true } },
      setup: (props, { slots }) => () => h('div', props.dataSource.map((record) =>
        h('div', props.columns.flatMap((column) => slots.bodyCell?.({ column, record }) ?? [])),
      )),
    }),
  };
});

const taskId = '90071992547409931';
const running = { id: 146, name: '同步运行', status: 'RUNNING', canStop: true };
const queued = { id: 147, name: '同步等待', status: 'WAITING', canStop: false };

let app: App;
let host: HTMLDivElement;

const stopButtons = () => [...host.querySelectorAll('button')].filter((button) => button.textContent?.trim() === '停止');

async function mount(linkedInstanceId?: string, realtime = false) {
  app = createApp(InstanceHistory, { taskId, linkedInstanceId, realtime });
  app.mount(host);
  await Promise.resolve();
  await nextTick();
}

beforeEach(() => {
  vi.clearAllMocks();
  harness.canRun = true;
  harness.page.mockResolvedValue({ list: [running, queued], total: 2 });
  host = document.createElement('div');
  document.body.append(host);
});
afterEach(() => { app?.unmount(); host.remove(); });

describe('整库同步实例停止', () => {
  it('只停止调度器允许停止的实例，并根据远端状态显示停止中', async () => {
    harness.stop.mockResolvedValue(true);
    await mount();
    expect(stopButtons()).toHaveLength(1);
    stopButtons()[0]?.click();
    expect(harness.stop).not.toHaveBeenCalled();

    harness.page.mockResolvedValue({ list: [{ ...running, status: 'STOP_REQUESTED', canStop: false }, queued], total: 2 });
    await harness.confirm.mock.calls[0]?.[0].onOk();
    await nextTick();

    expect(harness.stop).toHaveBeenCalledWith(taskId, running.id);
    expect(harness.page).toHaveBeenCalledTimes(2);
    expect(host.textContent).toContain('停止中');
    expect(stopButtons()).toHaveLength(0);
  });

  it('实时同步的实例只供查看，提示到任务列表启动和停止', async () => {
    harness.page.mockResolvedValue({ list: [{ ...running, canStop: false }], total: 1 });
    await mount(undefined, true);
    expect(host.textContent).toContain('启动和停止请在任务列表操作');
    expect(host.textContent).toContain('查看日志');
    expect(stopButtons()).toHaveLength(0);
  });

  it('批任务的实例页不显示实时同步的说明', async () => {
    await mount();
    expect(host.textContent).not.toContain('启动和停止请在任务列表操作');
  });

  it('没有运行权限时只提供日志查看', async () => {
    harness.canRun = false;
    await mount();
    expect(host.textContent).toContain('RUNNING');
    expect(host.textContent).toContain('查看日志');
    expect(stopButtons()).toHaveLength(0);
  });

  it('告警直达实例当前页没有的日志并显示运行时工作流版本', async () => {
    harness.instance.mockResolvedValue({
      id: 888, name: '告警记录', status: 'FAILURE', canStop: false, workflowVersion: 12,
    });
    harness.log.mockResolvedValue({ available: true, message: '工作节点写入失败' });

    await mount('888');
    await Promise.resolve();
    await nextTick();

    expect(harness.instance).toHaveBeenCalledWith(taskId, '888');
    expect(harness.log).toHaveBeenCalledWith(taskId, 888);
    expect(host.textContent).toContain('调度版本 12');
    expect(host.textContent).toContain('工作节点写入失败');
  });
});
