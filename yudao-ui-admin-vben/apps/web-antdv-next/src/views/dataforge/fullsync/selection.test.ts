import type { FullSyncConfig } from '#/api/dataforge/fullsync';

import { describe, expect, it } from 'vitest';

import { databaseChoices, reconcileTableSelection, targetProductsForSource, workerGroupsForTarget } from './selection';

describe('整库同步连接类型按执行引擎区分读写能力', () => {
  const connections = [
    { id: '90071992547409931', name: '业务系统', type: 'MySQL 8', productId: 'MYSQL', categoryCode: 'RELATIONAL' },
    { id: '2', name: '时序数据', type: 'TDengine', productId: 'TDENGINE', categoryCode: 'TIME_SERIES' },
    { id: '3', name: '分析仓库', type: 'MaxCompute', productId: 'ODPS', categoryCode: 'ANALYTICAL' },
    { id: '4', name: '企业库', type: 'GBase 8c', categoryCode: 'RELATIONAL' },
    { id: '5', name: '缓存', type: 'Redis', categoryCode: 'NOSQL_CACHE' },
    { id: '6', name: '数据仓库', type: 'PostgreSQL', productId: 'POSTGRESQL', categoryCode: 'RELATIONAL' },
  ];

  it('按规范产品编号识别连接，目录中的不支持类型仍可查看', () => {
    expect(databaseChoices(connections, true, ['MYSQL', 'TDENGINE']).map(({ id, disabled }) => [id, disabled])).toEqual([
      ['90071992547409931', false], ['2', false], ['3', true], ['4', true], ['6', true],
    ]);
    expect(databaseChoices(connections, true, ['TDENGINE']).filter((choice) => !choice.disabled).map((choice) => choice.type)).toEqual(['TDengine']);
  });

  it('明确的空能力禁用全部结构化连接，缺少字段才使用历史 PostgreSQL 能力', () => {
    expect(databaseChoices(connections, true, []).every((choice) => choice.disabled)).toBe(true);
    expect(databaseChoices(connections, true).filter((choice) => !choice.disabled).map((choice) => choice.type)).toEqual(['PostgreSQL']);
    expect(databaseChoices(connections, false).map((choice) => choice.type)).toContain('Redis');
  });

  it('已知源库时使用方向配对，不从其他源库的写入能力反推', () => {
    const capability = {
      code: 'DBSWITCH' as const,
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

  it('同步到 Doris 时 DataX 使用专用 Worker 分组，其他目标沿用通用选择', () => {
    const capability = {
      code: 'DATAX' as const,
      available: true,
      description: '',
      workerGroups: ['default'],
      targetWorkerGroups: { DORIS: ['doris-loader'] },
    };
    expect(workerGroupsForTarget('DATAX', 'DORIS', capability)).toEqual(['doris-loader']);
    expect(workerGroupsForTarget('DATAX', 'POSTGRESQL', capability)).toBeUndefined();
    expect(workerGroupsForTarget('DATAX', 'DORIS')).toEqual([]);
    expect(workerGroupsForTarget('DBSWITCH', 'DORIS', { ...capability, code: 'DBSWITCH' })).toEqual(['default']);
  });

  it('受管 SeaTunnel 使用自己的 Worker 分组和连接方向', () => {
    const capability = {
      code: 'SEATUNNEL' as const,
      available: true,
      description: '',
      workerGroups: ['seatunnel-batch'],
      sourceProducts: ['POSTGRESQL'],
      targetProducts: ['POSTGRESQL'],
      periodicTargetProducts: [],
      targetsBySource: { POSTGRESQL: ['POSTGRESQL'] },
    };
    expect(workerGroupsForTarget('SEATUNNEL', 'POSTGRESQL', capability)).toEqual(['seatunnel-batch']);
    expect(targetProductsForSource(capability, 'POSTGRESQL')).toEqual(['POSTGRESQL']);
    expect(targetProductsForSource(capability, 'DORIS')).toEqual([]);
  });
});

describe('整库同步来源表重新选择', () => {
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
