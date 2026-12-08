<script setup lang="ts">
import type { FoundationDatabaseTypeApi } from '#/api/dataforge/databasetype';
import type {
  DatabaseOption,
  DatabaseTable,
  FullSyncConfig,
  FullSyncEngineCapability,
  ResponsibleUser,
  Wizard,
} from '#/api/dataforge/fullsync';

import {
  computed,
  nextTick,
  onActivated,
  onDeactivated,
  ref,
  watch,
} from 'vue';
import { useRoute, useRouter } from 'vue-router';

import { useAccess } from '@vben/access';
import { Page } from '@vben/common-ui';
import { useAccessStore } from '@vben/stores';

import {
  Alert,
  Button,
  Checkbox,
  ConfigProvider,
  Input,
  message,
  Modal,
  Select,
  Spin,
  TextArea,
  theme,
} from 'antdv-next';

import { getDatabaseTypeSimpleList } from '#/api/dataforge/databasetype';
import {
  createDefaultConfig,
  createWizard,
  FULL_SYNC_ENGINE,
  FULL_SYNC_ENGINE_LABEL,
  getDatabaseOptions,
  getDatabaseTables,
  getFullSyncCapabilities,
  getResponsibleUsers,
  getWizard,
  LIST_PATH,
  publishWizard,
  saveWizardStep,
  validateWizard,
} from '#/api/dataforge/fullsync';
import { getCronPreview } from '#/components/cron-tab/cron-preview';
import { useObjectRequest } from '#/hooks/use-object-request';

import { validateAppendColumns } from './modules/append-columns';
import MappingStep from './modules/mapping-step.vue';
import PropertiesStep from './modules/properties-step.vue';
import ReferenceIcon from './modules/reference-icon.vue';
import {
  batchWorkerGroups,
  databaseChoices,
  isStructuredCategory,
  realtimeUnavailableReason,
  realtimeWorkerGroups,
  reconcileTableSelection,
  tableCheckboxState,
  targetProductsForSource,
  toggleVisibleTables,
  workerGroupsFor,
} from './selection';

import './wizard.css';

