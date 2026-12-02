// ==================== 表类型专属配置枚举（与后端 ModelTypeConfigValidator 一致） ====================

export const TYPE_CONFIG_INGEST_MODE_OPTIONS = [
  { label: '当前状态', value: 'CURRENT_STATE' },
  { label: '周期全量快照', value: 'PERIODIC_SNAPSHOT' },
  { label: '增量事件日志', value: 'CDC_EVENT' },
];

export const TYPE_CONFIG_DELETE_STRATEGY_OPTIONS = [
  { label: '物理删除', value: 'PHYSICAL' },
  { label: '逻辑删除标识', value: 'LOGICAL_FLAG' },
  { label: '保留删除事件', value: 'KEEP_EVENT' },
];

export const TYPE_CONFIG_HISTORY_STRATEGY_OPTIONS = [
  { label: '固定值', value: 'FIXED' },
  { label: '覆盖最新值', value: 'OVERWRITE' },
  { label: '保留历史版本', value: 'SCD2' },
];

export const TYPE_CONFIG_UNKNOWN_VALUE_OPTIONS = [
  { label: '预置未知维度行', value: 'UNKNOWN_ROW' },
  { label: '保留空值', value: 'NULL' },
  { label: '拒绝入库', value: 'REJECT' },
];

export const TYPE_CONFIG_ORGANIZATION_MODE_OPTIONS = [
  { label: '事务 / 事件明细', value: 'TRANSACTION' },
  { label: '周期快照', value: 'PERIODIC_SNAPSHOT' },
  { label: '累积快照', value: 'ACCUMULATING_SNAPSHOT' },
];

export const TYPE_CONFIG_LATE_ARRIVAL_OPTIONS = [
  { label: '覆盖', value: 'OVERWRITE' },
  { label: '追加更正记录', value: 'APPEND_CORRECTION' },
  { label: '忽略', value: 'IGNORE' },
];

export const TYPE_CONFIG_TIME_GRANULARITY_OPTIONS = [
  { label: '自然日', value: 'DAY' },
  { label: '自然周', value: 'WEEK' },
  { label: '自然月', value: 'MONTH' },
  { label: '季度', value: 'QUARTER' },
  { label: '年', value: 'YEAR' },
  { label: '滚动窗口', value: 'ROLLING_WINDOW' },
  { label: '无时间维度', value: 'NONE' },
];

export const TYPE_CONFIG_WRITE_MODE_OPTIONS = [
  { label: '覆盖指定范围', value: 'OVERWRITE_RANGE' },
  { label: '按键更新', value: 'UPSERT_BY_KEY' },
  { label: '事件增量累加', value: 'APPEND_INCREMENT' },
];

export const TYPE_CONFIG_STALE_GROUP_OPTIONS = [
  { label: '删除已消失分组', value: 'DELETE' },
  { label: '保留', value: 'KEEP' },
  { label: '标记失效', value: 'MARK' },
];
