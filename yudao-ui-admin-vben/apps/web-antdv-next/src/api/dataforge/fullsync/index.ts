import type { PageResult } from '@vben/request';

import {
  getDatabaseSimpleList,
  getDatabaseTableList,
  getDatabaseTableMeta as getTableMeta,
} from '#/api/dataforge/database';
import { requestClient } from '#/api/request';

export type Id = number | string;
/** DATAX、DBSWITCH 已停用，只出现在升级前发布的原任务中。 */
export type FullSyncManagedEngine = 'DATAX' | 'DBSWITCH' | 'SEATUNNEL';
export interface DatabaseOption {
  id: Id;
  name: string;
  type: string;
  iconPath?: string;
  productId?: string;
  categoryCode?: string;
  databaseName?: string;
}
export interface DatabaseTable {
  name: string;
  comment?: string;
}
export interface ResponsibleUser {
  id: Id;
  nickname: string;
  mobile?: string;
}
export interface NameMapping {
  fromPattern: string;
  toValue: string;
}
export interface ColumnMapping {
  source: string;
  target: string;
  type?: string;
  description?: string;
}
export interface FullSyncAppendColumn {
  name: string;
  type: string;
  description?: string;
  length?: number;
  scale?: number;
  defaultValue?: string;
  value?: string;
}
export interface FullSyncTableProperties {
  sourceComment?: string;
  targetTable?: string;
  targetComment?: string;
  partitionRule?: string;
  bucketRule?: string;
  replicaCount?: number;
  columnMappings?: ColumnMapping[];
  [key: string]: unknown;
}
export interface TableMapping {
  targetTableName?: string;
  targetTableComment?: string;
  regexTableMapper?: NameMapping[];
  regexColumnMapper?: NameMapping[];
  sourcePrimaryKeys?: string[];
  timestampColumn?: string;
  increaseColumnName?: string;
}
export interface FullSyncConfig {
  taskName: string;
  description?: string;
  remark?: string;
  sourceDatabaseId?: Id;
  targetDatabaseId?: Id;
  sourceSelectedTables: string[];
  taskType: number;
  sourceType?: number;
  engineType?: number;
  accessMode?: number;
  includeOrExclude?: number;
  executionMode?: string;
  mapperType?: 'ALL' | 'SINGLE';
  tableNameMapper?: NameMapping[];
  columnNameMapper?: NameMapping[];
  configMap?: Record<string, TableMapping>;
  tableProperties?: Record<string, FullSyncTableProperties>;
  appendColumns?: FullSyncAppendColumn[];
  responsibleUserId?: Id;
  responsibleName?: string;
  responsiblePhone?: string;
  taskStatus?: 0 | 1;
  scheduleEnabled?: boolean;
  executionMethod?: 'CRON' | 'MANUAL';
  cron?: string;
  errorContinue?: boolean;
  dirtyDataStrategy?: 'CONTINUE' | 'IGNORE' | 'STOP';
  engine?: 'FLINK' | 'SPARK' | FullSyncManagedEngine;
  executionStrategy?: string;
  taskPriority?: 'HIGH' | 'HIGHEST' | 'LOW' | 'LOWEST' | 'MEDIUM';
  workerGroup?: string;
  retryTimes?: number;
  retryInterval?: number;
  delayTime?: number;
  driverCores?: number;
  driverMemory?: string;
  executorCount?: number;
  executorMemory?: string;
  executorCores?: number;
  yarnQueue?: string;
  partitionRule?: string;
  bucketRule?: string;
  replicaCount?: number;
  writeMode?: string;
  targetOnlyCreate?: boolean;
  targetSyncExit?: boolean;
  targetDropTable?: boolean;
  targetTruncateData?: boolean;
  [key: string]: unknown;
}
export interface Wizard {
  id: Id;
  revision: Id;
  currentStep: number;
  status: 'DRAFT' | 'FAILED' | 'SUBMITTED' | 'SUBMITTING' | 'UNKNOWN';
  config: FullSyncConfig;
  managed?: boolean;
  nativeDatax?: boolean;
  repeatable?: boolean;
  dataAccessId?: Id;
  dsWorkflowCode?: Id;
  dsScheduleId?: Id;
  dsInstanceId?: Id;
  lastError?: string;
  creator?: string;
  createTime?: number;
  updateTime?: number;
}
export interface FullSyncInstance {
  id: Id;
  name: string;
  status: 'FAILURE' | 'RUNNING' | 'STOP_REQUESTED' | 'STOPPED' | 'SUCCESS' | 'UNKNOWN' | 'WAITING';
  canStop?: boolean;
  workflowVersion?: number;
  startTime?: null | string;
  endTime?: null | string;
}
export interface FullSyncEngineCapability {
  code: FullSyncManagedEngine;
  available: boolean;
  description: string;
  workerGroups?: string[];
  sourceProducts?: string[];
  targetProducts?: string[];
  periodicTargetProducts?: string[];
  targetsBySource?: Record<string, string[]>;
}
export interface WizardPageParams {
  pageNo: number;
  pageSize: number;
  taskName?: string;
  sourceDatabaseId?: Id;
  targetDatabaseId?: Id;
}
const base = '/dataforge/full-sync/wizard';
export const LIST_PATH = '/develop/integrate/full-sync';
/** 整库同步统一由 DolphinScheduler 调度 SeaTunnel Zeta，这是唯一可新建、发布和运行的引擎。 */
export const FULL_SYNC_ENGINE = 'SEATUNNEL' satisfies FullSyncManagedEngine;
export const fullSyncExecutionModes = { DATAX: 'DOLPHIN_DATAX', DBSWITCH: 'DOLPHIN_DBSWITCH', SEATUNNEL: 'DOLPHIN_SEATUNNEL' };
export const fullSyncEngineLabels = { DATAX: 'DataX', DBSWITCH: 'DB Switch', SEATUNNEL: 'SeaTunnel Zeta' };
export function fullSyncEngineForMode(mode?: string): FullSyncManagedEngine | undefined {
  switch (mode) {
    case fullSyncExecutionModes.DATAX: { return 'DATAX'; }
    case fullSyncExecutionModes.DBSWITCH: { return 'DBSWITCH'; }
    case fullSyncExecutionModes.SEATUNNEL: { return 'SEATUNNEL'; }
    default: { return undefined; }
  }
}
export function isManagedExecutionMode(mode?: string) {
  return fullSyncEngineForMode(mode) !== undefined;
}
export function isManagedFullSync(wizard: Wizard) {
  return wizard.managed ?? wizard.nativeDatax ?? false;
}
/** DataX、DB Switch 受管任务已停用：只能停用调度、下线、对账和查看。 */
export function isRetiredFullSyncMode(mode?: string) {
  return mode === fullSyncExecutionModes.DATAX || mode === fullSyncExecutionModes.DBSWITCH;
}
/** 可以发布、运行和开启调度的受管 SeaTunnel 任务。 */
export function isActiveFullSync(wizard: Wizard) {
  return isManagedFullSync(wizard) && wizard.config.executionMode === fullSyncExecutionModes.SEATUNNEL;
}
/** 尚未在 DolphinScheduler 留下工作流、调度或实例的草稿；保存时后端会把它改由 SeaTunnel 执行。 */
export function isConvertibleFullSyncDraft(wizard: Wizard) {
  return ['DRAFT', 'FAILED'].includes(wizard.status) && wizard.dataAccessId == null
    && wizard.dsWorkflowCode == null && wizard.dsScheduleId == null && wizard.dsInstanceId == null;
}
export function fullSyncEngineLabel(wizard: Wizard) {
  const label = fullSyncEngineLabels[fullSyncEngineForMode(wizard.config.executionMode) ?? 'DBSWITCH'];
  if (!isManagedFullSync(wizard)) return `${label}（历史）`;
  return isRetiredFullSyncMode(wizard.config.executionMode) ? `${label}（已停用）` : label;
}
export function hasFullSyncInstanceHistory(wizard: Wizard) {
  return wizard.dsWorkflowCode != null && isManagedExecutionMode(wizard.config.executionMode);
}
export function isPublishedFullSync(wizard: Wizard) {
  return wizard.status === 'SUBMITTED' && wizard.config.taskStatus === 1;
}
export function createDefaultConfig(): FullSyncConfig {
  return {
    taskName: '',
    description: '',
    sourceSelectedTables: [],
    taskType: 2,
    sourceType: 1,
    engineType: 1,
    accessMode: 2,
    includeOrExclude: 1,
    executionMode: fullSyncExecutionModes[FULL_SYNC_ENGINE],
    mapperType: 'SINGLE',
    configMap: {},
    tableProperties: {},
    appendColumns: [],
    taskStatus: 0,
    scheduleEnabled: false,
    executionMethod: 'MANUAL',
    cron: '',
    errorContinue: false,
    dirtyDataStrategy: 'STOP',
    engine: FULL_SYNC_ENGINE,
    executionStrategy: 'SERIAL_WAIT',
    taskPriority: 'MEDIUM',
    workerGroup: 'default',
    retryTimes: 0,
    retryInterval: 1,
    delayTime: 0,
    targetSyncExit: true,
  };
}
export function getWizardPage(params: WizardPageParams) {
  return requestClient.get<PageResult<Wizard>>(`${base}/page`, { params });
}
export function getFullSyncCapabilities() {
  return requestClient.get<FullSyncEngineCapability[]>(`${base}/capabilities`);
}
export function getWizard(id: Id) {
  return requestClient.get<Wizard>(`${base}/${encodeURIComponent(String(id))}`);
}
export function createWizard(config: FullSyncConfig) {
  return requestClient.post<Wizard>(base, { step: 1, config });
}
export function saveWizardStep(
  id: Id,
  step: number,
  config: FullSyncConfig,
  expectedRevision: Id,
) {
  return requestClient.put<Wizard>(
    `${base}/${encodeURIComponent(String(id))}/step`,
    { id, step, config, expectedRevision },
  );
}
export function deleteWizard(id: Id, expectedRevision: Id) {
  return requestClient.delete<boolean>(
    `${base}/${encodeURIComponent(String(id))}`,
    { params: { expectedRevision } },
  );
}
export function validateWizard(id: Id) {
  return requestClient.post<{ messages: string[]; valid: boolean }>(
    `${base}/${encodeURIComponent(String(id))}/validate`,
  );
}
export function publishWizard(id: Id, expectedRevision: Id) {
  return requestClient.post<Wizard>(
    `${base}/${encodeURIComponent(String(id))}/submit`,
    { expectedRevision, trigger: false },
  );
}
export function scheduleWizard(id: Id, expectedRevision: Id, enabled: boolean) {
  return requestClient.post<Wizard>(
    `${base}/${encodeURIComponent(String(id))}/schedule`,
    { expectedRevision, enabled },
  );
}
export function runWizardOnce(id: Id, expectedRevision: Id) {
  return requestClient.post<Wizard>(
    `${base}/${encodeURIComponent(String(id))}/run`,
    { expectedRevision },
  );
}
export function offlineWizard(id: Id, expectedRevision: Id) {
  return requestClient.post<Wizard>(
    `${base}/${encodeURIComponent(String(id))}/offline`,
    { expectedRevision },
  );
}
export function reconcileWizard(id: Id, expectedRevision: Id) {
  return requestClient.post<Wizard>(
    `${base}/${encodeURIComponent(String(id))}/reconcile`,
    { expectedRevision },
  );
}
export function getWizardInstances(id: Id, pageNo: number, pageSize: number) {
  return requestClient.get<PageResult<FullSyncInstance>>(
    `${base}/${encodeURIComponent(String(id))}/instances`,
    { params: { pageNo, pageSize } },
  );
}
export function getWizardInstance(id: Id, instanceId: Id) {
  return requestClient.get<FullSyncInstance>(
    `${base}/${encodeURIComponent(String(id))}/instances/${encodeURIComponent(String(instanceId))}`,
  );
}
export function getWizardInstanceLog(id: Id, instanceId: Id) {
  return requestClient.get<{ available: boolean; message: string }>(
    `${base}/${encodeURIComponent(String(id))}/instances/${encodeURIComponent(String(instanceId))}/log`,
  );
}
export function stopWizardInstance(id: Id, instanceId: Id) {
  return requestClient.post<boolean>(
    `${base}/${encodeURIComponent(String(id))}/instances/${encodeURIComponent(String(instanceId))}/stop`,
  );
}
export async function getDatabaseOptions(): Promise<DatabaseOption[]> {
  const databases = await getDatabaseSimpleList();
  return databases.map((item) => ({
    id: item.id,
    name: item.name || String(item.id),
    iconPath: item.iconPath,
    ...(item.productId ? { productId: item.productId } : {}),
    ...(item.categoryCode ? { categoryCode: item.categoryCode } : {}),
    type:
      item.databaseTypeName ||
      item.productId ||
      String(item.databaseType ?? '未知类型'),
    databaseName: item.databaseSchema,
  }));
}
export async function getDatabaseTables(id: Id): Promise<DatabaseTable[]> {
  const tables = await getDatabaseTableList(id);
  return tables.map((item) => ({
    name: item.tableName,
    comment: item.remarks,
  }));
}
export function getDatabaseTableMeta(id: Id, tableName: string) {
  return getTableMeta(id, tableName);
}
export function getResponsibleUsers() {
  return requestClient.get<ResponsibleUser[]>('/system/user/simple-list');
}