defineOptions({ name: 'DataforgeFullSyncWizard' });
const referenceTheme = {
  algorithm: theme.defaultAlgorithm,
  inherit: false,
  components: {
    Table: {
      rowHoverBg: '#f5f7ff',
      rowSelectedBg: '#eef3ff',
      rowSelectedHoverBg: '#e3ebff',
    },
  },
  token: {
    colorPrimary: '#2663ff',
    colorText: '#333333',
    colorTextSecondary: '#909399',
    colorTextDisabled: '#a8abb2',
    colorTextPlaceholder: '#a8abb2',
    colorBgContainer: '#ffffff',
    colorBgElevated: '#ffffff',
    colorBgContainerDisabled: '#f5f7fa',
    colorBorder: '#dcdfe6',
    borderRadius: 2,
    controlHeight: 32,
  },
};
const route = useRoute();
const router = useRouter();
const access = useAccessStore();
const active = ref(true);
onActivated(() => {
  active.value = true;
});
onDeactivated(() => {
  active.value = false;
});
const { hasAccessByCodes } = useAccess();
const routeId = computed(() =>
  typeof route.params.id === 'string' && /^\d+$/.test(route.params.id)
    ? route.params.id
    : undefined,
);
const editing = computed(() => !!routeId.value);
const allowed = computed(() =>
  hasAccessByCodes([
    editing.value ? 'dataforge:full-sync:update' : 'dataforge:full-sync:create',
  ]),
);
const sessionScope = computed(() =>
  JSON.stringify([access.accessToken, access.refreshToken, access.accessCodes]),
);
const scope = computed(() =>
  JSON.stringify([
    route.name,
    route.params.id,
    sessionScope.value,
    active.value,
  ]),
);
let preservedRouteId = '';
let preservedSession = '';
const config = ref<FullSyncConfig>(createDefaultConfig());
const loader = useObjectRequest(() => scope.value);
const tableLoader = useObjectRequest(
  () => `${scope.value}/${config.value.sourceDatabaseId ?? ''}`,
);
const saver = useObjectRequest(() => scope.value);
const existing = ref<Wizard>();
const databases = ref<DatabaseOption[]>([]);
const connectorTypes = ref<FoundationDatabaseTypeApi.DatabaseType[]>([]);
const capabilities = ref<FullSyncEngineCapability[]>([]);
const users = ref<ResponsibleUser[]>([]);
const tables = ref<DatabaseTable[]>([]);
const step = ref(0);
const loading = ref(false);
const tableLoading = ref(false);
const tableError = ref('');
const saving = ref(false);
const failed = ref(false);
const error = ref('');
const taskError = ref<{ title: string; reasons: string[] }>();
const optionError = ref('');
const sourceType = ref<string>();
const targetType = ref<string>();
const leftSearch = ref('');
const rightSearch = ref('');
const sourceChecked = ref<string[]>([]);
const targetChecked = ref<string[]>([]);
const scrollArea = ref<HTMLElement>();
const mappingStep = ref<InstanceType<typeof MappingStep>>();
const mappingUnavailable = computed(() => step.value === 2 && !mappingStep.value?.targetsReady);
const steps = ['配置基础信息', '选择来源表', '配置多表映射', '配置任务属性'];
const canRelease = computed(() => hasAccessByCodes(['dataforge:full-sync:release']));
const engineCapability = computed(() => capabilities.value.find((item) => item.code === FULL_SYNC_ENGINE));
const sourceProducts = computed(() => engineCapability.value?.sourceProducts);
const sourceDatabases = computed(() => databaseChoices(databases.value, sourceProducts.value));
const selectedSource = computed(() => sourceDatabases.value.find((database) =>
  !database.disabled && String(database.id) === String(config.value.sourceDatabaseId),
));
const sourceProduct = computed(() => selectedSource.value?.productId);
const targetProducts = computed(() => targetProductsForSource(engineCapability.value, sourceProduct.value));
const targetDatabases = computed(() => databaseChoices(databases.value, targetProducts.value));
const selectedTarget = computed(() => targetDatabases.value.find((database) =>
  String(database.id) === String(config.value.targetDatabaseId),
));
// 实时同步使用单独登记的 Worker 分组，可选范围随执行方式变化。
const workerGroups = computed(() => workerGroupsFor(engineCapability.value, config.value.executionMethod));
function typeOptions(
  items: ReturnType<typeof databaseChoices>,
  unsupported: string,
  products: readonly string[] = [],
) {
  const types = new Map<string, string>();
  for (const item of items) {
    if (!types.has(item.type) || !item.disabled) {
      types.set(item.type, item.disabled ? unsupported : '');
    }
  }
  const supported = new Set(products);
  for (const type of connectorTypes.value) {
    if (isStructuredCategory(type.categoryCode) && !types.has(type.typeName)) {
      types.set(type.typeName, supported.has(type.productId ?? '') ? '暂无已启用连接' : unsupported);
    }
  }
  return [...types].map(([type, reason]) => ({
    value: type,
    label: reason ? `${type}（${reason}）` : type,
    disabled: !!reason,
  }));
}
const sourceTypes = computed(() => typeOptions(sourceDatabases.value, 'SeaTunnel 暂不支持作为源库', sourceProducts.value));
const targetTypes = computed(() => typeOptions(
  targetDatabases.value,
  sourceProduct.value && engineCapability.value?.targetsBySource
    ? 'SeaTunnel 暂不支持与所选源库组合'
    : 'SeaTunnel 暂不支持作为目标库',
  targetProducts.value,
));
function connectionOptions(items: ReturnType<typeof databaseChoices>, type?: string) {
  return items.filter((item) => item.type === type).map((item) => ({
    value: String(item.id),
    label: item.disabled ? `${item.name}（SeaTunnel 暂不支持）` : item.name,
    disabled: item.disabled,
  }));
}
const sourceOptions = computed(() => connectionOptions(sourceDatabases.value, sourceType.value));
const targetOptions = computed(() => connectionOptions(targetDatabases.value, targetType.value));
const periodicUnavailable = computed(() => {
  if (config.value.autoCreateTargetTables) return '自动建表仅支持手动执行。';
  const supported = engineCapability.value?.periodicTargetProducts;
  const selected = selectedTarget.value;
  return supported && selected && !supported.includes(selected.productId ?? '')
    ? `${FULL_SYNC_ENGINE_LABEL} 同步到 ${selected.type} 时仅支持手动执行。`
    : '';
});
const realtimeUnavailable = computed(() =>
  config.value.autoCreateTargetTables ? '自动建表仅支持手动执行'
    : realtimeUnavailableReason(engineCapability.value, selectedSource.value, selectedTarget.value));
