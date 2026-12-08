<script setup lang="ts">
import type {
  DatabaseTable,
  FullSyncConfig,
  FullSyncTableProperties,
} from '#/api/dataforge/fullsync';

import { computed, h, nextTick, onBeforeUnmount, onDeactivated, ref, useId, watch } from 'vue';

import { IconifyIcon } from '@vben/icons';

import { AutoComplete, Button, Checkbox, Input, InputNumber, message, Modal, Select, Table } from 'antdv-next';

import { getDatabaseTables } from '#/api/dataforge/fullsync';
import { ACTION_ICON } from '#/components/table-action/icons';
import { useObjectRequest } from '#/hooks/use-object-request';

import { findAppendColumnIssue, validateCreateComment } from './append-columns';
import AppendColumns from './append-columns.vue';
import TargetLayoutDialog from './target-layout-dialog.vue';
import { formatBucketRule, formatPartitionRule } from './target-layout-rules';

const props = withDefaults(
  defineProps<{
    config: FullSyncConfig;
    canCreate?: boolean;
    product?: string;
    readonly?: boolean;
    tables: DatabaseTable[];
  }>(),
  { canCreate: false, product: '', readonly: false },
);
const emit = defineEmits<{ 'update:config': [config: FullSyncConfig] }>();
interface MappingRow extends FullSyncTableProperties {
  position: number;
  source: string;
  sourceComment: string;
  targetTable: string;
  targetComment: string;
}
const query = ref('');
const targetCatalog = ref<DatabaseTable[]>([]);
const targetTables = computed(() => targetCatalog.value.filter((table) => !table.viewTable));
const targetByName = computed(() => new Map(targetTables.value.map((table) => [table.name, table])));
const catalogNames = computed(() => new Set(targetCatalog.value.map((table) => table.name.toLowerCase())));
const targetLoading = ref(false);
const targetError = ref(false);
const targetNotice = ref<'empty' | 'error'>();
const createMissing = computed(() => props.canCreate && !!props.config.autoCreateTargetTables);
const hasBuckets = computed(() => ['DORIS', 'STARROCKS'].includes(props.product));
const targetNames = computed(() => new Set(targetTables.value.map((table) => table.name)));
const targetRequest = useObjectRequest(() => props.config.targetDatabaseId);
const targetsReady = computed(() => props.config.targetDatabaseId != null && !targetLoading.value &&
  !targetError.value && (createMissing.value || targetTables.value.length > 0));
const canEnableFromNotice = computed(() => targetNotice.value === 'empty' && props.canCreate && !props.readonly);
const targetOptions = computed(() => targetTables.value.map((table) => ({
  value: table.name,
  label: table.comment ? `${table.name} / ${table.comment}` : table.name,
})));

async function loadTargetTables() {
  const databaseId = props.config.targetDatabaseId;
  targetCatalog.value = [];
  targetNotice.value = undefined;
  targetError.value = false;
  targetLoading.value = false;
  if (databaseId == null) return;
  const current = targetRequest.begin();
  targetLoading.value = true;
  try {
    const result = await getDatabaseTables(databaseId, { silentError: true });
    if (current()) {
      targetCatalog.value = result;
      if (!targetTables.value.length && !createMissing.value) targetNotice.value = 'empty';
    }
  } catch {
    if (current()) {
      targetError.value = true;
      targetNotice.value = 'error';
    }
  } finally {
    if (current()) targetLoading.value = false;
  }
}
watch(() => props.config.targetDatabaseId, () => loadTargetTables(), { immediate: true });
const selected = ref<string[]>([]);
const prefixDialog = ref(false);
const prefix = ref('');
const sourceDialog = ref(false);
const sourcesToAdd = ref<string[]>([]);
const availableSources = computed(() => props.tables.filter((table) =>
  !table.viewTable && !props.config.sourceSelectedTables.includes(table.name)));
