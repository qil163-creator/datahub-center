import type { App } from 'vue';

import type { FullSyncConfig } from '#/api/dataforge/fullsync';

import { createApp, defineComponent, h, nextTick } from 'vue';

import { message } from 'antdv-next';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import { createDefaultConfig } from '#/api/dataforge/fullsync';

import Wizard from './wizard.vue';

const api = vi.hoisted(() => ({
  params: {} as { id?: string },
  get: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
  replace: vi.fn(),
  targetTables: vi.fn(),
  targetProduct: 'POSTGRESQL',
}));
vi.mock('vue-router', () => ({
  useRoute: () => ({ name: 'DataforgeFullSyncWizard', params: api.params, query: {} }),
  useRouter: () => ({ replace: api.replace, push: vi.fn() }),
}));
vi.mock('@vben/access', () => ({ useAccess: () => ({ hasAccessByCodes: () => true }) }));
vi.mock('@vben/icons', () => ({ IconifyIcon: () => null }));
vi.mock('@vben/stores', () => ({ useAccessStore: () => ({ accessCodes: [] }) }));
vi.mock('@vben/common-ui', () => ({ Page: defineComponent({ setup: (_, { slots }) => () => h('main', slots.default?.()) }) }));
vi.mock('#/api/request', () => ({ requestClient: { get: api.get, post: api.post, put: api.put } }));
vi.mock('#/api/dataforge/database', () => ({
  getDatabaseSimpleList: () => Promise.resolve(['源库', '目标库'].map((name, index) => ({
    id: String(index + 1), name, productId: index ? api.targetProduct : 'POSTGRESQL',
    databaseTypeName: index && api.targetProduct !== 'POSTGRESQL' ? api.targetProduct : 'PostgreSQL', categoryCode: 'RELATIONAL',
  }))),
  getDatabaseTableList: (id: string) => id === '2'
    ? api.targetTables()
    : Promise.resolve([{ tableName: 'sync_source' }]),
}));
vi.mock('#/api/dataforge/databasetype', () => ({ getDatabaseTypeSimpleList: () => Promise.resolve([]) }));

const base = '/dataforge/full-sync/wizard';
const unavailableReason = '请配置 SeaTunnel 运行程序、专用 DS 环境、受管 Worker 分组和数据连接';
const capability = {
  code: 'SEATUNNEL', available: true, description: '', workerGroups: ['seatunnel-batch'],
  sourceProducts: ['POSTGRESQL'], targetProducts: ['POSTGRESQL'], periodicTargetProducts: ['POSTGRESQL'],
  realtimeWorkerGroups: ['seatunnel-cdc'], realtimeTargetsBySource: { POSTGRESQL: ['POSTGRESQL'] },
};
const realtimeConfig: Partial<FullSyncConfig> = {
  executionMethod: 'REALTIME', taskType: 1, cdcStartupMode: 'LATEST', cdcSyncDelete: false,
  executionStrategy: 'SERIAL_DISCARD', retryTimes: 3, workerGroup: 'seatunnel-cdc',
};
let caps: Array<Record<string, unknown>> | undefined;
let validation: { messages: string[]; notices?: string[]; valid: boolean };
let app: App;
let host: HTMLDivElement;

