import type { FullSyncConfig } from '#/api/dataforge/fullsync';

import { describe, expect, it } from 'vitest';

import {
  batchWorkerGroups,
  databaseChoices,
  realtimeUnavailableReason,
  realtimeWorkerGroups,
  reconcileTableSelection,
  switchExecutionMethod,
  tableCheckboxState,
  targetProductsForSource,
  toggleVisibleTables,
  workerGroupsFor,
} from './selection';

describe('整库同步连接类型按 SeaTunnel 能力区分读写方向', () => {
  const connections = [
    { id: '90071992547409931', name: '业务系统', type: 'MySQL 8', productId: 'MYSQL', categoryCode: 'RELATIONAL' },
    { id: '2', name: '时序数据', type: 'TDengine', productId: 'TDENGINE', categoryCode: 'TIME_SERIES' },
    { id: '3', name: '分析仓库', type: 'MaxCompute', productId: 'ODPS', categoryCode: 'ANALYTICAL' },
    { id: '4', name: '企业库', type: 'GBase 8c', categoryCode: 'RELATIONAL' },
    { id: '5', name: '缓存', type: 'Redis', categoryCode: 'NOSQL_CACHE' },
    { id: '6', name: '数据仓库', type: 'PostgreSQL', productId: 'POSTGRESQL', categoryCode: 'RELATIONAL' },
  ];

  it('按规范产品编号识别连接，目录中的不支持类型仍可查看', () => {
    expect(databaseChoices(connections, ['MYSQL', 'TDENGINE']).map(({ id, disabled }) => [id, disabled])).toEqual([
      ['90071992547409931', false], ['2', false], ['3', true], ['4', true], ['6', true],
    ]);
    expect(databaseChoices(connections, ['TDENGINE']).filter((choice) => !choice.disabled).map((choice) => choice.type)).toEqual(['TDengine']);
  });

  it('没有能力信息时结构化连接全部置灰，非结构化连接不出现', () => {
    expect(databaseChoices(connections, []).every((choice) => choice.disabled)).toBe(true);
    expect(databaseChoices(connections).every((choice) => choice.disabled)).toBe(true);
    expect(databaseChoices(connections, ['POSTGRESQL']).map((choice) => choice.type)).not.toContain('Redis');
  });

  it('已知源库时使用方向配对，不从其他源库的写入能力反推', () => {
    const capability = {
      code: 'SEATUNNEL' as const,
      available: true,
      description: '',
      targetProducts: ['MYSQL', 'POSTGRESQL'],
      targetsBySource: { MYSQL: ['MYSQL'], POSTGRESQL: ['MYSQL', 'POSTGRESQL'] },
    };
    expect(targetProductsForSource(capability)).toEqual(['MYSQL', 'POSTGRESQL']);
    expect(targetProductsForSource(capability, 'MYSQL')).toEqual(['MYSQL']);
    expect(targetProductsForSource(capability, 'TDENGINE')).toEqual([]);
    expect(targetProductsForSource({ ...capability, targetsBySource: undefined }, 'MYSQL')).toEqual(['MYSQL', 'POSTGRESQL']);
  });

  it('批任务使用 SeaTunnel 专用的 Worker 分组和连接方向', () => {
    const capability = {
      code: 'SEATUNNEL' as const,
      available: true,
      description: '',
      workerGroups: ['seatunnel-batch'],
      sourceProducts: ['POSTGRESQL'],
      targetProducts: ['POSTGRESQL'],
      periodicTargetProducts: ['POSTGRESQL'],
      targetsBySource: { POSTGRESQL: ['POSTGRESQL'] },
    };
    expect(batchWorkerGroups(capability)).toEqual(['seatunnel-batch']);
    expect(batchWorkerGroups({ ...capability, workerGroups: undefined })).toEqual([]);
    expect(batchWorkerGroups()).toEqual([]);
    expect(targetProductsForSource(capability, 'POSTGRESQL')).toEqual(['POSTGRESQL']);
    expect(targetProductsForSource(capability, 'DORIS')).toEqual([]);
  });
});