const userOptions = computed(() => {
  const options = users.value.map((user) => ({
    value: String(user.id),
    label: user.nickname,
  }));
  if (
    config.value.responsibleUserId !== undefined &&
    !options.some(
      (item) => item.value === String(config.value.responsibleUserId),
    )
  )
    options.push({
      value: String(config.value.responsibleUserId),
      label:
        config.value.responsibleName || String(config.value.responsibleUserId),
    });
  return options;
});
const selectedTables = computed(() =>
  config.value.sourceSelectedTables.map(
    (name) =>
      tables.value.find((table) => table.name === name) || {
        name,
        comment: config.value.tableProperties?.[name]?.sourceComment,
      },
  ),
);
const availableTables = computed(() =>
  tables.value.filter(
    (table) => !config.value.sourceSelectedTables.includes(table.name),
  ),
);
const filteredAvailable = computed(() =>
  availableTables.value.filter((table) =>
    tableLabel(table).toLowerCase().includes(leftSearch.value.toLowerCase()),
  ),
);
const filteredSelected = computed(() =>
  selectedTables.value.filter((table) =>
    tableLabel(table).toLowerCase().includes(rightSearch.value.toLowerCase()),
  ),
);
const sourceHeader = computed(() => tableCheckboxState(filteredAvailable.value, sourceChecked.value));
const targetHeader = computed(() => tableCheckboxState(filteredSelected.value, targetChecked.value));
const busy = computed(() => loading.value || saving.value);
const writable = computed(() => allowed.value && !failed.value && !busy.value &&
  (!existing.value || ['DRAFT', 'FAILED'].includes(existing.value.status)));
