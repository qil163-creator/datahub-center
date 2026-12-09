import type { PageResult } from '@vben/request';

import {
  getDatabaseSimpleList,
  getDatabaseTableList,
  getDatabaseTableMeta as getTableMeta,
} from '#/api/dataforge/database';
import { requestClient } from '#/api/request';

export type Id = number | string;
/** MANUAL 手动执行一次全量，CRON 周期全量，REALTIME 实时同步（CDC）。 */
export type FullSyncExecutionMethod = 'CRON' | 'MANUAL' | 'REALTIME';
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
  viewTable?: boolean;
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
  partitionColumn?: string;
  partitionRanges?: { name: string; lessThan: string }[];
  partitionUnit?: 'day' | 'month' | 'year';
  bucketColumn?: string;
  bucketColumns?: string[];
  bucketCount?: number;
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
  defaultTargetTablePrefix?: string;
  batchSize?: number;
  autoCreateTargetTables?: boolean;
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
  executionMethod?: FullSyncExecutionMethod;
  cron?: string;
  /** 仅实时同步：INITIAL 先同步现有数据再持续同步变更，LATEST 只同步启动之后的变更。 */
  cdcStartupMode?: 'INITIAL' | 'LATEST';
  /** 仅实时同步：来源删除数据时是否同步删除目标数据。 */
  cdcSyncDelete?: boolean;
  errorContinue?: boolean;
  /** 仅错误继续的批任务：每台 Worker 上同时同步的表数上限，不填表示不限制。 */
  maxParallelTables?: number;
  dirtyDataStrategy?: 'CONTINUE' | 'IGNORE' | 'STOP';
  engine?: typeof FULL_SYNC_ENGINE;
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
  repeatable?: boolean;
  /** 是否可以核对结果：结果待核对，或停在提交中超过 10 分钟。 */
  reconcilable?: boolean;
  dsWorkflowCode?: Id;
  dsScheduleId?: Id;
  dsInstanceId?: Id;
  /** 实时同步启动序号，0 表示从未启动。 */
  streamRunNo?: number;
  streamBaseRunNo?: number;
  /** 最近一次启动对应的 SeaTunnel Zeta 作业编号，超出安全整数范围，按字符串返回。 */
  streamJobId?: string;
  /** 实时同步在 PostgreSQL 来源上使用的复制槽和发布名称。 */
  streamSlotName?: string;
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
export interface FullSyncValidation {
  valid: boolean;
  messages: string[];
  /** 不阻止发布的提示，例如平台账号无法确认复制权限。 */
  notices?: string[];
}
export interface FullSyncEngineCapability {
  code: typeof FULL_SYNC_ENGINE;
  available: boolean;
  description: string;
  workerGroups?: string[];
  sourceProducts?: string[];
  targetProducts?: string[];
  autoCreateTargetProducts?: string[];
  periodicTargetProducts?: string[];
  targetsBySource?: Record<string, string[]>;
  /** 部署了 CDC 启动器、可访问 Zeta 服务的 Worker 分组；为空时实时同步无法发布。 */
  realtimeWorkerGroups?: string[];
  /** 实时同步支持的方向：来源产品 → 可选目标产品。 */
  realtimeTargetsBySource?: Record<string, string[]>;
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
/** 整库同步只有一个执行引擎：由 DolphinScheduler 调度 SeaTunnel Zeta。 */
export const FULL_SYNC_ENGINE = 'SEATUNNEL';
export const FULL_SYNC_EXECUTION_MODE = 'DOLPHIN_SEATUNNEL';
export const FULL_SYNC_ENGINE_LABEL = 'SeaTunnel Zeta';
export const fullSyncExecutionMethodLabels: Record<FullSyncExecutionMethod, string> = {
  CRON: 'Cron表单式',
  MANUAL: '手动执行',
  REALTIME: '实时同步（CDC）',
};
export function isRealtimeFullSync(wizard: Wizard) {
  return wizard.config.executionMethod === 'REALTIME';
}
export function hasFullSyncInstanceHistory(wizard: Wizard) {
  return wizard.dsWorkflowCode != null;
}
export function isPublishedFullSync(wizard: Wizard) {
  return wizard.status === 'SUBMITTED' && wizard.config.taskStatus === 1;
}
export function fullSyncPublicationLabel(wizard: Wizard) {
  return {
    DRAFT: '草稿',
    FAILED: '提交失败',
    SUBMITTED: isPublishedFullSync(wizard) ? '已发布' : '已下线',
    SUBMITTING: '处理中',
    UNKNOWN: '结果待核对',
  }[wizard.status];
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
    executionMode: FULL_SYNC_EXECUTION_MODE,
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
export function getWizard(id: Id, options?: { silentError?: boolean }) {
  return requestClient.get<Wizard>(`${base}/${encodeURIComponent(String(id))}`, options);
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
  const url = `${base}/${encodeURIComponent(String(id))}/step`;
  const data = { id, step, config, expectedRevision };
  return step === 4
    ? requestClient.put<Wizard>(url, data, { silentError: true })
    : requestClient.put<Wizard>(url, data);
}
export function deleteWizard(id: Id, expectedRevision: Id) {
  return requestClient.delete<boolean>(
    `${base}/${encodeURIComponent(String(id))}`,
    { params: { expectedRevision } },
  );
}
export function validateWizard(id: Id) {
  return requestClient.post<FullSyncValidation>(
    `${base}/${encodeURIComponent(String(id))}/validate`,
    undefined,
    { silentError: true },
  );
}
export function publishWizard(id: Id, expectedRevision: Id, options?: { silentError?: boolean }) {
  return requestClient.post<Wizard>(
    `${base}/${encodeURIComponent(String(id))}/submit`,
    { expectedRevision, trigger: false },
    options,
  );
}
export function scheduleWizard(id: Id, expectedRevision: Id, enabled: boolean) {
  return requestClient.post<Wizard>(
    `${base}/${encodeURIComponent(String(id))}/schedule`,
    { expectedRevision, enabled },
  );
}
/** 启动或停止实时同步；reset 为 true 时放弃已有断点，按启动方式重新同步。 */
export function streamWizard(id: Id, expectedRevision: Id, enabled: boolean, reset = false) {
  return requestClient.post<Wizard>(
    `${base}/${encodeURIComponent(String(id))}/stream`,
    { expectedRevision, enabled, reset },
  );
}
/** rerun 表示用户已确认：上一次执行没有成功，接受把全部表再追加一遍。 */
export function runWizardOnce(id: Id, expectedRevision: Id, rerun = false) {
  return requestClient.post<Wizard>(
    `${base}/${encodeURIComponent(String(id))}/run`,
    rerun ? { expectedRevision, rerun } : { expectedRevision },
  );
}
export function offlineWizard(id: Id, expectedRevision: Id) {
  return requestClient.post<Wizard>(
    `${base}/${encodeURIComponent(String(id))}/offline`,
    { expectedRevision },
  );
}
export function unpublishWizard(id: Id, expectedRevision: Id) {
  return requestClient.post<Wizard>(
    `${base}/${encodeURIComponent(String(id))}/unpublish`,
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
/** silentError 只用于有本地兜底的场景，例如列表里读不到实例状态时退回显示期望状态。 */
export function getWizardInstance(id: Id, instanceId: Id, requestOptions?: { silentError?: boolean }) {
  const url = `${base}/${encodeURIComponent(String(id))}/instances/${encodeURIComponent(String(instanceId))}`;
  return requestOptions
    ? requestClient.get<FullSyncInstance>(url, requestOptions)
    : requestClient.get<FullSyncInstance>(url);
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
export async function getDatabaseTables(
  id: Id,
  options?: { silentError?: boolean },
): Promise<DatabaseTable[]> {
  const tables = await getDatabaseTableList(id, options);
  return tables.map((item) => ({
    name: item.tableName,
    comment: item.remarks,
    viewTable: item.viewTable,
  }));
}
export function getDatabaseTableMeta(id: Id, tableName: string) {
  return getTableMeta(id, tableName);
}
export function getResponsibleUsers() {
  return requestClient.get<ResponsibleUser[]>('/system/user/simple-list');
}