describe('整库同步实时同步的可用范围', () => {
  const capability = {
    code: 'SEATUNNEL' as const,
    available: true,
    description: '',
    workerGroups: ['seatunnel-batch'],
    realtimeWorkerGroups: ['seatunnel-cdc'],
    realtimeTargetsBySource: { MYSQL: ['MYSQL', 'POSTGRESQL'], POSTGRESQL: ['POSTGRESQL'] },
  };
  const mysql = { productId: 'MYSQL', type: 'MySQL 8' };
  const postgres = { productId: 'POSTGRESQL', type: 'PostgreSQL' };
  const doris = { productId: 'DORIS', type: 'Doris' };

  it('实时同步使用单独登记的 Worker 分组', () => {
    expect(realtimeWorkerGroups(capability)).toEqual(['seatunnel-cdc']);
    expect(realtimeWorkerGroups({ ...capability, realtimeWorkerGroups: undefined })).toEqual([]);
    expect(workerGroupsFor(capability, 'REALTIME')).toEqual(['seatunnel-cdc']);
    expect(workerGroupsFor(capability, 'CRON')).toEqual(['seatunnel-batch']);
    expect(workerGroupsFor(capability)).toEqual(['seatunnel-batch']);
    expect(workerGroupsFor(undefined, 'REALTIME')).toEqual([]);
  });

  it('支持的方向可以选择，不支持的方向给出两端的连接类型', () => {
    expect(realtimeUnavailableReason(capability, mysql, postgres)).toBe('');
    expect(realtimeUnavailableReason(capability, postgres, postgres)).toBe('');
    expect(realtimeUnavailableReason(capability, postgres, mysql)).toBe('实时同步暂不支持从 PostgreSQL 同步到 MySQL 8');
    expect(realtimeUnavailableReason(capability, mysql, doris)).toBe('实时同步暂不支持从 MySQL 8 同步到 Doris');
    expect(realtimeUnavailableReason(capability, doris, mysql)).toBe('实时同步暂不支持从 Doris 同步到 MySQL 8');
    expect(realtimeUnavailableReason(capability, { type: '未知类型' }, mysql)).toBe('实时同步暂不支持从 未知类型 同步到 MySQL 8');
  });

  it('没有实时 Worker 分组时不能选择，连接未选定时不按方向拦截', () => {
    expect(realtimeUnavailableReason({ ...capability, realtimeWorkerGroups: [] }, mysql, postgres))
      .toBe('当前没有可运行实时同步的 Worker 分组');
    expect(realtimeUnavailableReason(undefined, mysql, postgres)).toBe('当前没有可运行实时同步的 Worker 分组');
    expect(realtimeUnavailableReason(capability, mysql)).toBe('');
    expect(realtimeUnavailableReason(capability)).toBe('');
    expect(realtimeUnavailableReason({ ...capability, realtimeTargetsBySource: undefined }, mysql, postgres))
      .toBe('实时同步暂不支持从 MySQL 8 同步到 PostgreSQL');
  });
});

