import { describe, expect, it } from 'vitest';

import { formatBucketRule, formatPartitionRule, parseTargetLayout } from './target-layout-rules';

const columns = ['id', 'created_at', 'owner'];
const range = "PARTITION BY RANGE (`created_at`) (PARTITION p202501 VALUES LESS THAN ('2025-01-01'), PARTITION pmax VALUES LESS THAN (MAXVALUE))";

describe('目标表布局 SQL 编辑', () => {
  it.each(['DORIS', 'STARROCKS'])('%s 范围分区和多列分桶可往返编辑', (product) => {
    const partition = parseTargetLayout(range, 'partition', product, columns);
    expect(partition.partitionRanges).toEqual([
      { name: 'p202501', lessThan: '2025-01-01' }, { name: 'pmax', lessThan: 'MAXVALUE' },
    ]);
    expect(parseTargetLayout(formatPartitionRule(partition, product), 'partition', product, columns)).toEqual(partition);
    const hash = parseTargetLayout('distributed by hash (`id`, owner) buckets 3', 'bucket', product, columns);
    expect(hash).toEqual({ bucketColumn: undefined, bucketColumns: ['id', 'owner'], bucketCount: 3 });
    expect(parseTargetLayout(formatBucketRule(hash, product), 'bucket', product, columns)).toEqual(hash);
  });

  it.each(['DORIS', 'STARROCKS', 'CLICKHOUSE'])('%s 已有按月配置、单桶配置及清空旧属性', (product) => {
    const sql = formatPartitionRule({ partitionColumn: 'created_at' }, product);
    expect(parseTargetLayout(sql, 'partition', product, columns).partitionColumn).toBe('created_at');
    expect(parseTargetLayout('', 'partition', product, columns)).toEqual({
      partitionColumn: undefined, partitionRanges: undefined, partitionUnit: undefined,
    });
    if (product !== 'CLICKHOUSE') {
      const single = { bucketColumn: 'id', bucketCount: 8 };
      expect(parseTargetLayout(formatBucketRule(single, product), 'bucket', product, columns)).toMatchObject(single);
      expect(parseTargetLayout('DISTRIBUTED BY RANDOM', 'bucket', product, columns)).toEqual({
        bucketColumn: undefined, bucketColumns: undefined, bucketCount: undefined,
      });
    }
  });

  it('ClickHouse 仅接受真实 MergeTree 日期函数', () => {
    for (const unit of ['day', 'month', 'year'] as const) {
      const sql = formatPartitionRule({ partitionColumn: 'created_at', partitionUnit: unit }, 'CLICKHOUSE');
      expect(parseTargetLayout(sql, 'partition', 'CLICKHOUSE', columns).partitionUnit).toBe(unit);
    }
    expect(() => parseTargetLayout(range, 'partition', 'CLICKHOUSE', columns)).toThrow();
    expect(() => parseTargetLayout('DISTRIBUTED BY HASH(id) BUCKETS 8', 'bucket', 'CLICKHOUSE', columns)).toThrow();
  });

  it.each([
    range.replace('2025-01-01', '2025-02-29'),
    range.replace("'2025-01-01'", 'MAXVALUE'),
    range.replace('pmax', 'P202501'),
    range.replace('created_at', 'missing'),
    range.replace('MAXVALUE', "'2024-01-01'"),
    range.replace('2025-01-01', '0000-01-01'),
    range + ';', range + ' ENGINE=OLAP',
  ])('拒绝无效范围、不可用字段及附加内容 %s', (sql) => {
    expect(() => parseTargetLayout(sql, 'partition', 'DORIS', columns)).toThrow();
  });

  it.each(['id,id', 'id,UNKNOWN', 'id,(owner)'])('拒绝不合法的哈希键 %s', (expression) => {
    expect(() => parseTargetLayout('DISTRIBUTED BY HASH(' + expression + ') BUCKETS 2', 'bucket', 'DORIS', columns)).toThrow();
  });
});