const sourceCapacity = computed(() => 100 - props.config.sourceSelectedTables.length);
const sourceOptions = computed(() => availableSources.value.map((table) => ({
  label: table.comment ? `${table.name} / ${table.comment}` : table.name,
  value: table.name,
})));
const validPrefix = computed(() => !prefix.value || /^[A-Za-z_][A-Za-z0-9_]{0,61}$/.test(prefix.value));
watch(() => props.config.sourceSelectedTables, (tables) => {
  selected.value = selected.value.filter((source) => tables.includes(source));
});
const rows = computed<MappingRow[]>(() =>
  props.config.sourceSelectedTables.map((source, index) => {
    const item = props.config.tableProperties?.[source];
    const mapping = props.config.configMap?.[source];
    const targetTable = item?.targetTable ?? mapping?.targetTableName ?? '';
    const existing = targetByName.value.get(targetTable);
    return {
      ...item,
      position: index + 1,
      source,
      sourceComment:
        item?.sourceComment ??
        props.tables.find((table) => table.name === source)?.comment ??
        '',
      targetTable,
      targetComment: existing ? (existing.comment ?? '') : (item?.targetComment ?? mapping?.targetTableComment ?? ''),
    };
  }),
);
const visibleRows = computed(() =>
  rows.value.filter((row) =>
    `${row.source} ${row.sourceComment}`
      .toLowerCase()
      .includes(query.value.trim().toLowerCase()),
  ),
);
type Layout = Pick<FullSyncTableProperties, 'bucketColumn' | 'bucketColumns' | 'bucketCount' | 'partitionColumn' | 'partitionRanges' | 'partitionUnit' | 'replicaCount'>;
type LayoutKind = 'bucket' | 'partition';
function tableLayout(row: Layout = {}): Layout {
  const { bucketColumn, bucketColumns, bucketCount, partitionColumn, partitionRanges, partitionUnit, replicaCount } = row;
  return { bucketColumn, bucketColumns, bucketCount, partitionColumn, partitionRanges, partitionUnit, replicaCount };
}
const emptyLayout = tableLayout();
const replicasOpen = ref(false);
const replicas = ref<number>();
const editingSource = ref<string>();
const draftTarget = ref<string>();
const draftComment = ref('');
const draftLayout = ref<Layout>({});
const layoutEdit = ref<{ kind: LayoutKind; sources: string[]; single: boolean }>();
const editingRow = computed(() => rows.value.find((row) => row.source === editingSource.value));
const draftTable = computed(() => targetTables.value.find((table) => table.name === draftTarget.value));
const draftCommentError = computed(() => isNewTable(draftTarget.value) ? validateCreateComment(draftComment.value) : '');
function isNewTable(name?: string) {
  return !!name && createMissing.value && !targetNames.value.has(name);
}
function validTarget(name?: string) {
  return !!name && (targetNames.value.has(name) || (createMissing.value && !catalogNames.value.has(name.toLowerCase())
    && /^[A-Za-z_][A-Za-z0-9_]{0,62}$/.test(name)));
}
const selectedRows = computed(() => rows.value.filter((row) => selected.value.includes(row.source)));
const canConfigureSelection = computed(() => targetsReady.value && selectedRows.value.length > 0 &&
  selectedRows.value.every((row) => validTarget(row.targetTable) && isNewTable(row.targetTable)));