function databaseIcon(type?: string) {
  if (/mysql/i.test(type || '')) return 'type-mysql';
  if (/postgres/i.test(type || '')) return 'type-postgresql';
  if (/doris/i.test(type || '')) return 'type-doris';
  return '';
}
function tableLabel(table: DatabaseTable) {
  return table.comment ? `${table.name} / ${table.comment}` : table.name;
}
function replaceConfig(value: FullSyncConfig) {
  config.value = value;
  if (step.value === 2) error.value = '';
}
function selectDedicatedWorkerGroup() {
  const allowedGroups = workerGroups.value;
  if (allowedGroups.length > 0 && !allowedGroups.includes(config.value.workerGroup ?? '')) {
    config.value.workerGroup = allowedGroups[0];
  }
}
function reconcileTargetChoice() {
  if (!targetTypes.value.some((item) => item.value === targetType.value && !item.disabled)) {
    targetType.value = undefined;
  }
  if (!targetOptions.value.some((item) => item.value === String(config.value.targetDatabaseId) && !item.disabled)) {
    clearTarget();
  }
}
function setSourceType(type: unknown) {
  if (typeof type !== 'string' || !sourceTypes.value.some((item) => item.value === type && !item.disabled)) return;
  sourceType.value = type;
  clearSource();
}
function resetSourceTables() {
  config.value = reconcileTableSelection(config.value, []);
  sourceChecked.value = [];
  targetChecked.value = [];
  tables.value = [];
  tableLoading.value = false;
  tableError.value = '';
}
function clearSource() {
  config.value.sourceDatabaseId = undefined;
  resetSourceTables();
}
function clearTableMappings() {
  config.value.defaultTargetTablePrefix = undefined;
  config.value.autoCreateTargetTables = false;
  config.value.appendColumns = [];
  config.value.configMap = {};
  config.value.tableProperties = {};
}
function clearTarget() {
  config.value.targetDatabaseId = undefined;
  clearTableMappings();
}
function setTargetType(type: unknown) {
  if (typeof type !== 'string' || !targetTypes.value.some((item) => item.value === type && !item.disabled)) return;
  targetType.value = type;
  clearTarget();
}
function setTargetDatabase(id: unknown) {
  if (typeof id !== 'string' || !targetOptions.value.some((item) => item.value === id && !item.disabled)) return;
  if (String(config.value.targetDatabaseId) === id) return;
  config.value.targetDatabaseId = id;
  clearTableMappings();
  selectDedicatedWorkerGroup();
}
function setResponsible(id: unknown) {
  if (typeof id !== 'string' && typeof id !== 'number') return;
  const user = users.value.find((item) => String(item.id) === String(id));
  config.value.responsibleUserId = id;
  config.value.responsibleName = user?.nickname;
  config.value.responsiblePhone = user?.mobile || '';
}
function sourceChanged(id: unknown) {
  if (typeof id !== 'string' || !sourceOptions.value.some((item) => item.value === id && !item.disabled)) return;
  if (String(config.value.sourceDatabaseId) === id) return;
  config.value.sourceDatabaseId = id;
  resetSourceTables();
  reconcileTargetChoice();
}
async function loadTables() {
  const id = config.value.sourceDatabaseId;
  if (id === undefined) return;
  const current = tableLoader.begin();
  tableLoading.value = true;
  tableError.value = '';
  try {
    const result = await getDatabaseTables(id);
    if (current()) tables.value = result;
  } catch {
    if (current()) tableError.value = '来源表加载失败，请重试';
  } finally {
    if (current()) tableLoading.value = false;
  }
}
async function load() {
  const current = loader.begin();
  loading.value = true;
  failed.value = false;
  error.value = '';
  taskError.value = undefined;
  optionError.value = '';
  tableError.value = '';
  sourceChecked.value = [];
  targetChecked.value = [];
  leftSearch.value = '';
  rightSearch.value = '';
  step.value = 0;
  existing.value = undefined;
  config.value = createDefaultConfig();
  tables.value = [];
  databases.value = [];
  connectorTypes.value = [];
  capabilities.value = [];
  users.value = [];
  sourceType.value = undefined;
  targetType.value = undefined;
  if (route.params.id && !routeId.value) {
    failed.value = true;
    error.value = '任务编号无效';
    loading.value = false;
    return;
  }
  if (!allowed.value) {
    loading.value = false;
    return;
  }
  try {
    const [databaseResult, userResult, detail, engineResult, connectorResult] = await Promise.allSettled([
      getDatabaseOptions(),
      getResponsibleUsers(),
      routeId.value ? getWizard(routeId.value) : Promise.resolve(undefined),
      getFullSyncCapabilities(),
      getDatabaseTypeSimpleList(undefined, { silentError: true }),
    ]);
    if (!current()) return;
    if (databaseResult.status === 'fulfilled')
      databases.value = databaseResult.value;
    if (connectorResult.status === 'fulfilled') connectorTypes.value = connectorResult.value;
    if (userResult.status === 'fulfilled') users.value = userResult.value;
    if (engineResult.status === 'fulfilled') {
      capabilities.value = engineResult.value;
      if (!routeId.value) selectDedicatedWorkerGroup();
    }
    // 可选连接、Worker 分组和执行方式都取决于引擎能力，读取失败时不能继续配置。
    if (
      databaseResult.status === 'rejected' ||
      userResult.status === 'rejected' ||
      engineResult.status === 'rejected'
    )
      optionError.value = '部分选项加载失败，请重试后继续配置。';
    if (detail.status === 'rejected') {
      failed.value = true;
      return;
    }
    if (detail.value) {
      existing.value = detail.value;
      config.value = detail.value.config;
      sourceType.value = databases.value.find(
        (item) => String(item.id) === String(config.value.sourceDatabaseId),
      )?.type;
      targetType.value = databases.value.find(
        (item) => String(item.id) === String(config.value.targetDatabaseId),
      )?.type;
      const requestedStep = String(route.query.step || detail.value.currentStep || '1');
      if (/^[1-4]$/.test(requestedStep)) step.value = Number(requestedStep) - 1;
      if (step.value > 0) await loadTables();
    }
  } finally {
    if (current()) loading.value = false;
  }
}
function validation(checkExecutionEnvironment: boolean) {
  if (!config.value.taskName.trim()) return '请输入任务名称';
  if (config.value.taskName.trim().length > 100) return '任务名称最多100个字符';
  if (config.value.responsibleUserId === undefined) return '请选择责任人';
  if (!config.value.sourceDatabaseId) return '请选择源数据库';
  if (!config.value.targetDatabaseId) return '请选择目标数据库';
  if (!sourceOptions.value.some((item) => item.value === String(config.value.sourceDatabaseId) && !item.disabled)) {
    return 'SeaTunnel 暂不支持所选源数据库，请重新选择数据库连接。';
  }
  if (!targetOptions.value.some((item) => item.value === String(config.value.targetDatabaseId) && !item.disabled)) {
    return 'SeaTunnel 暂不支持所选目标数据库，请重新选择数据库连接。';
  }
  if (String(config.value.sourceDatabaseId) === String(config.value.targetDatabaseId))
    return '源数据库和目标数据库不能相同';
  if (step.value >= 1 && config.value.sourceSelectedTables.length === 0)
    return '请至少选择一张来源表';
  if (step.value >= 2 && config.value.autoCreateTargetTables &&
      !engineCapability.value?.autoCreateTargetProducts?.includes(selectedTarget.value?.productId ?? ''))
    return '当前目标库不支持自动建表，请使用已有目标表。';
  if (step.value === 2 && mappingStep.value?.validationIssue)
    return mappingStep.value.validationIssue.message;
  if (step.value === 3) {
    if (config.value.autoCreateTargetTables) {
      const columnError = validateAppendColumns(config.value.appendColumns, selectedTarget.value?.productId);
      if (columnError) return columnError;
    }
    for (const table of config.value.sourceSelectedTables) {
      if (!config.value.configMap?.[table]?.targetTableName?.trim())
        return `请配置 ${table} 的目标物理表名称`;
    }
    const targets = config.value.sourceSelectedTables.map((table) => {
      const name = config.value.configMap?.[table]?.targetTableName;
      return config.value.autoCreateTargetTables ? name?.toLowerCase() : name;
    });
    if (new Set(targets).size !== targets.length) {
      return '每张来源表必须对应不同的目标表';
    }
  }
  if (step.value === 3 && config.value.executionMethod === 'CRON') {
    if (checkExecutionEnvironment && periodicUnavailable.value) return periodicUnavailable.value;
    if (!config.value.cron?.trim()) return '请配置调度周期';
    try {
      getCronPreview(config.value.cron, 'quartz');
    } catch (error) {
      return error instanceof Error ? error.message : '请检查 Cron 表达式';
    }
  }
  if (checkExecutionEnvironment && config.value.executionMethod === 'REALTIME' && realtimeUnavailable.value) {
    return realtimeUnavailable.value;
  }
  if (checkExecutionEnvironment && workerGroups.value.length > 0 && !workerGroups.value.includes(config.value.workerGroup ?? '')) {
    return config.value.executionMethod === 'REALTIME'
      ? '请选择可运行实时同步的 Worker 分组。'
      : '请选择可执行当前目标同步的 Worker 分组。';
  }
  return '';
}
function showTaskError(title: string, reasons: string[], fallback: string) {
  const details = [...new Set(reasons.map((reason) => reason.trim()).filter(Boolean))];
  taskError.value = { title, reasons: details.length ? details : [fallback] };
}

