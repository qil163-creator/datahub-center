import type {
  DatabaseOption,
  DatabaseTable,
  FullSyncConfig,
  FullSyncEngineCapability,
  FullSyncExecutionMethod,
} from '#/api/dataforge/fullsync';

const structuredCategories = new Set(['ANALYTICAL', 'RELATIONAL', 'TIME_SERIES']);

export function tableCheckboxState(visible: readonly DatabaseTable[], checked: readonly string[]) {
  const names = new Set(checked);
  const count = visible.filter((table) => names.has(table.name)).length;
  return {
    checked: count > 0 && count === visible.length,
    indeterminate: count > 0 && count < visible.length,
    disabled: visible.length === 0,
  };
}

export function toggleVisibleTables(visible: readonly DatabaseTable[], checked: readonly string[], select: boolean) {
  const names = new Set(visible.map((table) => table.name));
  return select ? [...new Set([...checked, ...names])] : checked.filter((name) => !names.has(name));
}

export function isStructuredCategory(category?: string) {
  return structuredCategories.has(category ?? '');
}

export function targetProductsForSource(capability?: FullSyncEngineCapability, sourceProduct?: string) {
  return sourceProduct && capability?.targetsBySource
    ? capability.targetsBySource[sourceProduct] ?? []
    : capability?.targetProducts;
}

/** 手动和周期任务可用的 Worker 分组：管理员部署过 SeaTunnel 运行程序并登记了数据连接。 */
export function batchWorkerGroups(capability?: FullSyncEngineCapability) {
  return capability?.workerGroups ?? [];
}

/** 实时同步可用的 Worker 分组：还需部署 CDC 启动器并能访问 SeaTunnel Zeta 服务。 */
export function realtimeWorkerGroups(capability?: FullSyncEngineCapability) {
  return capability?.realtimeWorkerGroups ?? [];
}

/** 所选执行方式可用的 Worker 分组。 */
export function workerGroupsFor(capability: FullSyncEngineCapability | undefined, method?: string) {
  return method === 'REALTIME' ? realtimeWorkerGroups(capability) : batchWorkerGroups(capability);
}

/**
 * 当前选择不能使用实时同步的原因，可以使用时返回空字符串。
 * 来源或目标尚未选定时只看有没有可用的 Worker 分组。
 */
export function realtimeUnavailableReason(
  capability?: FullSyncEngineCapability,
  source?: Pick<DatabaseOption, 'productId' | 'type'>,
  target?: Pick<DatabaseOption, 'productId' | 'type'>,
) {
  if (realtimeWorkerGroups(capability).length === 0) return '当前没有可运行实时同步的 Worker 分组';
  if (!source || !target) return '';
  return capability?.realtimeTargetsBySource?.[source.productId ?? '']?.includes(target.productId ?? '')
    ? ''
    : `实时同步暂不支持从 ${source.type} 同步到 ${target.type}`;
}

const taskTypes = { REALTIME: 1, MANUAL: 2, CRON: 3 } as const;

/**
 * 切换执行方式，并调整只对部分方式有意义的配置，结果与后端保存时的归一化一致：
 * 手动任务不重试；实时同步只有一个常驻实例，不延迟、重复触发直接抛弃；Cron 和实时选项只随各自的方式保留。
 * groups 是新方式可用的 Worker 分组，原分组不在其中时改用第一个。
 */
export function switchExecutionMethod(
  config: FullSyncConfig,
  method: FullSyncExecutionMethod,
  groups: readonly string[],
): FullSyncConfig {
  const realtime = method === 'REALTIME';
  const strategy = config.executionMethod === 'REALTIME' ? 'SERIAL_WAIT' : config.executionStrategy;
  return {
    ...config,
    executionMethod: method,
    taskType: taskTypes[method],
    scheduleEnabled: false,
    cron: method === 'CRON' ? config.cron : '',
    retryTimes: method === 'MANUAL' ? 0 : config.retryTimes,
    delayTime: realtime ? 0 : config.delayTime,
    executionStrategy: realtime ? 'SERIAL_DISCARD' : strategy,
    cdcStartupMode: realtime ? config.cdcStartupMode ?? 'INITIAL' : undefined,
    cdcSyncDelete: realtime ? config.cdcSyncDelete ?? true : undefined,
    workerGroup: groups.length > 0 && !groups.includes(config.workerGroup ?? '') ? groups[0] : config.workerGroup,
  };
}

/** 结构化连接都列出，SeaTunnel 不支持的产品置灰；非结构化连接不出现。 */
export function databaseChoices(databases: readonly DatabaseOption[], products: readonly string[] = []) {
  const supported = new Set(products);
  return databases.flatMap((database) => {
    const disabled = !supported.has(database.productId ?? '');
    if (disabled && !isStructuredCategory(database.categoryCode)) return [];
    return [{ ...database, disabled }];
  });
}

/** 来源表移除时同时清理映射，避免已不可见的配置阻断后续保存。 */
export function reconcileTableSelection(
  config: FullSyncConfig,
  selectedTables: string[],
): FullSyncConfig {
  const selected = new Set(selectedTables);
  return {
    ...config,
    sourceSelectedTables: [...selected],
    configMap: Object.fromEntries(
      Object.entries(config.configMap ?? {}).filter(([name]) =>
        selected.has(name),
      ),
    ),
    tableProperties: Object.fromEntries(
      Object.entries(config.tableProperties ?? {}).filter(([name]) =>
        selected.has(name),
      ),
    ),
  };
}
