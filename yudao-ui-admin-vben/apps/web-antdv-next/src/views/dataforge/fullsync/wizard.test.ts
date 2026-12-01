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
const caps = ['DATAX', 'DBSWITCH'].map((code) => ({
  code, available: true, description: '', sourceProducts: ['POSTGRESQL'], targetProducts: ['POSTGRESQL'],
  workerGroups: code === 'DBSWITCH' ? ['dbswitch-worker'] : undefined,
}));
let app: App;
let host: HTMLDivElement;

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

beforeEach(() => {
  vi.resetAllMocks();
  api.params = {};
  api.post.mockImplementation(async (_path: string, { config }: { config: FullSyncConfig }) => ({
    id: '90071992547409953', currentStep: 1, revision: '1', managed: true, status: 'DRAFT', config,
  }));
  host = document.createElement('div');
  document.body.append(host);
  api.get.mockImplementation(async (path: string) => {
    if (path === `${base}/capabilities`) return caps;
    if (path === '/system/user/simple-list') return [{ id: '3', nickname: '任务责任人' }];
    if (path === `${base}/17`) return {
      id: '17', currentStep: 4, revision: '2', managed: true, status: 'DRAFT',
      config: { ...createDefaultConfig(), taskName: '整库同步', engine: 'DBSWITCH', executionMode: 'DOLPHIN_DBSWITCH',
        responsibleUserId: '3', sourceDatabaseId: '1', targetDatabaseId: '2', sourceSelectedTables: ['sync_source'],
        configMap: { sync_source: { targetTableName: 'sync_target' } }, workerGroup: 'removed-worker' },
    };
    throw new Error(`未处理的接口 ${path}`);
  });
});
afterEach(() => { app.unmount(); host.remove(); });

it.each([
  ['DataX', 'DATAX', 'DOLPHIN_DATAX', 'default'],
  ['DB Switch', 'DBSWITCH', 'DOLPHIN_DBSWITCH', 'dbswitch-worker'],
])('新增整库同步选择 %s 后，第一步保存对应的调度模式与 Worker 分组', async (label, engine, executionMode, workerGroup) => {
  await mount();
  await choose('fws-engine', label);
  const name = host.querySelector<HTMLInputElement>('#fws-task-name')!;
  name.value = '整库同步';
  name.dispatchEvent(new Event('input', { bubbles: true }));
  await choose('fws-responsible', '任务责任人');
  await choose('fws-source-type', 'PostgreSQL');
  await choose('fws-source', '源库');
  await choose('fws-target-type', 'PostgreSQL');
  await choose('fws-target', '目标库');
  button('下一步').click();
  await vi.waitFor(() => expect(api.post).toHaveBeenCalledWith(base, {
    step: 1, config: expect.objectContaining({ engine, executionMode, workerGroup, sourceDatabaseId: '1', targetDatabaseId: '2' }),
  }));
  await vi.waitFor(() => expect(api.replace).toHaveBeenCalledWith({
    name: 'DataforgeFullSyncWizard', params: { id: '90071992547409953' }, query: { mode: 'edit', step: '2' },
  }));
});

it('重新打开 DB Switch 草稿时，已撤下的 Worker 分组不能用于发布', async () => {
  api.params.id = '17';
  await mount();
  button('发布').click();
  await vi.waitFor(() => expect(host.textContent).toContain('请选择可执行当前目标同步的 Worker 分组。'));
  expect(api.put).not.toHaveBeenCalled();
  expect(api.post).not.toHaveBeenCalled();
  api.put.mockImplementation(async (_path: string, { config }: { config: FullSyncConfig }) => ({
    id: '17', revision: '3', currentStep: 4, managed: true, status: 'DRAFT', config,
  }));
  button('保存草稿').click();
  await vi.waitFor(() => expect(api.put).toHaveBeenCalledWith(`${base}/17/step`, expect.objectContaining({
    expectedRevision: '2', config: expect.objectContaining({ workerGroup: 'removed-worker' }),
  })));
  expect(api.post).not.toHaveBeenCalled();
});