function requestErrorReason(cause: unknown): string {
  if (typeof cause === 'string') return cause.trim();
  if (!cause || typeof cause !== 'object') return '';
  const failure = cause as {
    data?: { msg?: unknown };
    message?: unknown;
    msg?: unknown;
    response?: { data?: { message?: unknown; msg?: unknown } };
  };
  const reason = failure.response?.data?.msg ?? failure.data?.msg ?? failure.msg
    ?? failure.response?.data?.message ?? failure.message;
  return typeof reason === 'string' ? reason.trim() : '';
}

async function saveStep(action: 'draft' | 'next' | 'publish' = 'next') {
  if (!writable.value || tableLoading.value || optionError.value || mappingUnavailable.value) return;
  if (action === 'publish' && !canRelease.value) return;
  const finalStep = step.value === 3;
  const issue = validation(action === 'publish');
  error.value = '';
  if (issue) {
    if (step.value === 2) await mappingStep.value?.reportValidation(issue);
    else if (finalStep) taskError.value = { title: '请检查任务配置', reasons: [issue] };
    else error.value = issue;
    return;
  }
  const current = saver.begin();
  saving.value = true;
  const payload = JSON.parse(
    JSON.stringify({ ...config.value, engine: FULL_SYNC_ENGINE, taskName: config.value.taskName.trim() }),
  ) as FullSyncConfig;
  let stage: 'publish' | 'save' | 'validate' = 'save';
  try {
    const result = existing.value
      ? await saveWizardStep(
          existing.value.id,
          step.value + 1,
          payload,
          existing.value.revision,
        )
      : await createWizard(payload);
    if (!current()) return;
    const created = !existing.value;
    existing.value = result;
    config.value = result.config;
    if (action === 'publish') {
      stage = 'validate';
      const checked = await validateWizard(result.id);
      if (!current()) return;
      if (!checked.valid) {
        showTaskError('执行预检未通过', checked.messages, '请检查任务配置和执行环境后重新发布。');
        return;
      }
      // 不阻止发布、但需要人工确认的事项，例如平台账号无法确认 Worker 所用账号的复制权限。
      const notes = checked.notices ?? [];
      stage = 'publish';
      const published = await publishWizard(result.id, result.revision, { silentError: true });
      if (!current()) return;
      existing.value = published;
      config.value = published.config;
      if (published.status !== 'SUBMITTED' || published.config.taskStatus !== 1) {
        const reason = published.lastError || (published.status === 'UNKNOWN'
          ? '发布结果待核对，请刷新任务详情确认后再操作'
          : '未能发布任务，请核对配置和执行环境');
        taskError.value = { title: '发布未确认', reasons: [reason] };
        return;
      }
      message.success({
        CRON: '任务已发布，可在任务列表执行或开启调度',
        MANUAL: '任务已发布，可在任务列表执行一次',
        REALTIME: '任务已发布，可在任务列表启动实时同步',
      }[published.config.executionMethod ?? 'MANUAL']);
      if (notes.length > 0) message.warning(`启动前请确认：${notes.join('；')}`, 10);
      saving.value = false;
      await router.push(LIST_PATH);
      return;
    }
    if (action === 'draft') {
      message.success('草稿已保存');
      saving.value = false;
      await router.push(LIST_PATH);
      return;
    }
    step.value++;
    sourceChecked.value = [];
    targetChecked.value = [];
    if (step.value === 1) await loadTables();
    await nextTick();
    scrollArea.value?.scrollTo({ top: 0 });
    saving.value = false;
    if (created) {
      preservedRouteId = String(result.id);
      preservedSession = sessionScope.value;
      await router.replace({
        name: 'DataforgeFullSyncWizard',
        params: { id: String(result.id) },
        query: { mode: 'edit', step: '2' },
      });
    }
  } catch (cause) {
    if (current()) {
      const fallback = {
        publish: '发布未确认，请刷新任务详情核对当前状态',
        save: '配置保存失败，请检查后重试',
        validate: '草稿已保存，执行预检失败，请重试',
      }[stage];
      if (finalStep) {
        const reason = requestErrorReason(cause);
        const title = { publish: '发布未确认', save: '草稿保存失败', validate: '执行预检未通过' }[stage];
        showTaskError(title, stage === 'publish' ? [reason, fallback] : [reason], fallback);
      } else {
        error.value = fallback;
      }
      if (stage === 'publish' && existing.value) {
        try {
          const latest = await getWizard(existing.value.id, { silentError: true });
          if (current()) {
            existing.value = latest;
            config.value = latest.config;
          }
        } catch {
          if (current()) failed.value = true;
        }
      }
    }
  } finally {
    if (current()) saving.value = false;
  }
}
function previous() {
  if (!busy.value && step.value > 0) {
    step.value--;
    error.value = '';
    void nextTick(() => scrollArea.value?.scrollTo({ top: 0 }));
  }
}
function toggle(names: string[], name: string, checked: boolean) {
  return checked
    ? [...new Set([...names, name])]
    : names.filter((item) => item !== name);
}
function transfer(toSelected: boolean) {
  if (!writable.value) return;
  if (toSelected) {
    config.value = reconcileTableSelection(config.value, [
      ...config.value.sourceSelectedTables,
      ...sourceChecked.value,
    ]);
    sourceChecked.value = [];
  } else {
    config.value = reconcileTableSelection(
      config.value,
      config.value.sourceSelectedTables.filter(
        (name) => !targetChecked.value.includes(name),
      ),
    );
    targetChecked.value = [];
  }
}
watch(
  scope,
  () => {
    taskError.value = undefined;
    if (!active.value || route.name !== 'DataforgeFullSyncWizard') return;
    if (
      preservedRouteId === routeId.value &&
      preservedSession === sessionScope.value
    ) {
      preservedRouteId = '';
      return;
    }
    void load();
  },
  { immediate: true },
);
</script>

