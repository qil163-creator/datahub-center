<script setup lang="ts">
import type { FullSyncAppendColumn } from '#/api/dataforge/fullsync';

import { computed, toRaw } from 'vue';

import { IconifyIcon } from '@vben/icons';

import { Button, Input, Select, Table } from 'antdv-next';

import { ACTION_ICON } from '#/components/table-action/icons';

import { appendColumnTypes } from './append-columns';

const props = defineProps<{ columns: FullSyncAppendColumn[]; readonly?: boolean }>();
const emit = defineEmits<{ 'update:columns': [columns: FullSyncAppendColumn[]] }>();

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
  { key: 'type', title: '数据类型', width: 155 },
  { key: 'value', title: '默认值' },
  ...(props.readonly ? [] : [{ key: 'actions', title: '操作', width: 84 }]),
]);
const booleanValues = [{ value: 'true' }, { value: 'false' }];

function add() {
  if (!props.readonly && props.columns.length < 100) {
    emit('update:columns', [...props.columns, { name: '', type: 'STRING', value: '' }]);
  }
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
  patch(index, { type, value: type === 'BOOLEAN' ? 'false' : type === 'INTEGER' ? '0' : '' });
}

function remove(index: number) {
  if (!props.readonly) emit('update:columns', props.columns.filter((_, position) => position !== index));
}
</script>

<template>
  <section class="fsm-append-area">
    <h2 class="fsm-heading">追加字段</h2>
    <p class="mb-4 mt-2">自动建目标表时，将在原表基础上追加以下字段：</p>
    <Button v-if="!readonly" class="mb-3" :disabled="columns.length >= 100" @click="add">
      <template #icon><IconifyIcon icon="lucide:plus" /></template>
      新增
    </Button>
    <Table
      class="fsm-table fsm-rows-table"
      :columns="tableColumns"
      :data-source="rows"
      :pagination="false"
      :scroll="{ x: 640, y: '100%' }"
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
        <template v-else-if="readonly && (column.key === 'name' || column.key === 'type' || column.key === 'value')">
          {{ record.column[column.key] }}
        </template>
        <Input
          v-else-if="column.key === 'name'"
          :value="record.column.name"
          :aria-label="`第 ${record.index + 1} 个追加字段的名称`"
          :maxlength="63"
          placeholder="请输入字段名称"
          @update:value="patch(record.index, { name: $event })"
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
          @update:value="patch(record.index, { value: $event })"
        />
      </template>
      <template #emptyText><div class="fsm-empty">暂无数据</div></template>
    </Table>
  </section>
</template>
