import type { Wizard } from './index';

import { beforeEach, describe, expect, it, vi } from 'vitest';

import {
  createDefaultConfig,
  createWizard,
  deleteWizard,
  FULL_SYNC_ENGINE_LABEL,
  fullSyncExecutionMethodLabels,
  fullSyncPublicationLabel,
  getDatabaseOptions,
  getDatabaseTables,
  getFullSyncCapabilities,
  getWizardInstance,
  getWizardInstanceLog,
  getWizardInstances,
  hasFullSyncInstanceHistory,
  isPublishedFullSync,
  isRealtimeFullSync,
  offlineWizard,
  publishWizard,
  reconcileWizard,
  runWizardOnce,
  saveWizardStep,
  scheduleWizard,
  stopWizardInstance,
  streamWizard,
  unpublishWizard,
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
      { silentError: true },
    );
    expect(config.executionMode).toBe('DOLPHIN_SEATUNNEL');
    expect(config.engine).toBe('SEATUNNEL');
    expect(config.executionMethod).toBe('MANUAL');
    expect(config.cdcStartupMode).toBeUndefined();
    expect(config.cdcSyncDelete).toBeUndefined();
    expect(config.targetSyncExit).toBe(true);
    expect(config.writeMode).toBeUndefined();
    expect(config.targetDropTable).toBeUndefined();
    expect(request.post).toHaveBeenCalledTimes(1);
  });

  it.each([1, 2, 3])('第 %i 步保存沿用请求错误提示', async (step) => {
    const config = createDefaultConfig();
    await saveWizardStep('10', step, config, '2');
    expect(request.put).toHaveBeenCalledWith('/dataforge/full-sync/wizard/10/step', {
      id: '10', step, config, expectedRevision: '2',
    });
  });

  it('预检、发布、运行、调度与下线分别使用真实向导接口', async () => {
    const id = '90071992547409931';
    const revision = '90071992547409932';
    const prefix = `/dataforge/full-sync/wizard/${id}`;

    await validateWizard(id);
    await publishWizard(id, revision);
    await publishWizard(id, revision, { silentError: true });
    await scheduleWizard(id, revision, true);
    await runWizardOnce(id, revision);
    await offlineWizard(id, revision);
    await unpublishWizard(id, revision);
    await reconcileWizard(id, revision);

    expect(request.post.mock.calls).toEqual([
      [`${prefix}/validate`, undefined, { silentError: true }],
      [`${prefix}/submit`, { expectedRevision: revision, trigger: false }, undefined],
      [`${prefix}/submit`, { expectedRevision: revision, trigger: false }, { silentError: true }],
      [`${prefix}/schedule`, { enabled: true, expectedRevision: revision }],
      [`${prefix}/run`, { expectedRevision: revision }],
      [`${prefix}/offline`, { expectedRevision: revision }],
      [`${prefix}/unpublish`, { expectedRevision: revision }],
      [`${prefix}/reconcile`, { expectedRevision: revision }],
    ]);
  });

  it('实时同步的启动、停止和重新同步使用同一个启停接口', async () => {
    const id = '90071992547409931';
    const revision = '90071992547409932';
    const path = `/dataforge/full-sync/wizard/${id}/stream`;

    await streamWizard(id, revision, true);
    await streamWizard(id, revision, false);
    await streamWizard(id, revision, true, true);

    expect(request.post.mock.calls).toEqual([
      [path, { enabled: true, expectedRevision: revision, reset: false }],
      [path, { enabled: false, expectedRevision: revision, reset: false }],
      [path, { enabled: true, expectedRevision: revision, reset: true }],
    ]);
  });

  it('手动任务确认重新执行时才带上确认标记', async () => {
    const id = '9007199254740993';
    const revision = '9007199254740995';
    const path = `/dataforge/full-sync/wizard/${id}/run`;

    await runWizardOnce(id, revision);
    await runWizardOnce(id, revision, true);

    expect(request.post.mock.calls).toEqual([
      [path, { expectedRevision: revision }],
      [path, { expectedRevision: revision, rerun: true }],
    ]);
  });

  it('预检结果区分阻止发布的问题和只需人工确认的提示', async () => {
    const checked = { valid: true, messages: [], notices: ['平台账号无法确认复制权限，请人工确认'] };
    request.post.mockResolvedValueOnce(checked);
    expect(await validateWizard('12')).toEqual(checked);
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

  it('读取单个实例时可以关闭全局错误提示，由调用方自行兜底', async () => {
    const id = '90071992547409931';
    const path = `/dataforge/full-sync/wizard/${id}/instances/145`;

    await getWizardInstance(id, 145);
    await getWizardInstance(id, 145, { silentError: true });

    expect(request.get.mock.calls).toEqual([[path], [path, { silentError: true }]]);
  });

  it('读取整库同步 SeaTunnel 引擎的服务端能力说明，包含实时同步的分组和方向', async () => {
    const capabilities = [
      {
        code: 'SEATUNNEL', available: true, description: '执行引擎', workerGroups: ['seatunnel-batch'],
        sourceProducts: ['MYSQL', 'POSTGRESQL'], targetProducts: ['POSTGRESQL'], periodicTargetProducts: ['POSTGRESQL'],
        targetsBySource: { MYSQL: ['POSTGRESQL'], POSTGRESQL: ['POSTGRESQL'] },
        realtimeWorkerGroups: ['seatunnel-cdc'],
        realtimeTargetsBySource: { MYSQL: ['MYSQL', 'POSTGRESQL'], POSTGRESQL: ['MYSQL', 'POSTGRESQL'] },
      },
    ];
    request.get.mockResolvedValueOnce(capabilities);
    expect(await getFullSyncCapabilities()).toEqual(capabilities);
    expect(request.get).toHaveBeenCalledWith('/dataforge/full-sync/wizard/capabilities');
  });

  it('按执行方式识别实时同步，按工作流和发布状态识别实例历史与上线', () => {
    const wizard: Wizard = {
      id: '12',
      revision: '2',
      currentStep: 4,
      status: 'SUBMITTED',
      config: { ...createDefaultConfig(), taskStatus: 1 },
    };
    const realtime: Wizard = {
      ...wizard,
      dsWorkflowCode: '90071992547409931',
      streamRunNo: 3,
      streamBaseRunNo: 2,
      streamJobId: '12000003',
      streamSlotName: 'dh_full_sync_12',
      config: { ...wizard.config, executionMethod: 'REALTIME', taskType: 1, cdcStartupMode: 'INITIAL', cdcSyncDelete: true },
    };
    expect(isRealtimeFullSync(wizard)).toBe(false);
    expect(isRealtimeFullSync({ ...wizard, config: { ...wizard.config, executionMethod: 'CRON' } })).toBe(false);
    expect(isRealtimeFullSync(realtime)).toBe(true);
    expect(hasFullSyncInstanceHistory(wizard)).toBe(false);
    expect(hasFullSyncInstanceHistory(realtime)).toBe(true);
    expect(isPublishedFullSync(realtime)).toBe(true);
    expect(fullSyncPublicationLabel(realtime)).toBe('已发布');
    expect(fullSyncPublicationLabel({ ...realtime, status: 'DRAFT' })).toBe('草稿');
    expect(fullSyncPublicationLabel({ ...realtime, config: { ...realtime.config, taskStatus: 0 } })).toBe('已下线');
    expect(isPublishedFullSync({ ...realtime, config: { ...realtime.config, taskStatus: 0 } })).toBe(false);
    expect(isPublishedFullSync({ ...realtime, status: 'UNKNOWN' })).toBe(false);
    expect(FULL_SYNC_ENGINE_LABEL).toBe('SeaTunnel Zeta');
    expect(fullSyncExecutionMethodLabels).toEqual({
      CRON: 'Cron表单式', MANUAL: '手动执行', REALTIME: '实时同步（CDC）',
    });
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

  it('保留目录里的视图标记，以便目标映射排除已占用的名称', async () => {
    const tables = [
      { tableName: 'orders', remarks: '订单', viewTable: false },
      { tableName: 'orders_view', remarks: '订单视图', viewTable: true },
      { tableName: 'items', remarks: '明细' },
    ];
    request.get.mockResolvedValueOnce(tables);
    expect(await getDatabaseTables('12')).toEqual([
      { name: 'orders', comment: '订单', viewTable: false },
      { name: 'orders_view', comment: '订单视图', viewTable: true },
      { name: 'items', comment: '明细' },
    ]);
  });
});