<template>
  <ConfigProvider :theme="referenceTheme">
    <Page auto-content-height content-class="fws-page">
      <div class="fws-wizard" :class="{ 'fws-mapping-wizard': step === 2 }">
        <div class="fws-step-panel">
          <nav class="fws-steps" aria-label="整库同步配置步骤">
            <div
              v-for="(name, index) in steps"
              :key="name"
              class="fws-step"
              :class="{ active: step === index, done: step > index }"
              :aria-current="step === index ? 'step' : undefined"
            >
              <span>{{ index + 1 }}</span>{{ name }}
            </div>
          </nav>
        </div>
        <div class="fws-main-panel">
          <Alert v-if="!allowed" type="error" title="没有整库同步配置权限" />


          <Alert
            v-if="error"
            type="error"
            :title="error"
            show-icon
            class="fws-error"
          />
          <Alert
            v-if="optionError || failed"
            :title="optionError || '配置状态读取失败'"
            type="warning"
            show-icon
            class="fws-error"
          >
            <template #action><Button size="small" @click="load">重新加载</Button></template>
          </Alert>
          <Spin :spinning="loading" class="fws-body-spin">
            <fieldset ref="scrollArea" class="fws-scroll" :disabled="!writable">
              <section v-if="step === 0" class="fws-basic-step">
                <h2 class="fws-section-title">基础信息</h2>
                <div class="fws-basic-grid">
                  <div class="fws-field">
                    <label for="fws-task-name" class="fws-required">任务名称</label><Input
                      id="fws-task-name"
                      v-model:value="config.taskName"
                      :maxlength="100"
                      placeholder="建议格式：业务域_源库到目标层_表名/主题_同步策略(全量/增量)_调度周期"
                    />
                  </div>
                  <div class="fws-field">
                    <label for="fws-responsible" class="fws-required">责任人</label><Select
                      id="fws-responsible"
                      :value="
                        config.responsibleUserId === undefined
                          ? undefined
                          : String(config.responsibleUserId)
                      "
                      :options="userOptions"
                      show-search
                      option-filter-prop="label"
                      placeholder="请选择该任务的责任人，负责任务的日常维护、告警处理及生命周期管理"
                      @update:value="setResponsible"
                    />
                  </div>
                  <div class="fws-field">
                    <label for="fws-phone">责任人电话</label><Input
                      id="fws-phone"
                      :value="config.responsiblePhone"
                      disabled
                      placeholder="随责任人自动带出"
                    />
                  </div>
                  <div class="fws-field fws-full-field">
                    <label for="fws-description">描述</label><TextArea
                      id="fws-description"
                      v-model:value="config.description"
                      :maxlength="256"
                      :rows="4"
                      show-count
                      placeholder="请输入描述"
                    />
                  </div>
                </div>
                <h2 class="fws-section-title fws-database-heading">
                  数据库信息
                </h2>
                <p v-if="!sourceTypes.some((item) => !item.disabled)" class="fws-section-description">
                  当前没有可作为源库的已启用连接。
                </p>
                <p v-if="!targetTypes.some((item) => !item.disabled)" class="fws-section-description">
                  当前没有可作为目标库的已启用连接。
                </p>
                <div class="fws-basic-grid">
                  <div class="fws-field">
                    <label for="fws-source-type" class="fws-required">源库类型</label><Select
                      id="fws-source-type"
                      :value="sourceType"
                      :options="sourceTypes"
                      placeholder="请选择源库类型"
                      @update:value="setSourceType"
                    >
                      <template v-if="databaseIcon(sourceType)" #prefix>
                        <ReferenceIcon :name="databaseIcon(sourceType)" />
                      </template>
                    </Select>
                  </div>
                  <div class="fws-field">
                    <label for="fws-source" class="fws-required">源数据库</label><Select
                      id="fws-source"
                      :value="
                        config.sourceDatabaseId === undefined
                          ? undefined
                          : String(config.sourceDatabaseId)
                      "
                      :options="sourceOptions"
                      :disabled="!sourceType"
                      show-search
                      option-filter-prop="label"
                      placeholder="请选择源数据库"
                      @update:value="sourceChanged"
                    />
                  </div>
                  <div class="fws-field">
                    <label for="fws-target-type" class="fws-required">目标库类型</label><Select
                      id="fws-target-type"
                      :value="targetType"
                      :options="targetTypes"
                      placeholder="请选择目标库类型"
                      @update:value="setTargetType"
                    >
                      <template v-if="databaseIcon(targetType)" #prefix>
                        <ReferenceIcon :name="databaseIcon(targetType)" />
                      </template>
                    </Select>
                  </div>
                  <div class="fws-field">
                    <label for="fws-target" class="fws-required">目标数据库</label><Select
                      id="fws-target"
                      :value="
                        config.targetDatabaseId === undefined
                          ? undefined
                          : String(config.targetDatabaseId)
                      "
                      @update:value="setTargetDatabase"
                      :options="targetOptions"
                      :disabled="!targetType"
                      show-search
                      option-filter-prop="label"
                      placeholder="请选择目标数据库"
                    />
                  </div>
                </div>
              </section>
              <section v-else-if="step === 1" class="fws-source-tables">
                <h2 class="fws-section-title">选择来源表</h2>
                <p class="fws-section-description">
                  在左侧勾选来源表，点击向右箭头加入已选来源表。任务执行时将同步右侧列表中的表。
                </p>

                <Alert v-if="tableError" :title="tableError" type="error" show-icon>
                  <template #action><Button size="small" @click="loadTables">重试</Button></template>
                </Alert>

                <Spin :spinning="tableLoading">
                  <div class="fws-transfer">
                    <section class="fws-transfer-panel">
                      <header>
                        <Checkbox
                          v-bind="sourceHeader"
                          @update:checked="sourceChecked = toggleVisibleTables(filteredAvailable, sourceChecked, $event)"
                        >
                          来源表
                        </Checkbox>
                        <span>{{ sourceChecked.length }}/{{ availableTables.length }}</span>
                      </header>
                      <div class="fws-transfer-search">
                        <Input
                          v-model:value="leftSearch"
                          aria-label="搜索来源表"
                          placeholder="请输入物理表名称"
                          allow-clear
                        >
                          <template #prefix>
                            <span class="fws-search-symbol" aria-hidden="true"></span>
                          </template>
                        </Input>
                      </div>
                      <div class="fws-transfer-list">
                        <Checkbox
                          v-for="table in filteredAvailable"
                          :key="table.name"
                          :title="tableLabel(table)"
                          :checked="sourceChecked.includes(table.name)"
                          @update:checked="sourceChecked = toggle(sourceChecked, table.name, $event)"
                        >
                          {{ tableLabel(table) }}
                        </Checkbox>
                        <p v-if="!filteredAvailable.length" class="fws-empty">
                          {{ leftSearch ? '无匹配结果' : '无数据' }}
                        </p>
                      </div>
                    </section>
                    <div class="fws-transfer-controls">
                      <Button
                        type="primary"
                        :disabled="targetChecked.length === 0"
                        aria-label="移除已选来源表"
                        @click="transfer(false)"
                      >
                        <span class="fws-chevron fws-chevron-back" aria-hidden="true"></span>
                      </Button>
                      <Button
                        type="primary"
                        :disabled="sourceChecked.length === 0"
                        aria-label="添加来源表"
                        @click="transfer(true)"
                      >
                        <span class="fws-chevron" aria-hidden="true"></span>
                      </Button>
                    </div>
                    <section class="fws-transfer-panel">
                      <header>
                        <Checkbox
                          v-bind="targetHeader"
                          @update:checked="targetChecked = toggleVisibleTables(filteredSelected, targetChecked, $event)"
                        >
                          已选来源表
                        </Checkbox>
                        <span>{{ targetChecked.length }}/{{ selectedTables.length }}</span>
                      </header>
                      <div class="fws-transfer-search">
                        <Input
                          v-model:value="rightSearch"
                          aria-label="搜索已选来源表"
                          placeholder="请输入物理表名称"
                          allow-clear
                        >
                          <template #prefix>
                            <span class="fws-search-symbol" aria-hidden="true"></span>
                          </template>
                        </Input>
                      </div>
                      <div class="fws-transfer-list">
                        <Checkbox
                          v-for="table in filteredSelected"
                          :key="table.name"
                          :title="tableLabel(table)"
                          :checked="targetChecked.includes(table.name)"
                          @update:checked="targetChecked = toggle(targetChecked, table.name, $event)"
                        >
                          {{ tableLabel(table) }}
                        </Checkbox>
                        <p v-if="!filteredSelected.length" class="fws-empty">
                          {{ rightSearch ? '无匹配结果' : '无数据' }}
                        </p>
                      </div>
                    </section>
                  </div>
                </Spin>
              </section>
              <MappingStep
                ref="mappingStep"
                v-else-if="step === 2"
                :config="config"
                :readonly="!writable"
                :product="selectedTarget?.productId ?? ''"
                :can-create="!!engineCapability?.autoCreateTargetProducts?.includes(selectedTarget?.productId ?? '')"
                :tables="tables"
                @update:config="replaceConfig"
              />
              <PropertiesStep
                v-else
                :config="config"
                :batch-worker-groups="batchWorkerGroups(engineCapability)"
                :periodic-unavailable="periodicUnavailable"
                :realtime-unavailable="realtimeUnavailable"
                :realtime-worker-groups="realtimeWorkerGroups(engineCapability)"
                :target-product="selectedTarget?.productId"
                @update:config="replaceConfig"
              />
            </fieldset>
          </Spin>
          <footer class="fws-footer">
            <Button
              type="primary"
              :disabled="saving"
              @click="router.push(LIST_PATH)"
            >
              <ReferenceIcon name="back" />返回列表
