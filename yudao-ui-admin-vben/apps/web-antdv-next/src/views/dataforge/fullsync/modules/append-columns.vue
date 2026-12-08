<script setup lang="ts">
import type { FullSyncAppendColumn } from '#/api/dataforge/fullsync';

import { computed, nextTick, ref, toRaw, useId } from 'vue';

import { IconifyIcon } from '@vben/icons';

import { Button, Input, InputNumber, Select, Table } from 'antdv-next';

import { ACTION_ICON } from '#/components/table-action/icons';

import { appendColumnTypes } from './append-columns';

const props = defineProps<{ columns: FullSyncAppendColumn[]; product?: string; readonly?: boolean }>();
const emit = defineEmits<{ 'update:columns': [columns: FullSyncAppendColumn[]] }>();
const expanded = ref(true);
const section = ref<HTMLElement>();
const tableId = useId();

const rowKeys = new WeakMap<FullSyncAppendColumn, number>();
let nextKey = 0;
const rows = computed(() => props.columns.map((column, index) => {
  const raw = toRaw(column);
  let key = rowKeys.get(raw);
  if (key === undefined) {
    key = ++nextKey;
    rowKeys.set(raw, key);
  }
  return { column, index, key };
}));
const tableColumns = computed(() => [
  { key: 'index', title: '编号', width: 64 },
  { key: 'name', title: '字段名称' },
  { key: 'description', title: '字段描述' },
  { key: 'type', title: '数据类型', width: 130 },
  { key: 'length', title: '属性长度', width: 140 },
  { key: 'scale', title: '小数位', width: 104 },
  { key: 'value', title: '默认值', width: 142 },
  ...(props.readonly ? [] : [{ key: 'actions', title: '操作', width: 84 }]),
]);
const booleanValues = [{ value: 'true' }, { value: 'false' }];

function expand() {
  expanded.value = true;
}
defineExpose({ expand });

async function add() {
  if (props.readonly || props.columns.length >= 100) return;
  expand();
  emit('update:columns', [...props.columns, { name: '', type: 'STRING', value: '' }]);
  await nextTick();
  section.value?.querySelector<HTMLElement>('.ant-table-row:last-child input')?.focus();
}

function patch(index: number, update: Partial<FullSyncAppendColumn>) {
  const row = rows.value[index];
  if (props.readonly || !row) return;
  const next = { ...row.column, ...update };
  rowKeys.set(next, row.key);
  const columns = [...props.columns];
  columns[index] = next;
  emit('update:columns', columns);
}

function setType(index: number, type: unknown) {
  if (!appendColumnTypes.some((option) => option.value === type) || typeof type !== 'string') return;
  if (type === props.columns[index]?.type) return;
  patch(index, {
    type, length: type === 'DECIMAL' ? 18 : undefined, scale: type === 'DECIMAL' ? 2 : undefined,
    value: type === 'BOOLEAN' ? 'false' : type === 'STRING' ? '' : '0',
  });
}

function remove(index: number) {
  if (!props.readonly) emit('update:columns', props.columns.filter((_, position) => position !== index));
}
</script>

<template>
  <section ref="section" class="fsm-append-area">
    <div class="fsm-append-header">
      <h2 class="fsm-heading">追加字段<span v-if="columns.length">（{{ columns.length }}）</span></h2>
      <p class="fsm-append-hint">自动建表时添加到目标表。</p>
      <div v-if="!readonly" class="fsm-append-actions">
        <Button
          v-if="columns.length"
          type="link"
          :aria-controls="tableId"
          :aria-expanded="expanded"
          @click="expanded = !expanded"
        >
          {{ expanded ? '收起' : '展开' }}
        </Button>
        <Button :disabled="columns.length >= 100" @click="add">
          <template #icon><IconifyIcon icon="lucide:plus" /></template>
          新增字段
        </Button>
      </div>
    </div>
    <Table
      v-if="rows.length"
      v-show="expanded || readonly"
      :id="tableId"
      class="fsm-table fsm-rows-table"
      :columns="tableColumns"
      :data-source="rows"
      :pagination="false"
      :scroll="{ x: 1080, y: '100%' }"
      row-key="key"
      size="small"
      table-layout="fixed"
    >
      <template #bodyCell="{ column, record }">
        <template v-if="column.key === 'index'">{{ record.index + 1 }}</template>
        <template v-else-if="column.key === 'actions'">
          <div class="fsm-actions">
            <button
              type="button"
              class="fsm-danger"
              :aria-label="`删除第 ${record.index + 1} 个追加字段`"
              @click="remove(record.index)"
            >
              <IconifyIcon :icon="ACTION_ICON.DELETE" aria-hidden="true" />删除
            </button>
          </div>
        </template>
        <template v-else-if="readonly">
          {{ record.column[column.key as keyof FullSyncAppendColumn] ?? '—' }}
        </template>
        <Input
          v-else-if="column.key === 'name'"
          :value="record.column.name"
          :aria-label="`第 ${record.index + 1} 个追加字段的名称`"
          :maxlength="63"
          placeholder="请输入字段名称"
          @update:value="patch(record.index, { name: $event })"
        />
        <Input
          v-else-if="column.key === 'description'"
          :value="record.column.description"
          :aria-label="`第 ${record.index + 1} 个追加字段的描述`"
          placeholder="请输入字段描述"
          :maxlength="1000"
          @update:value="patch(record.index, { description: $event })"
        />
        <InputNumber
          v-else-if="column.key === 'length'"
          :disabled="record.column.type !== 'DECIMAL' && (record.column.type !== 'STRING' || product === 'CLICKHOUSE')"
          :value="record.column.length"
          :aria-label="`第 ${record.index + 1} 个追加字段的属性长度`"
          :placeholder="record.column.type === 'STRING' && product !== 'CLICKHOUSE' ? '255' : '属性长度'"
          :min="1"
          :max="record.column.type === 'DECIMAL' ? 38 : 65533"
          :precision="0"
          @update:value="patch(record.index, { length: $event == null ? undefined : Number($event) })"
        />
        <InputNumber
          v-else-if="column.key === 'scale'"
          :disabled="record.column.type !== 'DECIMAL'"
          :value="record.column.scale"
          :aria-label="`第 ${record.index + 1} 个追加字段的小数位`"
          placeholder="小数位"
          :min="0"
          :max="record.column.length ?? 18"
          :precision="0"
          @update:value="patch(record.index, { scale: $event == null ? undefined : Number($event) })"
        />
        <Select
          v-else-if="column.key === 'type'"
          :value="record.column.type"
          :aria-label="`第 ${record.index + 1} 个追加字段的数据类型`"
          :options="appendColumnTypes"
          @update:value="setType(record.index, $event)"
        />
        <Select
          v-else-if="record.column.type === 'BOOLEAN'"
          :value="record.column.value"
          :aria-label="`第 ${record.index + 1} 个追加字段的默认值`"
          :options="booleanValues"
          @update:value="patch(record.index, { value: String($event) })"
        />
        <Input
          v-else
          :value="record.column.value"
          :aria-label="`第 ${record.index + 1} 个追加字段的默认值`"
          placeholder="请输入默认值"
          :maxlength="2000"
          @update:value="patch(record.index, { value: $event })"
        />
      </template>
    </Table>
  </section>
</template>
