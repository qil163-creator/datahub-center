/* eslint-disable vue/one-component-per-file -- 使用组件替身验证停止操作与状态刷新。 */
import type { App } from 'vue';

import { createApp, defineComponent, h, nextTick, ref } from 'vue';

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import InstanceHistory from './instance-history.vue';

const harness = vi.hoisted(() => ({
  canRun: true,
  confirm: vi.fn(),
  page: vi.fn(),
  stop: vi.fn(),
}));

vi.mock('@vben/access', () => ({
  useAccess: () => ({ hasAccessByCodes: () => harness.canRun }),
}));
vi.mock('#/api/dataforge/fullsync', () => ({
  getWizardInstanceLog: vi.fn(),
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

async function mount() {
  app = createApp(InstanceHistory, { taskId });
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

  it('没有运行权限时只提供日志查看', async () => {
    harness.canRun = false;
    await mount();
    expect(host.textContent).toContain('RUNNING');
    expect(host.textContent).toContain('查看日志');
    expect(stopButtons()).toHaveLength(0);
  });
});