</Button><Button
              v-if="step > 0"
              class="fws-light-button"
              :disabled="busy"
              @click="previous"
            >
              上一步
</Button><Button
              v-if="step < 3"
              class="fws-light-button"
              :loading="saving"
              :disabled="!writable || tableLoading || !!optionError || (step === 1 && !!tableError) || mappingUnavailable"
              @click="saveStep()"
            >
              下一步
</Button><template v-else>
              <Button :disabled="!writable || !!optionError" @click="saveStep('draft')">
                保存草稿
              </Button>
              <Button
                v-if="canRelease"
                type="primary"
                :loading="saving"
                :disabled="!writable || !!optionError"
                @click="saveStep('publish')"
              >
                发布
              </Button>
            </template>
          </footer>
        </div>
      </div>
    </Page>
    <Modal
      v-if="taskError"
      open
      centered
      :title="taskError.title"
      :width="480"
      @cancel="taskError = undefined"
    >
      <div class="max-h-[50dvh] overflow-y-auto whitespace-pre-line [overflow-wrap:anywhere]">
        <p v-if="taskError.reasons.length === 1">{{ taskError.reasons[0] }}</p>
        <ul v-else class="list-disc space-y-1 pl-5">
          <li v-for="reason in taskError.reasons" :key="reason">{{ reason }}</li>
        </ul>
      </div>
      <template #footer>
        <Button type="primary" @click="taskError = undefined">知道了</Button>
      </template>
    </Modal>
  </ConfigProvider>
</template>