describe('整库同步切换执行方式', () => {
  const manual: FullSyncConfig = {
    taskName: '切换执行方式',
    taskType: 2,
    sourceSelectedTables: ['A'],
    executionMethod: 'MANUAL',
    cron: '',
    retryTimes: 0,
    retryInterval: 1,
    delayTime: 5,
    executionStrategy: 'SERIAL_PRIORITY',
    scheduleEnabled: false,
    workerGroup: 'seatunnel-batch',
  };

  it('改为实时同步时使用实时任务类型、默认启动方式和实时 Worker 分组', () => {
    const realtime = switchExecutionMethod(manual, 'REALTIME', ['seatunnel-cdc', 'seatunnel-cdc-2']);
    expect(realtime).toMatchObject({
      executionMethod: 'REALTIME', taskType: 1, cron: '', delayTime: 0, executionStrategy: 'SERIAL_DISCARD',
      cdcStartupMode: 'INITIAL', cdcSyncDelete: true, workerGroup: 'seatunnel-cdc', scheduleEnabled: false,
    });
    expect(manual.executionMethod).toBe('MANUAL');
    const tuned = switchExecutionMethod(
      { ...realtime, cdcStartupMode: 'LATEST', cdcSyncDelete: false, retryTimes: 3, workerGroup: 'seatunnel-cdc-2' },
      'REALTIME',
      ['seatunnel-cdc', 'seatunnel-cdc-2'],
    );
    expect(tuned).toMatchObject({ cdcStartupMode: 'LATEST', cdcSyncDelete: false, retryTimes: 3, workerGroup: 'seatunnel-cdc-2' });
  });

  it('离开实时同步时清空实时选项，恢复批任务的执行策略和 Worker 分组', () => {
    const realtime = { ...switchExecutionMethod(manual, 'REALTIME', ['seatunnel-cdc']), retryTimes: 3 };
    const periodic = switchExecutionMethod({ ...realtime, cron: '0 0 1 * * ?' }, 'CRON', ['seatunnel-batch']);
    expect(periodic).toMatchObject({
      executionMethod: 'CRON', taskType: 3, cron: '0 0 1 * * ?', retryTimes: 3,
      executionStrategy: 'SERIAL_WAIT', workerGroup: 'seatunnel-batch',
    });
    expect(periodic.cdcStartupMode).toBeUndefined();
    expect(periodic.cdcSyncDelete).toBeUndefined();
    expect(JSON.parse(JSON.stringify(periodic))).not.toHaveProperty('cdcStartupMode');
    const once = switchExecutionMethod(periodic, 'MANUAL', ['seatunnel-batch']);
    expect(once).toMatchObject({ executionMethod: 'MANUAL', taskType: 2, cron: '', retryTimes: 0, executionStrategy: 'SERIAL_WAIT' });
  });

  it('批任务之间切换保留执行策略；没有可用分组时保留原分组', () => {
    const periodic = switchExecutionMethod({ ...manual, scheduleEnabled: true }, 'CRON', []);
    expect(periodic).toMatchObject({
      executionMethod: 'CRON', executionStrategy: 'SERIAL_PRIORITY', delayTime: 5,
      workerGroup: 'seatunnel-batch', scheduleEnabled: false,
    });
  });
});

describe('整库同步来源表重新选择', () => {
  it('表头仅按搜索结果显示未选、半选和全选，空结果禁用', () => {
    const visible = [{ name: 'A' }, { name: 'B' }];
    expect(tableCheckboxState(visible, ['C'])).toEqual({ checked: false, indeterminate: false, disabled: false });
    expect(tableCheckboxState(visible, ['A', 'C'])).toEqual({ checked: false, indeterminate: true, disabled: false });
    expect(tableCheckboxState(visible, ['A', 'B', 'C'])).toEqual({ checked: true, indeterminate: false, disabled: false });
    expect(tableCheckboxState([], ['C'])).toEqual({ checked: false, indeterminate: false, disabled: true });
  });

  it('勾选或取消当前搜索结果时保留其他已勾选的表', () => {
    const visible = [{ name: 'A' }, { name: 'B' }];
    const all = toggleVisibleTables(visible, ['C', 'A'], true);
    expect(all).toEqual(['C', 'A', 'B']);
    expect(toggleVisibleTables(visible, all, false)).toEqual(['C']);
  });

  it('配置两张表后移除一张，后续保存仅保留可见表的映射和属性', () => {
    const config: FullSyncConfig = {
      taskName: '选择来源表回归',
      taskType: 2,
      sourceSelectedTables: ['A', 'B'],
      configMap: {
        A: { targetTableName: 'ODS_A' },
        B: { targetTableName: 'ODS_B' },
      },
      tableProperties: {
        A: { targetTable: 'ODS_A', partitionRule: 'A_RULE' },
        B: { targetTable: 'ODS_B', partitionRule: 'B_RULE' },
      },
    };
    const next = reconcileTableSelection(config, ['A']);
    expect(next.sourceSelectedTables).toEqual(['A']);
    expect(next.configMap).toEqual({ A: { targetTableName: 'ODS_A' } });
    expect(next.tableProperties).toEqual({
      A: { targetTable: 'ODS_A', partitionRule: 'A_RULE' },
    });
    expect(config.sourceSelectedTables).toEqual(['A', 'B']);
    const reselected = reconcileTableSelection(next, ['A', 'B']);
    expect(reselected.configMap?.B).toBeUndefined();
    expect(reselected.tableProperties?.B).toBeUndefined();
  });
});
