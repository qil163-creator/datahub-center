<script setup lang="ts">
import type {
  DatabaseTable,
  FullSyncConfig,
  FullSyncTableProperties,
} from '#/api/dataforge/fullsync';

import { computed, ref, watch } from 'vue';

import { IconifyIcon } from '@vben/icons';

import { Alert, Button, Input, message, Modal, Select, Table } from 'antdv-next';

import { getDatabaseTables } from '#/api/dataforge/fullsync';
import { ACTION_ICON } from '#/components/table-action/icons';
import { useObjectRequest } from '#/hooks/use-object-request';

const props = withDefaults(
  defineProps<{
    config: FullSyncConfig;
    readonly?: boolean;
    tables: DatabaseTable[];
  }>(),
  { readonly: false },
);
const emit = defineEmits<{ 'update:config': [config: FullSyncConfig] }>();
interface MappingRow extends FullSyncTableProperties {
  source: string;
  sourceComment: string;
  targetTable: string;
  targetComment: string;
}
const query = ref('');
const targetTables = ref<DatabaseTable[]>([]);
const targetLoading = ref(false);
const targetError = ref(false);
const targetRequest = useObjectRequest(() => props.config.targetDatabaseId);
const targetOptions = computed(() => targetTables.value.map((table) => ({
  value: table.name,
  label: table.comment ? `${table.name} / ${table.comment}` : table.name,
})));