const layoutInitial = computed(() => {
  const edit = layoutEdit.value;
  if (!edit) return {};
  if (edit.single) return draftLayout.value;
  const items = rows.value.filter((row) => edit.sources.includes(row.source));
  const first = items[0];
  if (!first) return {};
  const firstLayout = tableLayout(first);
  return Object.fromEntries(Object.entries(firstLayout).filter(([key, value]) =>
    items.every((item) => JSON.stringify(item[key]) === JSON.stringify(value))));
});
function openLayout(kind: LayoutKind, single = false) {
  const source = editingSource.value;
  layoutEdit.value = { kind, single, sources: single && source ? [source] : [...selected.value] };
}
function saveLayout(patch: Layout) {
  const edit = layoutEdit.value;
  if (!props.readonly && edit) {
    if (edit.single) draftLayout.value = { ...draftLayout.value, ...patch };
    else applyRows(edit.sources, () => patch);
  }
  layoutEdit.value = undefined;
}
function closeMapping() {
  editingSource.value = undefined;
  draftTarget.value = undefined;
  layoutEdit.value = undefined;
  replicasOpen.value = false;
  prefixDialog.value = false;
  sourceDialog.value = false;
  sourcesToAdd.value = [];
}
function openMapping(row: MappingRow) {
  editingSource.value = row.source;
  draftTarget.value = row.targetTable || undefined;
  draftComment.value = row.targetComment;
  draftLayout.value = tableLayout(row);
}
function saveMapping() {
  if (editingRow.value && draftTarget.value && validTarget(draftTarget.value) && !draftCommentError.value && !props.readonly) {
    const name = draftTarget.value;
    applyRows([editingRow.value.source], () => ({
      targetTable: name, targetComment: draftTable.value ? (draftTable.value.comment ?? '') : draftComment.value,
      ...(isNewTable(name) ? draftLayout.value : emptyLayout),
    }));
    closeMapping();
  }
}
watch([() => props.config.targetDatabaseId, () => props.readonly], closeMapping);
const columns = computed(() => [
  { key: 'index', title: '编号', width: 60, align: 'center' as const },
  { key: 'source', dataIndex: 'source', title: '来源物理表名称', width: 180 },
  {
    key: 'sourceComment',
    dataIndex: 'sourceComment',
    title: '来源中文表名称',
    width: 180,
  },
  { key: 'targetTable', title: '目标物理表名称', width: 180 },
  { key: 'targetComment', title: '目标中文表名称', width: 180 },
  ...(createMissing.value ? [{ key: 'partitionColumn', title: '分区规则', width: 105 }] : []),
  ...(createMissing.value && hasBuckets.value ? [{ key: 'bucket', title: '分桶规则', width: 120 }] : []),
  ...(createMissing.value && hasBuckets.value ? [{
    key: 'replicas',
    title: props.readonly ? '副本数量' : () => h('button', {
      class: 'fsm-replica-header',
      disabled: !canConfigureSelection.value,
      title: '设置所选新表的副本数量',
      type: 'button',
      onClick: openReplicas,
    }, [h('span', { class: 'sr-only' }, '设置'), '副本数量']),
    width: 100,
  }] : []),
  {
    key: 'actions',
    title: '操作',
    width: 120,
    fixed: 'right' as const,
    align: 'center' as const,
  },
]);
const selection = computed(() =>
  props.readonly
    ? undefined
    : {
        selectedRowKeys: selected.value,
        preserveSelectedRowKeys: true,
        getTitleCheckboxProps: () => ({ 'aria-label': '全选当前列表', title: '全选当前列表' }),
        getCheckboxProps: (row: MappingRow) => ({ 'aria-label': `选择来源表 ${row.source}` }),
        onChange: (keys: (number | string)[]) => {
          selected.value = keys.map(String);
        },
        columnWidth: 40,
      },
);
function update(config: FullSyncConfig) {
  if (!props.readonly) emit('update:config', config);
}
function selectTarget(source: string, name: unknown) {
  if (typeof name !== 'string' || props.readonly) return;
  const table = targetTables.value.find((entry) => entry.name === name);
  if (table || createMissing.value) applyRows([source], (row) => ({
    targetTable: name, targetComment: table ? (table.comment ?? '') : row.targetComment, ...(table ? emptyLayout : {}),
  }));
}
function applyRows(
  sources: string[],
  patch: (row: MappingRow) => FullSyncTableProperties,
  configPatch: Partial<FullSyncConfig> = {},
) {
  const properties = { ...props.config.tableProperties };
  const configMap = { ...props.config.configMap };
  const allowNewTargets = props.canCreate && (configPatch.autoCreateTargetTables ?? props.config.autoCreateTargetTables);
  for (const row of rows.value.filter((item) =>
    sources.includes(item.source),
  )) {
    const next = {
      ...props.config.tableProperties?.[row.source],
      sourceComment: row.sourceComment,
      targetTable: row.targetTable,
      targetComment: row.targetComment,
      ...patch(row),
    };
    properties[row.source] = next;
    const mapping = { ...configMap[row.source], targetTableName: next.targetTable };
    if (allowNewTargets && next.targetTable && !targetNames.value.has(next.targetTable) && next.targetComment) {
      mapping.targetTableComment = next.targetComment;
    }
    else delete mapping.targetTableComment;
    configMap[row.source] = mapping;
  }
  update({
    ...props.config,
    ...configPatch,
    mapperType: 'SINGLE',
    tableProperties: properties,
    configMap,
  });
}
function setCreateMissing(enabled: boolean) {
  targetNotice.value = undefined;
  closeMapping();
  applyRows(props.config.sourceSelectedTables, (row) => {
    if (enabled) {
      const name = row.targetTable || `${props.config.defaultTargetTablePrefix ?? ''}${row.source}`;
      const table = targetTables.value.find((entry) => entry.name === name);
      return { targetTable: name, targetComment: table ? (table.comment ?? '') : (row.targetComment || row.sourceComment) };
    }
    return targetNames.value.has(row.targetTable) ? emptyLayout : { ...emptyLayout, targetTable: '', targetComment: '' };
  }, { autoCreateTargetTables: enabled, appendColumns: enabled ? props.config.appendColumns : [] });
}
function removeRow(source: string) {
  Modal.confirm({
    title: '删除来源表',
    content: `确定从当前配置中删除 ${source}？`,
    okText: '确定',
    cancelText: '取消',
    onOk: () => {
      const properties = Object.fromEntries(Object.entries(props.config.tableProperties ?? {}).filter(([key]) => key !== source));
      const configMap = Object.fromEntries(Object.entries(props.config.configMap ?? {}).filter(([key]) => key !== source));
      selected.value = selected.value.filter((name) => name !== source);
      update({
        ...props.config,
        sourceSelectedTables: props.config.sourceSelectedTables.filter(
          (name) => name !== source,
        ),
        tableProperties: properties,
        configMap,
      });
    },
  });
}
function openPrefix() {
  prefix.value = props.config.defaultTargetTablePrefix ?? '';
  prefixDialog.value = true;
}
function savePrefix() {
  if (!validPrefix.value || props.readonly || !targetsReady.value) return;
  matchTargetTables(prefix.value, { defaultTargetTablePrefix: prefix.value });
  prefixDialog.value = false;
}
function resetRows() {
  applyRows(selected.value, () => ({ ...emptyLayout, targetTable: '', targetComment: '' }));
}
function openReplicas() {
  const count = selectedRows.value[0]?.replicaCount;
  replicas.value = selectedRows.value.every((row) => row.replicaCount === count) ? count : undefined;
  replicasOpen.value = true;
}
function applyReplicas() {
  if (!props.readonly && canConfigureSelection.value) {
    applyRows(selected.value, () => ({ replicaCount: replicas.value ?? undefined }));
  }
  replicasOpen.value = false;
}
/** 在已加载的目标表中按“前缀 + 来源表名”精确匹配选中的来源表。 */
function matchTargetTables(targetPrefix = props.config.defaultTargetTablePrefix ?? '', configPatch: Partial<FullSyncConfig> = {}) {
  const byName = new Map(targetTables.value.map((table) => [table.name, table]));
  const matched = selected.value.filter((source) => validTarget(`${targetPrefix}${source}`));
  applyRows(matched, (row) => {
    const name = `${targetPrefix}${row.source}`;
    const table = byName.get(name);
    return { targetTable: name, targetComment: table ? (table.comment ?? '') :
      (isNewTable(row.targetTable) && row.targetComment ? row.targetComment : row.sourceComment), ...(table ? emptyLayout : {}) };
  }, configPatch);
  message.info({
    key: 'fullsync-match-targets',
    content: `已${createMissing.value ? '配置' : '匹配'} ${matched.length} 张目标表`,
  });
}
const validationIssue = computed(() => {
  if (!rows.value.length) return { label: '新增来源表', message: '请至少选择一张来源表' };
  if (props.config.autoCreateTargetTables && !props.canCreate) return {
    label: '目标表不存在时自动建表', message: '当前目标库不支持自动建表，请使用已有目标表。',
  };
  const targets = new Set<string>();
  for (const row of rows.value) {
    const source = row.source;
    const label = `${source}目标物理表名称`;
    if (!validTarget(row.targetTable) || !props.config.configMap?.[source]?.targetTableName?.trim()) {
      return { source, label, message: `请为第 ${row.position} 行选择有效的目标表` };
    }
    const target = createMissing.value ? row.targetTable.toLowerCase() : row.targetTable;
    if (targets.has(target)) return { source, label, message: `第 ${row.position} 行的目标表已被其他来源表使用` };
    targets.add(target);
    const error = isNewTable(row.targetTable) && validateCreateComment(row.targetComment);
    if (error) return { source, label: `${source}目标中文表名称`, message: `第 ${row.position} 行的目标中文表名称${error}` };
  }
  if (createMissing.value) {
    const issue = findAppendColumnIssue(props.config.appendColumns, props.product);
    if (issue) return { ...issue, append: true };
  }
  return undefined;
});

