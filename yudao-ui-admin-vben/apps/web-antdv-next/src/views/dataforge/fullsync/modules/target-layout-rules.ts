import type { FullSyncTableProperties } from '#/api/dataforge/fullsync';

export type TargetLayout = Pick<FullSyncTableProperties,
  'bucketColumn' | 'bucketColumns' | 'bucketCount' | 'partitionColumn' | 'partitionRanges' | 'partitionUnit'
>;

const blankPartition: TargetLayout = { partitionColumn: undefined, partitionRanges: undefined, partitionUnit: undefined };
const blankBucket: TargetLayout = { bucketColumn: undefined, bucketColumns: undefined, bucketCount: undefined };
const dateFunctions = { day: 'toYYYYMMDD', month: 'toYYYYMM', year: 'toYear' };
const quote = (name: string) => '`' + name + '`';

export function formatPartitionRule(layout: TargetLayout, product: string) {
  if (!layout.partitionColumn) return '';
  const column = quote(layout.partitionColumn);
  if (product === 'CLICKHOUSE') return `PARTITION BY ${dateFunctions[layout.partitionUnit ?? 'month']}(${column})`;
  if (layout.partitionRanges?.length) {
    const ranges = layout.partitionRanges.map(({ name, lessThan }) =>
      `  PARTITION ${quote(name)} VALUES LESS THAN (${lessThan === 'MAXVALUE' ? lessThan : "'" + lessThan + "'"})`);
    return `PARTITION BY RANGE (${column}) (\n${ranges.join(',\n')}\n)`;
  }
  return product === 'DORIS'
    ? `AUTO PARTITION BY RANGE (date_trunc(${column}, 'month')) ()`
    : `PARTITION BY date_trunc('month', ${column})`;
}

export function formatBucketRule(layout: TargetLayout, product: string) {
  const columns = layout.bucketColumns ?? (layout.bucketColumn ? [layout.bucketColumn] : []);
  if (!columns.length || product === 'CLICKHOUSE') return '';
  return `DISTRIBUTED BY HASH (${columns.map(quote).join(', ')}) BUCKETS ${layout.bucketCount ?? 8}`;
}

// 仅从当前向导支持的子句读取元数据和常量；输入文本不会进入执行计划。
class RuleReader {
  private index = 0;
  private readonly tokens: string[];

  constructor(sql: string, private readonly available: readonly string[]) {
    if (sql.length > 32_768) throw new Error('规则最多 32768 个字符');
    const token = /\s+|`[A-Za-z_]\w{0,62}`|[A-Za-z_]\w*|'[^']*'|"[^"]*"|[0-9]+|[(),]/gy;
    this.tokens = [];
    while (token.lastIndex < sql.length) {
      const next = token.exec(sql);
      if (!next) throw new Error('规则中含有无法识别的内容');
      if (next[0].trim()) this.tokens.push(next[0]);
    }
  }

  column() {
    const name = this.name();
    if (!this.available.includes(name)) throw new Error(`所选来源表没有共同可用的字段 ${name}`);
    return name;
  }

  end() {
    if (this.index !== this.tokens.length) throw new Error('规则末尾含有额外内容');
  }

  expect(...values: string[]) {
    for (const value of values) {
      if (!this.take(value)) throw new Error(`此处需要 ${value}`);
    }
  }

  name() {
    const value = this.word().replace(/^`|`$/g, '');
    if (!/^[A-Za-z_]\w{0,62}$/.test(value)) throw new Error('名称须为 63 个字符以内的英文标识符');
    return value;
  }

  take(value: string) {
    if (this.tokens[this.index]?.toUpperCase() !== value.toUpperCase()) return false;
    this.index++;
    return true;
  }

  word() {
    const current = this.tokens[this.index++];
    if (!current) throw new Error('规则不完整');
    return current;
  }
}