async function loadTargetTables() {
  const databaseId = props.config.targetDatabaseId;
  targetTables.value = [];
  targetError.value = false;
  targetLoading.value = false;
  if (databaseId == null) return;
  const current = targetRequest.begin();
  targetLoading.value = true;
  try {
    const result = await getDatabaseTables(databaseId);
    if (current()) targetTables.value = result;
  } catch {
    if (current()) targetError.value = true;
  } finally {
    if (current()) targetLoading.value = false;
  }
}
watch(() => props.config.targetDatabaseId, () => loadTargetTables(), { immediate: true });
const selected = ref<string[]>([]);
const prefixDialog = ref(false);
const prefix = ref('');
watch(() => props.config.sourceSelectedTables, (tables) => {
  selected.value = selected.value.filter((source) => tables.includes(source));
});
const rows = computed<MappingRow[]>(() =>
  props.config.sourceSelectedTables.map((source) => {
    const item = props.config.tableProperties?.[source];
    const mapping = props.config.configMap?.[source];
    return {
      ...item,
      source,
      sourceComment:
        item?.sourceComment ??
        props.tables.find((table) => table.name === source)?.comment ??
        '',
      targetTable: item?.targetTable ?? mapping?.targetTableName ?? '',
      targetComment: item?.targetComment ?? mapping?.targetTableComment ?? '',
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
const columns = [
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
  {
    key: 'actions',
    title: '操作',
    width: 100,
    fixed: 'right' as const,
    align: 'center' as const,
  },
];
const selection = computed(() =>
  props.readonly
    ? undefined
    : {
        selectedRowKeys: selected.value,
        onChange: (keys: (number | string)[]) => {
          selected.value = keys.map(String);
        },
        columnWidth: 40,
      },
);
function update(config: FullSyncConfig) {
  emit('update:config', config);
}
function patchRow(source: string, patch: FullSyncTableProperties) {
  const old = rows.value.find((row) => row.source === source);
  update({
    ...props.config,
    mapperType: 'SINGLE',
    tableProperties: {
      ...props.config.tableProperties,
      [source]: { ...props.config.tableProperties?.[source], ...patch },
    },
    configMap: {
      ...props.config.configMap,
      [source]: { targetTableName: patch.targetTable ?? old?.targetTable ?? source },
    },
  });
}
function selectTarget(source: string, name: unknown) {
  const table = targetTables.value.find((entry) => entry.name === name);
  if (table) patchRow(source, { targetTable: table.name, targetComment: table.comment ?? '' });
}
function applyRows(
  sources: string[],
  patch: (row: MappingRow) => FullSyncTableProperties,
) {
  const properties = { ...props.config.tableProperties };
  const configMap = { ...props.config.configMap };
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
    configMap[row.source] = { targetTableName: next.targetTable };
  }
  update({
    ...props.config,
    mapperType: 'SINGLE',
    tableProperties: properties,
    configMap,
  });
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
  prefix.value = '';
  prefixDialog.value = true;
}
function savePrefix() {
  matchTargetTables(prefix.value);
  prefixDialog.value = false;
}
function resetRows() {
  applyRows(selected.value, () => ({ targetTable: '', targetComment: '' }));
}
/** 在已加载的目标表中按“前缀 + 来源表名”精确匹配选中的来源表。 */
function matchTargetTables(targetPrefix = '') {
  const byName = new Map(targetTables.value.map((table) => [table.name, table]));
  const matched = selected.value.filter((source) => byName.has(`${targetPrefix}${source}`));
  applyRows(matched, (row) => {
    const table = byName.get(`${targetPrefix}${row.source}`)!;
    return { targetTable: table.name, targetComment: table.comment ?? '' };
  });
  message.info(`已匹配 ${matched.length} 张目标表`);
}
defineExpose({
  validate: () => !targetLoading.value && !targetError.value && rows.value.every(
    (row) => targetTables.value.some((table) => table.name === row.targetTable),
  ),
});
</script>

<template>
  <div class="fsm-step">
    <h3 class="fsm-heading">配置多表映射</h3>
    <p class="fsm-description">
      为每张来源表选择已有的目标物理表。发布前会校验字段和目标库的写入策略。
    </p>
    <Alert v-if="targetError" type="error" title="目标表加载失败" show-icon>
      <template #action><Button size="small" @click="loadTargetTables">重试</Button></template>
    </Alert>
    <div class="fsm-toolbar">
      <div v-if="!readonly" class="fsm-toolbar-buttons">
        <Button
          class="fsm-primary"
          :disabled="!selected.length || targetLoading || targetError"
          @click="matchTargetTables()"
        >
          自动匹配目标表
        </Button>
        <Button class="fsm-primary" :disabled="!selected.length || targetLoading || targetError" @click="openPrefix">
          按前缀匹配目标表
        </Button>
        <Button class="fsm-primary" :disabled="!selected.length" @click="resetRows">
          列表重置
        </Button>
      </div>
      <Input
        v-model:value="query"
        class="fsm-filter"
        allow-clear
        placeholder="请输入来源物理表名称或来源中文表名称"
        aria-label="筛选来源表"
      />
    </div>
    <Table
      class="fsm-table"
      :columns="columns"
      :data-source="visibleRows"
      :pagination="false"
      :row-selection="selection"
      :scroll="{ x: 900 }"
      row-key="source"
      size="small"
    >
      <template #bodyCell="{ column, record, index }">
        <template v-if="column.key === 'index'">{{ index + 1 }}</template>
        <template v-else-if="column.key === 'targetTable'">
          <span v-if="readonly">{{ record.targetTable }}</span>
          <Select
            v-else
            :value="record.targetTable || undefined"
            :options="targetOptions"
            :loading="targetLoading"
            :disabled="targetLoading || targetError"
            class="w-full"
            placeholder="请选择已有目标表"
            show-search
            option-filter-prop="label"
            :aria-label="`${record.source}目标物理表名称`"
            @update:value="selectTarget(record.source, $event)"
          />
        </template>
        <template v-else-if="column.key === 'targetComment'">
          <span>{{ record.targetComment || '-' }}</span>
        </template>
        <template v-else-if="column.key === 'actions'">
          <div class="fsm-actions">
            <button
              v-if="!readonly"
              type="button"
              class="fsm-danger"
              @click="removeRow(record.source)"
            >
              <IconifyIcon :icon="ACTION_ICON.DELETE" />删除
            </button>
          </div>
        </template>
      </template>
      <template #emptyText><div class="fsm-empty">暂无记录</div></template>
    </Table>
    <Modal
      v-model:open="prefixDialog"
      class="fsm-dialog fsm-prefix-dialog"
      title="按前缀匹配目标表"
      :width="520"
      centered
      ok-text="确定"
      cancel-text="取消"
      @ok="savePrefix"
    >
      <div class="fsm-prefix-input">
        <Input
          v-model:value="prefix"
          placeholder="请输入目标表默认前缀"
        />
      </div>
    </Modal>
  </div>
</template>

<style src="./mapping.css"></style>
