import type { Wizard } from './index';

import { beforeEach, describe, expect, it, vi } from 'vitest';

import {
  createDefaultConfig,
  createWizard,
  deleteWizard,
  fullSyncEngineForMode,
  fullSyncEngineLabel,
  getDatabaseOptions,
  getDatabaseTables,
  getFullSyncCapabilities,
  getWizardInstanceLog,
  getWizardInstances,
  hasFullSyncInstanceHistory,
  isActiveFullSync,
  isConvertibleFullSyncDraft,
  isManagedFullSync,
  isRetiredFullSyncMode,
  offlineWizard,
  publishWizard,
  reconcileWizard,
  runWizardOnce,
  saveWizardStep,
  scheduleWizard,
  stopWizardInstance,
  validateWizard,
} from './index';

const request = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
  delete: vi.fn(),
}));
vi.mock('#/api/request', () => ({ requestClient: request }));

describe('整库同步配置契约', () => {
  beforeEach(() => vi.clearAllMocks());

  it('创建和最终保存仅操作草稿，保留无损编号与版本', async () => {
    const id = '90071992547409931';
    const revision = '90071992547409932';
    const config = {
      ...createDefaultConfig(),
      taskName: '整库配置',
      sourceDatabaseId: id,
      targetDatabaseId: '90071992547409933',
    };
    await createWizard(config);
    await saveWizardStep(id, 4, config, revision);
    expect(request.post).toHaveBeenCalledWith('/dataforge/full-sync/wizard', {
      step: 1,
      config,
    });
    expect(request.put).toHaveBeenCalledWith(
      `/dataforge/full-sync/wizard/${id}/step`,
      { id, step: 4, config, expectedRevision: revision },
    );
    expect(config.executionMode).toBe('DOLPHIN_SEATUNNEL');
    expect(config.engine).toBe('SEATUNNEL');
    expect(config.targetSyncExit).toBe(true);
    expect(config.writeMode).toBeUndefined();
    expect(config.targetDropTable).toBeUndefined();
    expect(request.post).toHaveBeenCalledTimes(1);
  });

  it('预检、发布、运行、调度与下线分别使用真实向导接口', async () => {
    const id = '90071992547409931';
    const revision = '90071992547409932';
    const prefix = `/dataforge/full-sync/wizard/${id}`;

    await validateWizard(id);
    await publishWizard(id, revision);
    await scheduleWizard(id, revision, true);
    await runWizardOnce(id, revision);
    await offlineWizard(id, revision);
    await reconcileWizard(id, revision);

    expect(request.post.mock.calls).toEqual([
      [`${prefix}/validate`],
      [`${prefix}/submit`, { expectedRevision: revision, trigger: false }],
      [`${prefix}/schedule`, { enabled: true, expectedRevision: revision }],
      [`${prefix}/run`, { expectedRevision: revision }],
      [`${prefix}/offline`, { expectedRevision: revision }],
      [`${prefix}/reconcile`, { expectedRevision: revision }],
    ]);
  });

  it('调度实例按平台任务查询，可读取日志并停止指定实例', async () => {
    const id = '90071992547409931';
    const prefix = `/dataforge/full-sync/wizard/${id}/instances`;

    await getWizardInstances(id, 2, 20);
    await getWizardInstanceLog(id, 145);
    await stopWizardInstance(id, 145);

    expect(request.get.mock.calls).toEqual([
      [prefix, { params: { pageNo: 2, pageSize: 20 } }],
      [`${prefix}/145/log`],
    ]);
    expect(request.post).toHaveBeenCalledWith(`${prefix}/145/stop`);
  });

  it('读取整库同步 SeaTunnel 引擎的服务端能力说明', async () => {
    const capabilities = [
      { code: 'SEATUNNEL', available: true, description: '执行引擎', workerGroups: ['seatunnel-batch'], sourceProducts: ['MYSQL', 'POSTGRESQL'], targetProducts: ['POSTGRESQL'], periodicTargetProducts: ['POSTGRESQL'], targetsBySource: { MYSQL: ['POSTGRESQL'], POSTGRESQL: ['POSTGRESQL'] } },
    ];
    request.get.mockResolvedValueOnce(capabilities);
    expect(await getFullSyncCapabilities()).toEqual(capabilities);
    expect(request.get).toHaveBeenCalledWith('/dataforge/full-sync/wizard/capabilities');
  });

  it('区分已停用的受管 DB Switch 与历史本地 DB Switch，实例历史关联工作流', () => {
    const legacy: Wizard = {
      id: '1',
      revision: '2',
      currentStep: 4,
      status: 'SUBMITTED',
      config: { ...createDefaultConfig(), engine: 'DBSWITCH', executionMode: 'DBSWITCH' },
    };
    const managed: Wizard = {
      ...legacy,
      managed: true,
      dsWorkflowCode: '90071992547409931',
      config: { ...legacy.config, executionMode: 'DOLPHIN_DBSWITCH' },
    };
    expect(isManagedFullSync(legacy)).toBe(false);
    expect(fullSyncEngineLabel(legacy)).toBe('DB Switch（历史）');
    expect(hasFullSyncInstanceHistory(legacy)).toBe(false);
    expect(isRetiredFullSyncMode(legacy.config.executionMode)).toBe(false);
    expect(isManagedFullSync(managed)).toBe(true);
    expect(fullSyncEngineLabel(managed)).toBe('DB Switch（已停用）');
    expect(isRetiredFullSyncMode(managed.config.executionMode)).toBe(true);
    expect(isActiveFullSync(managed)).toBe(false);
    expect(hasFullSyncInstanceHistory(managed)).toBe(true);
    const datax: Wizard = { ...managed, config: { ...managed.config, engine: 'DATAX', executionMode: 'DOLPHIN_DATAX' } };
    expect(fullSyncEngineLabel(datax)).toBe('DataX（已停用）');
    expect(isActiveFullSync(datax)).toBe(false);
  });

  it('只有未在调度器留下对象的草稿可以改由 SeaTunnel 执行', () => {
    const draft: Wizard = {
      id: '1',
      revision: '2',
      currentStep: 2,
      status: 'DRAFT',
      managed: true,
      config: { ...createDefaultConfig(), engine: 'DATAX', executionMode: 'DOLPHIN_DATAX' },
    };
    expect(isConvertibleFullSyncDraft(draft)).toBe(true);
    expect(isConvertibleFullSyncDraft({ ...draft, status: 'FAILED' })).toBe(true);
    expect(isConvertibleFullSyncDraft({ ...draft, status: 'FAILED', dsWorkflowCode: '90071992547409931' })).toBe(false);
    expect(isConvertibleFullSyncDraft({ ...draft, dataAccessId: 0 })).toBe(false);
    expect(isConvertibleFullSyncDraft({ ...draft, status: 'SUBMITTED' })).toBe(false);
  });

  it('识别受管 SeaTunnel 任务的引擎名称及运行实例历史', () => {
    const wizard: Wizard = {
      id: '12',
      revision: '2',
      currentStep: 4,
      status: 'SUBMITTED',
      managed: true,
      dsWorkflowCode: '90071992547409931',
      config: { ...createDefaultConfig(), engine: 'SEATUNNEL', executionMode: 'DOLPHIN_SEATUNNEL' },
    };
    expect(fullSyncEngineForMode(wizard.config.executionMode)).toBe('SEATUNNEL');
    expect(fullSyncEngineLabel(wizard)).toBe('SeaTunnel Zeta');
    expect(isActiveFullSync(wizard)).toBe(true);
    expect(isActiveFullSync({ ...wizard, managed: false })).toBe(false);
    expect(hasFullSyncInstanceHistory(wizard)).toBe(true);
  });

  it('删除提交当前版本，服务端可以拒绝过期操作', async () => {
    await deleteWizard('90071992547409931', '90071992547409932');
    expect(request.delete).toHaveBeenCalledWith(
      '/dataforge/full-sync/wizard/90071992547409931',
      { params: { expectedRevision: '90071992547409932' } },
    );
  });

  it('连接与表选项沿用项目元数据契约', async () => {
    request.get.mockResolvedValueOnce([
      {
        id: '90071992547409931',
        name: 'ODS',
        databaseTypeName: 'Doris',
        iconPath: '/custom/doris.svg',
        productId: 'DORIS',
        categoryCode: 'ANALYTICAL',
        databaseSchema: 'ods',
      },
    ]);
    expect(await getDatabaseOptions()).toEqual([
      {
        id: '90071992547409931',
        name: 'ODS',
        type: 'Doris',
        iconPath: '/custom/doris.svg',
        productId: 'DORIS',
        categoryCode: 'ANALYTICAL',
        databaseName: 'ods',
      },
    ]);
    request.get.mockResolvedValueOnce([
      { tableName: 'source_table', remarks: '来源表' },
    ]);
    expect(await getDatabaseTables('90071992547409931')).toEqual([
      { name: 'source_table', comment: '来源表' },
    ]);
  });
});