function draft(id: string, overrides: Partial<FullSyncConfig>, extra: Record<string, unknown> = {}) {
  return {
    id, currentStep: 4, revision: '2', status: 'DRAFT', ...extra,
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

async function targetNotice(title: string) {
  return vi.waitFor(() => {
    const dialog = [...document.querySelectorAll<HTMLElement>('[role="dialog"]')]
      .find((element) => element.querySelector('.ant-modal-title')?.textContent === title);
    expect(dialog).toBeDefined();
    return dialog!;
  });
}

async function propertiesError(text: string) {
  return vi.waitFor(() => {
    const dialogs = [...document.querySelectorAll<HTMLElement>('[role="dialog"]')]
      .filter((node) => node.textContent?.includes(text));
    expect(dialogs).toHaveLength(1);
    expect(host.querySelector('.fws-error')).toBeNull();
    expect([...document.querySelectorAll('.ant-message-notice')].some((el) => el.textContent?.includes(text))).toBe(false);
    return dialogs[0]!;
  });
}

async function dismissPropertiesError(dialog: HTMLElement) {
  const buttons = dialog.querySelectorAll<HTMLButtonElement>('.ant-modal-footer button');
  expect(buttons).toHaveLength(1);
  expect(buttons[0]?.textContent?.trim()).toBe('知道了');
  buttons[0]!.click();
  await vi.waitFor(() => expect(dialog.isConnected && !dialog.closest('[style*="display: none"]')).toBe(false));
}

function radio(label: string) {
  const wrapper = [...host.querySelectorAll('label')].find((item) =>
    item.querySelector('input[type="radio"]') && item.textContent?.trim() === label);
  return wrapper!.querySelector<HTMLInputElement>('input[type="radio"]')!;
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
  api.targetProduct = 'POSTGRESQL';
  caps = [capability];
  validation = { valid: true, messages: [] };
  let saved: Record<string, unknown> = {};
  api.post.mockImplementation(async (path: string, body?: { config: FullSyncConfig }) => {
    if (path.endsWith('/validate')) return validation;
    if (path.endsWith('/submit')) {
      return { ...saved, status: 'SUBMITTED', config: { ...(saved.config as FullSyncConfig), taskStatus: 1 } };
    }
    return { id: '90071992547409953', currentStep: 1, revision: '1', status: 'DRAFT', config: body!.config };
  });
  api.put.mockImplementation(async (path: string, { config }: { config: FullSyncConfig }) => {
    saved = { id: path.split('/').at(-2), revision: '3', currentStep: 4, status: 'DRAFT', config };
    return saved;
  });
  host = document.createElement('div');
  document.body.append(host);
  api.get.mockImplementation(async (path: string) => {
    if (saved.id && path === `${base}/${saved.id}`) return saved;
    if (path === `${base}/capabilities`) {
      if (!caps) throw new Error('引擎能力读取失败');
      return caps;
    }
    if (path === '/system/user/simple-list') return [{ id: '3', nickname: '任务责任人' }];
    if (path === `${base}/18`) return draft('18', { workerGroup: 'removed-worker' });
    if (path === `${base}/19`) return draft('19', {}, { status: 'SUBMITTED', dsWorkflowCode: '501' });
    if (path === `${base}/20`) return draft('20', realtimeConfig);
    // 改为实时同步前选的是批任务分组，不能用于实时同步。
    if (path === `${base}/21`) return draft('21', { ...realtimeConfig, workerGroup: 'seatunnel-batch' });
    if (path === `${base}/22`) return draft('22', { workerGroup: 'seatunnel-batch', delayTime: 5 });
    if (path === `${base}/23`) return draft('23', { configMap: {} }, { currentStep: 3 });
    throw new Error(`未处理的接口 ${path}`);
  });
});
afterEach(() => { app.unmount(); host.remove(); });

it('目标表加载中、加载失败或为空时阻止下一步，重试后校验真实映射', async () => {
  api.params.id = '23';
  let failLoad!: (error: Error) => void;
  api.targetTables
    .mockImplementationOnce(() => new Promise((_, reject) => { failLoad = reject; }))
    .mockResolvedValueOnce([])
    .mockResolvedValueOnce([{ tableName: 'sync_source' }]);
  await mount();
  const next = button('下一步');
  expect(next.disabled).toBe(true);
  failLoad(new Error('目标库不可达'));
  const failure = await targetNotice('目标表加载失败');
  expect(failure.textContent).toContain('请检查目标数据库连接后重试');
  expect(host.querySelector('.fsm-step .ant-alert')).toBeNull();
  expect(next.disabled).toBe(true);
  next.click();
  expect(host.textContent).not.toContain('请为');
  failure.querySelector<HTMLButtonElement>('.ant-modal-footer button')!.click();
  button('重新加载目标表').click();
  const empty = await targetNotice('暂无可选目标表');
  expect(empty.textContent).toContain('目标库中没有可选的物理表');
  expect(next.disabled).toBe(true);
  expect(api.put).not.toHaveBeenCalled();
  empty.querySelector<HTMLButtonElement>('.ant-modal-footer .ant-btn-primary')!.click();
  await vi.waitFor(() => expect(next.disabled).toBe(false));
  const filter = host.querySelector<HTMLInputElement>('[aria-label="筛选来源表"]')!;
  filter.value = 'no_match';
  filter.dispatchEvent(new Event('input', { bubbles: true }));
  await vi.waitFor(() => expect(host.querySelector('.ant-table-row[data-row-key="sync_source"]')).toBeNull());
  next.click();
  await vi.waitFor(() => expect(document.activeElement?.getAttribute('aria-invalid')).toBe('true'));
  expect(filter.value).toBe('');
  expect(host.querySelector('.fws-error')).toBeNull();
  next.click();
  await vi.waitFor(() => expect([...document.querySelectorAll('.ant-message-notice')].filter((el) =>
    el.textContent?.includes('请为第 1 行选择有效的目标表'))).toHaveLength(1));
  expect(api.put).not.toHaveBeenCalled();
  host.querySelector<HTMLInputElement>('tbody input[type="checkbox"]')!.click();
  await vi.waitFor(() => expect(button('自动匹配目标表').disabled).toBe(false));
  button('自动匹配目标表').click();
  await vi.waitFor(() => expect(host.querySelector('[aria-invalid="true"]')).toBeNull());
  next.click();
  await vi.waitFor(() => expect(api.put).toHaveBeenCalledWith(`${base}/23/step`, expect.objectContaining({
    step: 3, config: expect.objectContaining({ configMap: { sync_source: { targetTableName: 'sync_source' } } }),
  })));
});

it.each(['DORIS', 'STARROCKS', 'CLICKHOUSE'])('手动同步到 %s 时可从空库建表，按产品展示建表设置', async (product) => {
  api.params.id = '23';
  api.targetProduct = product;
  caps = [{ ...capability, targetProducts: [product], autoCreateTargetProducts: [product] }];
  api.targetTables.mockResolvedValue([]);
  await mount();
  const empty = await targetNotice('暂无可选目标表');
  expect(empty.textContent).toContain('可启用自动建表');
  expect(button('下一步').disabled).toBe(true);
  empty.querySelector<HTMLButtonElement>('.ant-modal-footer .ant-btn-primary')!.click();
  await vi.waitFor(() => expect(button('下一步').disabled).toBe(false));
  expect(host.textContent).toContain('自动建表时添加到目标表');
  expect(button('目标表分区设置').disabled).toBe(true);
  host.querySelector<HTMLInputElement>('tbody input[type="checkbox"]')!.click();
  await vi.waitFor(() => expect(button('目标表分区设置').disabled).toBe(false));
  if (product === 'CLICKHOUSE') {
    expect(button('目标表分桶设置')).toBeUndefined();
    expect(button('设置副本数量')).toBeUndefined();
  } else {
    expect(button('目标表分桶设置').disabled).toBe(false);
    expect(button('设置副本数量').disabled).toBe(false);
  }
  button('下一步').click();
  await vi.waitFor(() => expect(api.put).toHaveBeenCalledWith(`${base}/23/step`, expect.objectContaining({
    config: expect.objectContaining({ autoCreateTargetTables: true,
      configMap: { sync_source: { targetTableName: 'sync_source' } }, engine: 'SEATUNNEL' }),
  })));
  await vi.waitFor(() => expect(radio('SeaTunnel').checked).toBe(true));
  expect(radio('周期执行（Cron）').disabled).toBe(false);
  expect(radio('周期执行（Cron）').closest('[title]')?.getAttribute('title')).toContain('自动建表仅支持手动执行');
});

it('自动建表时不能把目标端的同名视图当作缺失的表', async () => {
  api.params.id = '23';
  api.targetProduct = 'DORIS';
  caps = [{ ...capability, targetProducts: ['DORIS'], autoCreateTargetProducts: ['DORIS'] }];
  api.targetTables.mockResolvedValue([{ tableName: 'SYNC_SOURCE', viewTable: true }]);
  await mount();
  const empty = await targetNotice('暂无可选目标表');
  empty.querySelector<HTMLButtonElement>('.ant-modal-footer .ant-btn-primary')!.click();
  await vi.waitFor(() => expect(button('下一步').disabled).toBe(false));
  button('下一步').click();
  await vi.waitFor(() => expect(document.activeElement?.getAttribute('aria-invalid')).toBe('true'));
  expect(host.querySelector('.fws-error')).toBeNull();
  button('上一步').click();
  await vi.waitFor(() => expect(document.querySelector('.ant-message-notice')?.textContent || '').not.toContain('请为第 1 行'));
  expect(api.put).not.toHaveBeenCalled();
});

it('收起的追加字段自动展开并聚焦无效默认值，修正后才允许进入下一步', async () => {
  api.params.id = '23';
  api.targetProduct = 'DORIS';
  caps = [{ ...capability, targetProducts: ['DORIS'], autoCreateTargetProducts: ['DORIS'] }];
  api.targetTables.mockResolvedValue([]);
  await mount();
  const empty = await targetNotice('暂无可选目标表');
  empty.querySelector<HTMLButtonElement>('.ant-modal-footer .ant-btn-primary')!.click();
  const add = await vi.waitFor(() => {
    const el = host.querySelector<HTMLButtonElement>('.fsm-append-area .ant-btn');
    expect(el).toBeTruthy();
    return el!;
  });
  add.click();
  const name = await vi.waitFor(() => {
    const el = host.querySelector<HTMLInputElement>('[aria-label="第 1 个追加字段的名称"]');
    expect(el).toBeTruthy();
    return el!;
  });
  const fill = (input: HTMLInputElement, value: string) => {
    input.value = value;
    input.dispatchEvent(new Event('input', { bubbles: true }));
  };
  fill(name, 'origin');
  await nextTick();
  const value = host.querySelector<HTMLInputElement>('[aria-label="第 1 个追加字段的默认值"]')!;
  fill(value, 'a'.repeat(256));
  await nextTick();
  const toggle = host.querySelector<HTMLButtonElement>('.fsm-append-area button[aria-expanded]')!;
  toggle.click();
  await vi.waitFor(() => expect(toggle.getAttribute('aria-expanded')).toBe('false'));
  button('下一步').click();
  await vi.waitFor(() => expect(document.activeElement?.getAttribute('aria-label')).toBe('第 1 个追加字段的默认值'));
  expect(toggle.getAttribute('aria-expanded')).toBe('true');
  expect(host.querySelector('.fws-error')).toBeNull();
  expect(api.put).not.toHaveBeenCalled();
  fill(document.activeElement as HTMLInputElement, 'DataHub');
  await vi.waitFor(() => expect(host.querySelector('[aria-invalid="true"]')).toBeNull());
  button('下一步').click();
  await vi.waitFor(() => expect(api.put).toHaveBeenCalledOnce());
});

it('新增整库同步固定使用 SeaTunnel Zeta，第一步保存调度模式与受管 Worker 分组', async () => {
  await mount();
  expect(host.textContent).not.toContain('执行引擎');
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

it('重新打开 SeaTunnel 草稿时，已撤下的 Worker 分组不能用于发布', async () => {
  api.params.id = '18';
  await mount();
  button('发布').click();
  const dialog = await propertiesError('请选择可执行当前目标同步的 Worker 分组。');
  await dismissPropertiesError(dialog);
  expect(api.put).not.toHaveBeenCalled();
  expect(api.post).not.toHaveBeenCalled();
  button('保存草稿').click();
  await vi.waitFor(() => expect(api.put).toHaveBeenCalledWith(`${base}/18/step`, expect.objectContaining({
    expectedRevision: '2', config: expect.objectContaining({ workerGroup: 'removed-worker' }),
  }), { silentError: true }));
  expect(api.post).not.toHaveBeenCalled();
});

it('已发布的任务只读，不能保存或再次发布', async () => {
  api.params.id = '19';
  app = createApp(Wizard);
  app.mount(host);
  await vi.waitFor(() => expect(host.textContent).toContain('执行参数配置'));
  expect(host.querySelector('fieldset:disabled')).not.toBeNull();
  expect(button('保存草稿').disabled).toBe(true);
  expect(button('发布').disabled).toBe(true);
  expect(api.put).not.toHaveBeenCalled();
});

it('引擎能力读取失败时不能继续配置已有草稿', async () => {
  caps = undefined;
  api.params.id = '18';
  await mount();
  await vi.waitFor(() => expect(host.textContent).toContain('部分选项加载失败，请重试后继续配置。'));
  expect(button('保存草稿').disabled).toBe(true);
  expect(button('发布').disabled).toBe(true);
});

it('打开实时同步草稿时显示启动方式和删除处理，不显示 Cron、执行策略和延迟时间', async () => {
  api.params.id = '20';
  await mount();
  expect(radio('实时同步（CDC）').checked).toBe(true);
  expect(radio('只同步启动之后的变更').checked).toBe(true);
  expect(radio('先同步现有数据，再持续同步变更').checked).toBe(false);
  for (const label of ['启动方式', '删除处理', '失败重试次数', '失败重试间隔', 'Worker分组']) {
    expect(host.textContent).toContain(label);
  }
  for (const label of ['执行策略', '延迟执行时间', '调度周期：']) {
    expect(host.textContent).not.toContain(label);
  }
});

it('在属性步骤改为实时同步后保存，提交实时任务类型、默认选项和实时 Worker 分组', async () => {
  api.params.id = '22';
  await mount();
  expect(radio('手动执行').checked).toBe(true);
  expect(host.textContent).toContain('延迟执行时间');
  expect(radio('实时同步（CDC）').disabled).toBe(false);
  radio('实时同步（CDC）').click();
  await vi.waitFor(() => expect(host.textContent).toContain('启动方式'));
  button('保存草稿').click();
  await vi.waitFor(() => expect(api.put).toHaveBeenCalledWith(`${base}/22/step`, expect.objectContaining({
    expectedRevision: '2',
    config: expect.objectContaining({
      executionMethod: 'REALTIME', taskType: 1, cron: '', delayTime: 0, executionStrategy: 'SERIAL_DISCARD',
      cdcStartupMode: 'INITIAL', cdcSyncDelete: true, workerGroup: 'seatunnel-cdc', scheduleEnabled: false,
    }),
  }), { silentError: true }));
});

it('实时同步草稿使用批任务 Worker 分组时不能发布', async () => {
  api.params.id = '21';
  await mount();
  button('发布').click();
  await propertiesError('请选择可运行实时同步的 Worker 分组。');
  expect(api.put).not.toHaveBeenCalled();
});

it('第四步点击发布自动保存并预检，通过后提交并提醒启动前确认事项', async () => {
  const success = vi.spyOn(message, 'success').mockImplementation(() => undefined as never);
  const warning = vi.spyOn(message, 'warning').mockImplementation(() => undefined as never);
  validation = { valid: true, messages: [], notices: ['平台账号无法确认复制权限，请确认 Worker 连接所用账号'] };
  api.params.id = '20';
  await mount();
  expect(button('执行预检')).toBeUndefined();
  button('发布').click();
  await vi.waitFor(() => expect(success).toHaveBeenCalledWith('任务已发布，可在任务列表启动实时同步'));
  expect(api.put).toHaveBeenCalledTimes(1);
  expect(api.put.mock.invocationCallOrder[0]).toBeLessThan(api.post.mock.invocationCallOrder[0]!);
  expect(api.post.mock.calls).toEqual([
    [`${base}/20/validate`, undefined, { silentError: true }],
    [`${base}/20/submit`, { expectedRevision: '3', trigger: false }, { silentError: true }],
  ]);
  expect(warning).toHaveBeenCalledWith('启动前请确认：平台账号无法确认复制权限，请确认 Worker 连接所用账号', 10);
});

it('发布遇到来源库预检错误时只弹一次，关闭后再次发布会重新预检', async () => {
  validation = { valid: false, messages: ['来源库未开启 wal_level=logical'], notices: ['平台账号无法确认复制权限'] };
  api.params.id = '20';
  await mount();
  button('发布').click();
  const dialog = await propertiesError('来源库未开启 wal_level=logical');
  expect(dialog.textContent).not.toContain('平台账号无法确认复制权限');
  expect(api.post.mock.calls.map(([path]) => path)).toEqual([`${base}/20/validate`]);
  await dismissPropertiesError(dialog);

  validation = { valid: true, messages: [] };
  button('发布').click();
  await vi.waitFor(() => expect(api.post.mock.calls.map(([path]) => path)).toEqual([
    `${base}/20/validate`, `${base}/20/validate`, `${base}/20/submit`,
  ]));
});

it('发布时保存失败仅显示一次业务错误，关闭后保留输入并可重试发布', async () => {
  const detail = '整库同步向导步骤校验失败：请为 SeaTunnel 配置专用 DS 环境、已部署执行脚本的 Worker 分组及受管数据连接';
  api.params.id = '22';
  api.put.mockRejectedValueOnce({ code: 1_500_013_028, msg: detail });
  await mount();

  const delay = host.querySelector<HTMLInputElement>('[placeholder="请输入延迟执行时间"]')!;
  delay.value = '7';
  delay.dispatchEvent(new Event('input', { bubbles: true }));
  await nextTick();
  const publish = button('发布');
  publish.click();
  publish.click();
  const dialog = await propertiesError(detail);
  expect(api.put).toHaveBeenCalledTimes(1);
  expect(api.put).toHaveBeenCalledWith(`${base}/22/step`, expect.objectContaining({
    config: expect.objectContaining({ delayTime: 7 }),
  }), { silentError: true });
  expect(api.post).not.toHaveBeenCalled();
  await dismissPropertiesError(dialog);
  expect(publish.disabled).toBe(false);
  expect(delay.value).toBe('7');

  publish.click();
  await vi.waitFor(() => expect(api.post.mock.calls.map(([path]) => path)).toEqual([
    `${base}/22/validate`, `${base}/22/submit`,
  ]));
  expect(api.put).toHaveBeenCalledTimes(2);
  expect([...document.querySelectorAll('[role="dialog"]')].filter((el) => !el.closest('[style*="display: none"]'))).toHaveLength(0);
});

it('发布请求失败单独提示并静默核对任务状态', async () => {
  api.params.id = '22';
  api.post.mockResolvedValueOnce(validation).mockRejectedValueOnce(new Error('调度平台连接失败'));
  await mount();
  button('发布').click();
  const dialog = await propertiesError('调度平台连接失败');
  expect(dialog.textContent).toContain('发布未确认');
  await vi.waitFor(() => expect(api.get).toHaveBeenLastCalledWith(`${base}/22`, { silentError: true }));
  await dismissPropertiesError(dialog);
  expect(button('发布').disabled).toBe(false);
});

it('所选连接方向不支持实时同步时仍可选择并保存草稿，预检发布时指出限制', async () => {
  caps = [{ ...capability, realtimeTargetsBySource: { MYSQL: ['POSTGRESQL'] } }];
  const reason = '实时同步暂不支持从 PostgreSQL 同步到 PostgreSQL';
  api.params.id = '22';
  await mount();
  expect(radio('实时同步（CDC）').disabled).toBe(false);
  expect(radio('实时同步（CDC）').closest('[title]')?.getAttribute('title')).toBe(reason);
  radio('实时同步（CDC）').click();
  await vi.waitFor(() => expect(host.textContent).toContain('启动方式'));
  button('保存草稿').click();
  await vi.waitFor(() => expect(api.put).toHaveBeenCalledWith(`${base}/22/step`, expect.objectContaining({
    config: expect.objectContaining({ executionMethod: 'REALTIME', taskType: 1 }),
  }), { silentError: true }));
  app.unmount();

  await mount();
  expect(radio('实时同步（CDC）').checked).toBe(true);
  button('发布').click();
  await propertiesError(reason);
  expect(api.put).toHaveBeenCalledTimes(1);
  expect(api.post).not.toHaveBeenCalled();
});

it('没有实时 Worker 分组时可以选择实时同步，发布时显示环境提示', async () => {
  caps = [{ ...capability, realtimeWorkerGroups: [] }];
  api.params.id = '22';
  await mount();
  expect(radio('实时同步（CDC）').disabled).toBe(false);
  expect(radio('实时同步（CDC）').closest('[title]')?.getAttribute('title')).toBe('当前没有可运行实时同步的 Worker 分组');
  expect(host.textContent).not.toContain('当前没有可运行实时同步的 Worker 分组');
  radio('实时同步（CDC）').click();
  await vi.waitFor(() => expect(host.textContent).toContain('启动方式'));
  button('发布').click();
  await propertiesError('当前没有可运行实时同步的 Worker 分组');
  expect(api.post).not.toHaveBeenCalled();
});

it('目标库不支持周期运行时仍可保存配置，重开后回显 Cron 和两组策略', async () => {
  caps = [{ ...capability, periodicTargetProducts: [] }];
  api.params.id = '22';
  await mount();
  radio('周期执行（Cron）').click();
  const cron = await vi.waitFor(() => {
    const input = host.querySelector<HTMLInputElement>('#fws-cron');
    expect(input).not.toBeNull();
    return input!;
  });
  cron.value = '0 15 9 * * ?';
  cron.dispatchEvent(new Event('input', { bubbles: true }));
  await nextTick();
  const policy = (group: string, text: string) =>
    [...host.querySelectorAll(`[aria-labelledby="fws-policy-${group}"] label`)]
      .find((item) => item.querySelector('.fws-policy-name')?.textContent === text)!.querySelector('input')!;
  policy('error', '错误继续执行').click();
  await nextTick();
  policy('dirty', '忽略').click();
  await nextTick();
  button('保存草稿').click();
  await vi.waitFor(() => expect(api.put).toHaveBeenCalledWith(`${base}/22/step`, expect.objectContaining({
    config: expect.objectContaining({ executionMethod: 'CRON', taskType: 3, cron: '0 15 9 * * ?',
      errorContinue: true, dirtyDataStrategy: 'IGNORE' }),
  }), { silentError: true }));
  app.unmount();
  await mount();
  expect(host.querySelector<HTMLInputElement>('#fws-cron')?.value).toBe('0 15 9 * * ?');
  expect(policy('error', '错误继续执行').checked).toBe(true);
  expect(policy('dirty', '忽略').checked).toBe(true);
  button('发布').click();
  await propertiesError('SeaTunnel Zeta 同步到 PostgreSQL 时仅支持手动执行。');
  expect(api.post).not.toHaveBeenCalled();
});
