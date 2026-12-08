import type { App } from 'vue';

import type { FullSyncConfig } from '#/api/dataforge/fullsync';

import { createApp, defineComponent, h } from 'vue';

import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import { createDefaultConfig } from '#/api/dataforge/fullsync';

import Wizard from './wizard.vue';

const api = vi.hoisted(() => ({
  params: {} as { id?: string },
  get: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
  replace: vi.fn(),
}));
vi.mock('vue-router', () => ({
  useRoute: () => ({ name: 'DataforgeFullSyncWizard', params: api.params, query: {} }),
  useRouter: () => ({ replace: api.replace, push: vi.fn() }),
}));
vi.mock('@vben/access', () => ({ useAccess: () => ({ hasAccessByCodes: () => true }) }));
vi.mock('@vben/stores', () => ({ useAccessStore: () => ({ accessCodes: [] }) }));
vi.mock('@vben/common-ui', () => ({ Page: defineComponent({ setup: (_, { slots }) => () => h('main', slots.default?.()) }) }));
vi.mock('#/api/request', () => ({ requestClient: { get: api.get, post: api.post, put: api.put } }));
vi.mock('#/api/dataforge/database', () => ({
  getDatabaseSimpleList: () => Promise.resolve(['源库', '目标库'].map((name, index) => ({
    id: String(index + 1), name, productId: 'POSTGRESQL', databaseTypeName: 'PostgreSQL', categoryCode: 'RELATIONAL',
  }))),
  getDatabaseTableList: () => Promise.resolve([{ tableName: 'sync_source' }]),
}));
vi.mock('#/api/dataforge/databasetype', () => ({ getDatabaseTypeSimpleList: () => Promise.resolve([]) }));
vi.mock('./modules/mapping-step.vue', () => ({ default: {} }));
vi.mock('#/components/cron-tab', () => ({ CronTab: {} }));

const base = '/dataforge/full-sync/wizard';
const unavailableReason = '请配置 SeaTunnel 运行程序、专用 DS 环境、受管 Worker 分组和数据连接';
const capability = {
  code: 'SEATUNNEL', available: true, description: '', workerGroups: ['seatunnel-batch'],
  sourceProducts: ['POSTGRESQL'], targetProducts: ['POSTGRESQL'], periodicTargetProducts: ['POSTGRESQL'],
};
let caps: Array<Record<string, unknown>>;
let app: App;
let host: HTMLDivElement;

function draft(id: string, overrides: Partial<FullSyncConfig>, extra: Record<string, unknown> = {}) {
  return {
    id, currentStep: 4, revision: '2', managed: true, status: 'DRAFT', ...extra,
    config: { ...createDefaultConfig(), taskName: '整库同步', responsibleUserId: '3', sourceDatabaseId: '1',
      targetDatabaseId: '2', sourceSelectedTables: ['sync_source'],
      configMap: { sync_source: { targetTableName: 'sync_target' } }, ...overrides },
  };
}

async function mount() {
  app = createApp(Wizard);
  app.mount(host);
  await vi.waitFor(() => expect(host.querySelector('fieldset:disabled')).toBeNull());
}

async function choose(id: string, label: string) {
  const input = host.querySelector<HTMLInputElement>(`#${id}`)!;
  input.focus();
  input.dispatchEvent(new KeyboardEvent('keydown', { bubbles: true, key: 'ArrowDown', keyCode: 40 }));
  const option = await vi.waitFor(() => {
    const popup = [...document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden)')].at(-1);
    const content = [...(popup?.querySelectorAll('.ant-select-item-option-content') ?? [])]
      .find((element) => element.textContent?.trim() === label);
    expect(content).toBeDefined();
    return content!.parentElement!;
  });
  option.click();
}

function button(label: string) {
  return [...host.querySelectorAll('button')].find((item) => item.textContent?.trim() === label)!;
}

async function fillFirstStep() {
  const name = host.querySelector<HTMLInputElement>('#fws-task-name')!;
  name.value = '整库同步';
  name.dispatchEvent(new Event('input', { bubbles: true }));
  await choose('fws-responsible', '任务责任人');
  await choose('fws-source-type', 'PostgreSQL');
  await choose('fws-source', '源库');
  await choose('fws-target-type', 'PostgreSQL');
  await choose('fws-target', '目标库');
  button('下一步').click();
}