const panel = ref<HTMLElement>();
const appendSection = ref<InstanceType<typeof AppendColumns>>();
const toastKey = `fullsync-mapping-${useId()}`;
const reported = ref('');
let markedControl: HTMLElement | undefined;
function clearValidation() {
  if (reported.value) message.destroy(toastKey);
  reported.value = '';
  markedControl?.removeAttribute('aria-invalid');
  markedControl = undefined;
}
async function reportValidation(text: string) {
  const issue = validationIssue.value;
  if (reported.value !== text) clearValidation();
  reported.value = text;
  message.warning({ content: text, key: toastKey, duration: 3 });
  if (!issue || issue.message !== text) return;
  if (issue.source && !visibleRows.value.some((row) => row.source === issue.source)) query.value = '';
  if ('append' in issue) appendSection.value?.expand();
  await nextTick();
  if (reported.value !== text) return;
  const element = Array.from(panel.value?.querySelectorAll<HTMLElement>('[aria-label]') ?? [])
    .find((node) => node.getAttribute('aria-label') === issue.label);
  if (!element) return;
  const input = element.matches('input, button, textarea') ? element : element.querySelector<HTMLElement>('input, button, textarea');
  if (!input) return;
  markedControl = input;
  input.setAttribute('aria-invalid', 'true');
  input.scrollIntoView?.({ block: 'nearest', inline: 'center' });
  input.focus({ preventScroll: true });
}
watch([() => validationIssue.value?.label, () => validationIssue.value?.message], (_next, [, previousMessage]) => {
  if (reported.value && reported.value === previousMessage) clearValidation();
});
onDeactivated(clearValidation);
onBeforeUnmount(clearValidation);
function addSources() {
  if (props.readonly || !sourcesToAdd.value.length || sourcesToAdd.value.length > sourceCapacity.value) return;
  const additions = availableSources.value.filter((table) => sourcesToAdd.value.includes(table.name));
  const configMap = { ...props.config.configMap };
  const properties = { ...props.config.tableProperties };
  for (const table of additions) {
    const name = `${props.config.defaultTargetTablePrefix ?? ''}${table.name}`;
    const existing = targetTables.value.find((target) => target.name === name);
    const targetTable = targetsReady.value && validTarget(name) ? name : '';
    const targetComment = existing ? (existing.comment ?? '') : targetTable ? (table.comment ?? '') : '';
    properties[table.name] = { sourceComment: table.comment, targetTable, targetComment };
    configMap[table.name] = { targetTableName: targetTable, ...(isNewTable(targetTable) && targetComment ? { targetTableComment: targetComment } : {}) };
  }
  update({ ...props.config, sourceSelectedTables: [...props.config.sourceSelectedTables, ...additions.map((table) => table.name)],
    configMap, tableProperties: properties });
  query.value = '';
  sourceDialog.value = false;
  sourcesToAdd.value = [];
}
defineExpose({ targetsReady, validationIssue, reportValidation });
</script>

