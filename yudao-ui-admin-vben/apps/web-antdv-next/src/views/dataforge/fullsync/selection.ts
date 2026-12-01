import type { DatabaseOption, FullSyncConfig, FullSyncEngineCapability, FullSyncManagedEngine } from '#/api/dataforge/fullsync';

const structuredCategories = new Set(['ANALYTICAL', 'RELATIONAL', 'TIME_SERIES']);
export const legacyFullSyncProducts = ['POSTGRESQL'];

export function isStructuredCategory(category?: string) {
  return structuredCategories.has(category ?? '');
}

export function targetProductsForSource(capability?: FullSyncEngineCapability, sourceProduct?: string) {
  return sourceProduct && capability?.targetsBySource
    ? capability.targetsBySource[sourceProduct] ?? []
    : capability?.targetProducts;
}

export function workerGroupsForTarget(
  engine: FullSyncManagedEngine,
  targetProduct?: string,
  capability?: FullSyncEngineCapability,
) {
  if (engine !== 'DATAX') return capability?.workerGroups ?? [];
  if (!targetProduct) return undefined;
  return capability?.targetWorkerGroups?.[targetProduct] ?? (targetProduct === 'DORIS' ? [] : undefined);
}

export function databaseChoices(
  databases: readonly DatabaseOption[],
  managed: boolean,
  products: readonly string[] = legacyFullSyncProducts,
) {
  const supported = new Set(products);
  return databases.flatMap((database) => {
    const disabled = managed && !supported.has(database.productId ?? '');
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