beforeEach(() => {
  vi.resetAllMocks();
  api.params = {};
  caps = [capability];
  api.post.mockImplementation(async (_path: string, { config }: { config: FullSyncConfig }) => ({
    id: '90071992547409953', currentStep: 1, revision: '1', managed: true, status: 'DRAFT', config,
  }));
  api.put.mockImplementation(async (path: string, { config }: { config: FullSyncConfig }) => ({
    id: path.split('/').at(-2), revision: '3', currentStep: 4, managed: true, status: 'DRAFT', config,
  }));
  host = document.createElement('div');
  document.body.append(host);
  api.get.mockImplementation(async (path: string) => {
    if (path === `${base}/capabilities`) return caps;
    if (path === '/system/user/simple-list') return [{ id: '3', nickname: '任务责任人' }];
    // 升级前保存、尚未发布的 DB Switch 草稿。
    if (path === `${base}/17`) return draft('17', { engine: 'DBSWITCH', executionMode: 'DOLPHIN_DBSWITCH', workerGroup: 'removed-worker' });
    if (path === `${base}/18`) return draft('18', { workerGroup: 'removed-worker' });
    // 升级前已在调度器创建过工作流的 DataX 任务。
    if (path === `${base}/19`) return draft('19', { engine: 'DATAX', executionMode: 'DOLPHIN_DATAX' }, { status: 'FAILED', dsWorkflowCode: '501' });
    throw new Error(`未处理的接口 ${path}`);
  });
});
afterEach(() => { app.unmount(); host.remove(); });

it('新增整库同步固定使用 SeaTunnel Zeta，第一步保存调度模式与受管 Worker 分组', async () => {
  await mount();
  const engine = host.querySelector<HTMLInputElement>('#fws-engine')!;
  expect(engine.value).toBe('SeaTunnel Zeta（DolphinScheduler 调度）');
  expect(engine.disabled).toBe(true);
  await fillFirstStep();
  await vi.waitFor(() => expect(api.post).toHaveBeenCalledWith(base, {
    step: 1,
    config: expect.objectContaining({
      engine: 'SEATUNNEL', executionMode: 'DOLPHIN_SEATUNNEL', workerGroup: 'seatunnel-batch',
      sourceDatabaseId: '1', targetDatabaseId: '2',
    }),
  }));
  await vi.waitFor(() => expect(api.replace).toHaveBeenCalledWith({
    name: 'DataforgeFullSyncWizard', params: { id: '90071992547409953' }, query: { mode: 'edit', step: '2' },
  }));
});

it('运行环境尚未配置时不显示环境提示，仍可填写并保存草稿步骤', async () => {
  caps = [{ ...capability, available: false, description: unavailableReason, workerGroups: [] }];
  await mount();
  expect(host.textContent).not.toContain(unavailableReason);
  await fillFirstStep();
  await vi.waitFor(() => expect(api.post).toHaveBeenCalledWith(base, {
    step: 1, config: expect.objectContaining({ engine: 'SEATUNNEL', executionMode: 'DOLPHIN_SEATUNNEL', workerGroup: 'default' }),
  }));
  expect(host.textContent).not.toContain(unavailableReason);
});

it('重新打开未发布的旧引擎草稿时改由 SeaTunnel 执行，并换用受管 Worker 分组', async () => {
  api.params.id = '17';
  await mount();
  button('保存草稿').click();
  await vi.waitFor(() => expect(api.put).toHaveBeenCalledWith(`${base}/17/step`, expect.objectContaining({
    expectedRevision: '2',
    config: expect.objectContaining({ engine: 'SEATUNNEL', executionMode: 'DOLPHIN_SEATUNNEL', workerGroup: 'seatunnel-batch' }),
  })));
  expect(api.post).not.toHaveBeenCalled();
});

it('重新打开 SeaTunnel 草稿时，已撤下的 Worker 分组不能用于发布', async () => {
  api.params.id = '18';
  await mount();
  button('发布').click();
  await vi.waitFor(() => expect(host.textContent).toContain('请选择可执行当前目标同步的 Worker 分组。'));
  expect(api.put).not.toHaveBeenCalled();
  expect(api.post).not.toHaveBeenCalled();
  button('保存草稿').click();
  await vi.waitFor(() => expect(api.put).toHaveBeenCalledWith(`${base}/18/step`, expect.objectContaining({
    expectedRevision: '2', config: expect.objectContaining({ workerGroup: 'removed-worker' }),
  })));
  expect(api.post).not.toHaveBeenCalled();
});

it('已在调度器留下工作流的停用引擎任务只读，并提示新建 SeaTunnel 任务', async () => {
  api.params.id = '19';
  app = createApp(Wizard);
  app.mount(host);
  await vi.waitFor(() => expect(host.textContent).toContain('DataX 引擎已停用，此任务仅供查看。'));
  expect(host.querySelector('fieldset:disabled')).not.toBeNull();
  expect(button('保存草稿').disabled).toBe(true);
  expect(button('发布').disabled).toBe(true);
  expect(api.put).not.toHaveBeenCalled();
});