function parseRanges(reader: RuleReader) {
  reader.expect('(');
  const partitionRanges: NonNullable<TargetLayout['partitionRanges']> = [];
  const names = new Set<string>();
  let previous = '';
  do {
    reader.expect('PARTITION');
    const name = reader.name();
    if (names.has(name.toLowerCase())) throw new Error('分区名不能重复');
    names.add(name.toLowerCase());
    reader.expect('VALUES', 'LESS', 'THAN');
    const grouped = reader.take('(');
    let lessThan = 'MAXVALUE';
    if (!reader.take('MAXVALUE')) {
      const literal = reader.word();
      const date = /^(['"])(\d{4}-\d{2}-\d{2})\1$/.exec(literal)?.[2];
      if (!grouped || !date || date.startsWith('0000') || Number.isNaN(Date.parse(date))
          || new Date(date).toISOString().slice(0, 10) !== date) throw new Error('分区上界须为有效日期或 MAXVALUE');
      lessThan = date;
    }
    if (grouped) reader.expect(')');
    if (previous === 'MAXVALUE' || previous >= lessThan) throw new Error('分区上界须递增，MAXVALUE 只能置于最后');
    previous = lessThan;
    partitionRanges.push({ name, lessThan });
    if (partitionRanges.length > 256) throw new Error('最多可指定 256 个分区');
  } while (reader.take(','));
  reader.expect(')');
  return partitionRanges;
}

function partitionRule(reader: RuleReader, product: string): TargetLayout {
  if (product === 'DORIS' && reader.take('AUTO')) {
    reader.expect('PARTITION', 'BY', 'RANGE', '(', 'DATE_TRUNC', '(');
    const partitionColumn = reader.column();
    reader.expect(',', "'month'", ')', ')', '(', ')');
    return { ...blankPartition, partitionColumn };
  }
  reader.expect('PARTITION', 'BY');
  if (product === 'CLICKHOUSE') {
    const match = Object.entries(dateFunctions).find(([, fn]) => reader.take(fn));
    if (!match) throw new Error('ClickHouse 支持 toYYYYMMDD、toYYYYMM 和 toYear 日期分区');
    reader.expect('(');
    const partitionColumn = reader.column();
    reader.expect(')');
    return { ...blankPartition, partitionColumn, partitionUnit: match[0] as TargetLayout['partitionUnit'] };
  }
  if (product === 'STARROCKS' && reader.take('DATE_TRUNC')) {
    reader.expect('(', "'month'", ',');
    const partitionColumn = reader.column();
    reader.expect(')');
    return { ...blankPartition, partitionColumn };
  }
  reader.expect('RANGE', '(');
  const partitionColumn = reader.column();
  reader.expect(')');
  return { ...blankPartition, partitionColumn, partitionRanges: parseRanges(reader) };
}

function bucketRule(reader: RuleReader, product: string): TargetLayout {
  if (product === 'CLICKHOUSE') throw new Error('MergeTree 目标表不支持 HASH 分桶');
  reader.expect('DISTRIBUTED', 'BY');
  if (reader.take('RANDOM')) {
    if (product === 'DORIS' && reader.take('BUCKETS')) reader.expect('AUTO');
    return { ...blankBucket };
  }
  reader.expect('HASH', '(');
  const columns = [reader.column()];
  while (reader.take(',')) columns.push(reader.column());
  if (new Set(columns).size !== columns.length) throw new Error('分桶列不能重复');
  reader.expect(')', 'BUCKETS');
  const count = reader.word();
  if (!/^[1-9]\d{0,3}$/.test(count) || Number(count) > 1024) throw new Error('桶数须为 1 到 1024 之间的整数');
  return { ...blankBucket, ...(columns.length === 1 ? { bucketColumn: columns[0] } : { bucketColumns: columns }), bucketCount: Number(count) };
}

export function parseTargetLayout(
  sql: string, kind: 'bucket' | 'partition', product: string, columns: readonly string[],
): TargetLayout {
  if (!sql.trim()) return { ...(kind === 'partition' ? blankPartition : blankBucket) };
  if (!['CLICKHOUSE', 'DORIS', 'STARROCKS'].includes(product)) throw new Error('目标数据库不支持此规则');
  const reader = new RuleReader(sql, columns);
  const layout = kind === 'partition' ? partitionRule(reader, product) : bucketRule(reader, product);
  reader.end();
  return layout;
}