<template>
  <div ref="panel" class="fsm-step">
    <div class="fsm-heading-row">
      <h2 class="fsm-heading">配置多表映射</h2>
      <Checkbox
        v-if="canCreate || config.autoCreateTargetTables"
        aria-label="目标表不存在时自动建表"
        :checked="!!config.autoCreateTargetTables"
        :disabled="readonly || targetLoading || targetError"
        @update:checked="setCreateMissing"
      >
        目标表不存在时自动建表
      </Checkbox>
    </div>
    <p class="fws-section-description">
      {{ createMissing
        ? (hasBuckets ? '可以批量配置目标表前缀、分区、分桶和副本数量，或为新表追加固定字段。' : '可以批量配置目标表前缀和分区，或为新表追加固定字段。')
        : '勾选来源表后，可按表名或前缀批量匹配已有目标表。' }}
    </p>
    <div class="fsm-toolbar">
      <div v-if="!readonly" class="fsm-toolbar-buttons">
        <Button
          class="fsm-primary"
          aria-label="新增来源表"
          :disabled="!availableSources.length || sourceCapacity <= 0"
          @click="sourceDialog = true"
        >
          新增
        </Button>
        <Button
          class="fsm-primary"
          :disabled="!selected.length || !targetsReady"
          @click="matchTargetTables()"
        >
          自动匹配目标表
        </Button>
        <Button class="fsm-primary" :disabled="!selected.length || !targetsReady" @click="openPrefix">
          配置目标表默认前缀
        </Button>
        <template v-if="createMissing">
          <Button class="fsm-primary" :disabled="!canConfigureSelection" title="勾选待创建的目标表后设置分区" @click="openLayout('partition')">
            目标表分区设置
          </Button>
          <Button v-if="hasBuckets" class="fsm-primary" :disabled="!canConfigureSelection" title="勾选待创建的目标表后设置分桶" @click="openLayout('bucket')">
            目标表分桶设置
          </Button>
        </template>
        <Button class="fsm-primary" :disabled="!selected.length" title="重置所选来源表的映射和建表设置" @click="resetRows">
          列表重置
        </Button>
      </div>
      <Button
        v-if="config.targetDatabaseId != null && !targetLoading && !targetsReady"
        @click="loadTargetTables"
      >
        重新加载目标表
      </Button>
      <Input
        v-model:value="query"
        class="fsm-filter"
        allow-clear
        placeholder="请输入来源物理表名称或来源中文表名称"
        aria-label="筛选来源表"
      />
    </div>
    <Table
      class="fsm-table fsm-rows-table"
      :columns="columns"
      :data-source="visibleRows"
      :pagination="false"
      :row-selection="selection"
      :scroll="{ x: createMissing ? (hasBuckets ? 1330 : 1110) : 900, y: '100%' }"
      row-key="source"
      size="small"
      table-layout="fixed"
    >
      <template #bodyCell="{ column, record }">
        <template v-if="column.key === 'index'">{{ record.position }}</template>
        <template v-else-if="column.key === 'source'">
          <span class="fsm-table-name" :title="record.source">{{ record.source }}</span>
        </template>
        <template v-else-if="column.key === 'sourceComment'">
          <span class="fsm-source-comment" :title="record.sourceComment">{{ record.sourceComment || '—' }}</span>
        </template>
        <template v-else-if="column.key === 'targetComment'">
          <Input
            v-if="createMissing && !readonly && (!record.targetTable || isNewTable(record.targetTable))"
            :value="record.targetComment"
            :disabled="!targetsReady"
            :status="validateCreateComment(record.targetComment) ? 'error' : undefined"
            :title="validateCreateComment(record.targetComment) || record.targetComment"
            :aria-label="`${record.source}目标中文表名称`"
            placeholder="请输入目标中文表名称"
            @update:value="applyRows([record.source], () => ({ targetComment: $event }))"
          />
          <span v-else class="fsm-table-name" :title="record.targetComment">{{ record.targetComment || '—' }}</span>
        </template>
        <template v-else-if="column.key === 'targetTable'">
          <span v-if="readonly" class="fsm-table-name" :title="record.targetTable">{{ record.targetTable }}</span>
          <AutoComplete
            v-else-if="createMissing"
            :value="record.targetTable"
            :options="targetOptions"
            :filter-option="(input, option) => String(option?.label).toLowerCase().includes(input.toLowerCase())"
            :disabled="!targetsReady"
            placeholder="请输入目标物理表名称"
            :aria-label="`${record.source}目标物理表名称`"
            @update:value="selectTarget(record.source, $event)"
          />
          <Select
            v-else
            :value="record.targetTable || undefined"
            :options="targetOptions"
            :loading="targetLoading"
            :disabled="!targetsReady"
            class="w-full"
            placeholder="请选择已有目标表"
            show-search
            option-filter-prop="label"
            :aria-label="`${record.source}目标物理表名称`"
            @update:value="selectTarget(record.source, $event)"
          />
        </template>
        <template v-else-if="column.key === 'partitionColumn' || column.key === 'bucket' || column.key === 'replicas'">
          <span v-if="!record.targetTable">—</span>
          <span v-else-if="targetNames.has(record.targetTable)">沿用已有表</span>
          <InputNumber
            v-else-if="column.key === 'replicas'" :value="record.replicaCount" :min="1" :max="100" :precision="0"
            :disabled="readonly || !targetsReady" placeholder="默认" :aria-label="`${record.source}副本数量`"
            @update:value="applyRows([record.source], () => ({ replicaCount: $event ?? undefined }))"
          />
          <span v-else-if="column.key === 'partitionColumn'" class="fsm-table-name" :title="formatPartitionRule(record, product)">
            {{ formatPartitionRule(record, product) || '不分区' }}
          </span>
          <span v-else class="fsm-table-name" :title="formatBucketRule(record, product)">
            {{ formatBucketRule(record, product) || '随机分桶' }}
          </span>
        </template>
        <template v-else-if="column.key === 'actions'">
          <div v-if="!readonly" class="fsm-actions">
            <button
              type="button"
              class="fsm-configure"
              :disabled="!targetsReady"
              :aria-label="`配置 ${record.source} 的目标表`"
              @click="openMapping(record)"
            >
              配置
            </button>
            <button
              type="button"
              class="fsm-danger"
              @click="removeRow(record.source)"
            >
              <IconifyIcon :icon="ACTION_ICON.DELETE" aria-hidden="true" />
              <span>删除</span>
            </button>
          </div>
        </template>
      </template>
      <template #emptyText><div class="fsm-empty">暂无记录</div></template>
    </Table>
    <AppendColumns
      ref="appendSection"
      v-if="createMissing"
      :columns="config.appendColumns ?? []"
      :product="product"
      :readonly="readonly"
      @update:columns="update({ ...config, appendColumns: $event })"
    />
    <Modal
      v-model:open="sourceDialog"
      class="fsm-dialog"
      title="新增来源表"
      :width="520"
      centered
      ok-text="确定"
      cancel-text="取消"
      :ok-button-props="{ disabled: !sourcesToAdd.length || sourcesToAdd.length > sourceCapacity || readonly }"
      @ok="addSources"
      @cancel="sourcesToAdd = []"
    >
      <Select
        v-model:value="sourcesToAdd"
        class="w-full"
        mode="multiple"
        show-search
        option-filter-prop="label"
        :options="sourceOptions"
        :max-count="sourceCapacity"
        placeholder="请选择要添加的来源表"
        aria-label="待添加的来源表"
      />
    </Modal>
    <Modal
      v-if="targetNotice"
      open
      class="fsm-dialog"
      :title="targetNotice === 'error' ? '目标表加载失败' : '暂无可选目标表'"
      :width="440"
      centered
      :ok-text="canEnableFromNotice ? '启用自动建表' : '重试'"
      cancel-text="关闭"
      @ok="canEnableFromNotice ? setCreateMissing(true) : loadTargetTables()"
      @cancel="targetNotice = undefined"
    >
      <p v-if="targetNotice === 'error'">请检查目标数据库连接后重试。</p>
      <p v-else-if="targetNotice === 'empty'">
        {{ canEnableFromNotice ? '目标库中没有可选的物理表，可启用自动建表。' : '目标库中没有可选的物理表，可重试或返回基础信息更换目标数据库。' }}
      </p>
    </Modal>
    <Modal
      v-model:open="replicasOpen"
      class="fsm-dialog"
      title="设置副本数量"
      centered
      :width="440"
      ok-text="确定"
      cancel-text="取消"
      @ok="applyReplicas"
    >
      <div class="fsm-mapping-fields">
        <label for="fsm-replicas">副本数量</label>
        <InputNumber id="fsm-replicas" v-model:value="replicas" :min="1" :max="100" :precision="0" placeholder="使用目标库默认值" />
      </div>
    </Modal>
    <Modal
      :open="!!editingRow"
      class="fsm-dialog fsm-row-dialog"
      title="配置"
      :width="760"
      centered
      ok-text="确定"
      cancel-text="取消"
      :ok-button-props="{ disabled: !validTarget(draftTarget) || !!draftCommentError || readonly }"
      @ok="saveMapping"
      @cancel="closeMapping"
    >
      <div v-if="editingRow" class="fsm-mapping-fields">
        <label for="fsm-row-source">来源物理表名称</label>
        <Input id="fsm-row-source" :value="editingRow.source" readonly />
        <label for="fsm-row-source-comment">来源中文表名称</label>
        <Input id="fsm-row-source-comment" :value="editingRow.sourceComment || '—'" readonly />
        <label class="fsm-required" for="fsm-row-target">目标物理表名称</label>
        <AutoComplete
          v-if="createMissing"
          id="fsm-row-target"
          v-model:value="draftTarget"
          :options="targetOptions"
          placeholder="请输入目标物理表名称"
          :filter-option="(input, option) => String(option?.label).toLowerCase().includes(input.toLowerCase())"
        />
        <Select
          v-else
          id="fsm-row-target"
          v-model:value="draftTarget"
          :options="targetOptions"
          placeholder="请选择已有目标表"
          show-search
          option-filter-prop="label"
        />
        <label for="fsm-row-target-comment">目标中文表名称</label>
        <div v-if="createMissing && !draftTable">
          <Input id="fsm-row-target-comment" v-model:value="draftComment" :status="draftCommentError ? 'error' : undefined" placeholder="请输入目标中文表名称" />
          <p v-if="draftCommentError" class="fsm-field-error" role="alert">{{ draftCommentError }}</p>
        </div>
        <Input v-else id="fsm-row-target-comment" :value="draftTable?.comment ?? ''" readonly />
        <template v-if="isNewTable(draftTarget) && validTarget(draftTarget)">
          <span>分区规则</span>
          <Button class="fsm-rule-button" @click="openLayout('partition', true)">
            配置分区规则
          </Button>
          <template v-if="hasBuckets">
            <span>分桶规则</span>
            <Button class="fsm-rule-button" @click="openLayout('bucket', true)">
              配置分桶规则
            </Button>
          </template>
        </template>
      </div>
    </Modal>
    <TargetLayoutDialog
      v-if="layoutEdit && config.sourceDatabaseId != null"
      :database-id="config.sourceDatabaseId"
      :product="product"
      :sources="layoutEdit.sources"
      :kind="layoutEdit.kind"
      :initial="layoutInitial"
      @apply="saveLayout"
      @cancel="layoutEdit = undefined"
    />
    <Modal
      v-model:open="prefixDialog"
      class="fsm-dialog fsm-prefix-dialog"
      title="配置目标表默认前缀"
      :width="520"
      centered
      ok-text="确定"
      cancel-text="取消"
      :ok-button-props="{ disabled: !validPrefix || readonly || !targetsReady }"
      @ok="savePrefix"
    >
      <div class="fsm-prefix-input">
        <Input
          v-model:value="prefix"
          :status="validPrefix ? undefined : 'error'"
          aria-label="目标表默认前缀"
          placeholder="请输入目标表默认前缀"
          @press-enter="savePrefix"
        />
        <p v-if="!validPrefix" class="fsm-field-error" role="alert">前缀限 62 个英文字母、数字或下划线，首位须为字母或下划线。</p>
      </div>
    </Modal>
  </div>
</template>

<style src="./mapping.css"></style>
