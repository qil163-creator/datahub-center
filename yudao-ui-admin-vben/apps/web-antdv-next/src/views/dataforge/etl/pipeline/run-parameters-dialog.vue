<script lang="ts" setup>
import type { DataforgeEtlApi } from '#/api/dataforge/etl';

import { computed, onBeforeUnmount, ref, watch } from 'vue';

import { useAccessStore, useUserStore } from '@vben/stores';

import {
  Alert,
  Checkbox,
  Descriptions,
  DescriptionsItem,
  Input,
  Modal,
  Select,
  Spin,
  Table,
} from 'antdv-next';

import { getEtlRunParameters } from '#/api/dataforge/etl';

import { parameterConstraintText, resolveParameterValues } from './parameters';

type Selection = {
  expectedDefinitionRevision?: number;
  parameters: Record<string, string>;
};
const access = useAccessStore();
const user = useUserStore();
const owner = () =>
  JSON.stringify([
    access.accessToken,
    access.refreshToken,
    user.userInfo?.userId,
  ]);
const visible = ref(false);
const loading = ref(false);
const definitions = ref<DataforgeEtlApi.ParamItem[]>([]);
const values = ref<Record<string, string>>({});
const supplied = ref<Record<string, boolean>>({});
const source = ref('');
const errors = ref<string[]>([]);
const rows = computed(() =>
  definitions.value.map((item, index) => ({
    ...item,
    rowKey: item.name || `#${index}`,
  })),
);
const columns = computed(() => [
  { title: '参数', key: 'name' },
  { title: '类型与约束', key: 'constraint' },
  { title: '默认值', key: 'defaultValue' },
  ...(definitions.value.some((item) => item.description)
    ? [{ title: '说明', key: 'description' }]
    : []),
  { title: '本次提供', key: 'supplied', width: 90, align: 'center' as const },
  { title: '参数值', key: 'value', width: 240 },
]);
function setSupplied(name: string | undefined, value: boolean) {
  if (name) supplied.value[name] = value;
}
function asItem(record: unknown) {
  return record as DataforgeEtlApi.ParamItem;
}
function defaultText(item: DataforgeEtlApi.ParamItem) {
  if (item.defaultValue === undefined || item.defaultValue === null)
    return '--';
  return item.defaultValue === '' ? '（空字符串）' : String(item.defaultValue);
}
let revision: number | undefined;
let sequence = 0;
let done: ((value: Selection | undefined) => void) | undefined;
function close() {
  ++sequence;
  visible.value = false;
  loading.value = false;
  definitions.value = [];
  values.value = {};
  supplied.value = {};
  errors.value = [];
  source.value = '';
  revision = undefined;
  const resolve = done;
  done = undefined;
  resolve?.(undefined);
}
function initialize(items: DataforgeEtlApi.ParamItem[]) {
  definitions.value = items;
  values.value = Object.fromEntries(
    items.filter((item) => item.name).map((item) => [item.name!, '']),
  );
  supplied.value = Object.fromEntries(
    items
      .filter((item) => item.name)
      .map((item) => [
        item.name!,
        item.required === true &&
          (item.defaultValue === undefined || item.defaultValue === null),
      ]),
  );
  if (items.length === 0) confirm();
}
function open(pipelineId: DataforgeEtlApi.Id): Promise<Selection | undefined> {
  close();
  visible.value = true;
  loading.value = true;
  const current = sequence;
  const context = owner();
  const pending = new Promise<Selection | undefined>((resolve) => {
    done = resolve;
  });
  void getEtlRunParameters(pipelineId)
    .then((result) => {
      if (current !== sequence || !visible.value || context !== owner()) return;
      revision = result.definitionRevision;
      source.value = `${result.published ? '已发布版本' : '当前已保存草稿'} · 参数定义修订 ${result.definitionRevision}`;
      loading.value = false;
      initialize(result.parameters);
    })
    .catch(() => {
      if (current !== sequence || !visible.value) return;
      loading.value = false;
    });
  return pending;
}
function openPreview(
  items: DataforgeEtlApi.ParamItem[],
): Promise<Selection | undefined> {
  close();
  visible.value = true;
  source.value = '当前画布参数，仅用于本次样本预览';
  const pending = new Promise<Selection | undefined>((resolve) => {
    done = resolve;
  });
  initialize(JSON.parse(JSON.stringify(items)));
  return pending;
}
function confirm() {
  if (loading.value || !done || (!source.value && revision === undefined))
    return;
  const provided = Object.fromEntries(
    Object.entries(supplied.value)
      .filter(([, enabled]) => enabled)
      .map(([name]) => [name, values.value[name] ?? '']),
  );
  const result = resolveParameterValues(definitions.value, provided);
  errors.value = result.issues;
  if (result.issues.length > 0) return;
  const selection = {
    expectedDefinitionRevision: revision,
    parameters: result.parameters,
  };
  const resolve = done;
  done = undefined;
  close();
  resolve(selection);
}
watch(owner, close, { flush: 'sync' });
onBeforeUnmount(close);
defineExpose({ open, openPreview, close });
</script>
<template>
  <Modal
    :open="visible"
    title="运行参数"
    width="960px"
    :confirm-loading="loading"
    destroy-on-hidden
    @ok="confirm"
    @cancel="close"
  >
    <Spin :spinning="loading">
      <Descriptions
        v-if="source"
        bordered
        size="small"
        class="mb-3"
        :column="1"
        :styles="{ label: { width: '110px' } }"
      >
        <DescriptionsItem label="参数来源">{{ source }}</DescriptionsItem>
      </Descriptions>
      <Table
        size="small"
        row-key="rowKey"
        :columns="columns"
        :data-source="rows"
        :pagination="false"
        :scroll="{ x: 'max-content' }"
      >
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'name'">
            {{ asItem(record).name }}
          </template>
          <template v-else-if="column.key === 'constraint'">
            {{ parameterConstraintText(asItem(record)) }}
          </template>
          <template v-else-if="column.key === 'defaultValue'">
            {{ defaultText(asItem(record)) }}
          </template>
          <template v-else-if="column.key === 'description'">
            {{ asItem(record).description || '--' }}
          </template>
          <template v-else-if="column.key === 'supplied'">
            <Checkbox
              v-if="record.name"
              :checked="supplied[record.name]"
              aria-label="本次提供"
              @update:checked="(value) => setSupplied(record.name, value)"
            />
          </template>
          <template v-else-if="column.key === 'value'">
            <template v-if="record.name && supplied[record.name]">
              <Select
                v-if="record.type === 'BOOLEAN'"
                v-model:value="values[record.name]"
                class="w-full"
                :options="[
                  { label: 'true', value: 'true' },
                  { label: 'false', value: 'false' },
                ]"
                placeholder="请选择布尔值"
              />
              <Input
                v-else
                v-model:value="values[record.name]"
                :maxlength="4096"
                placeholder="原样字符串，不做浮点转换"
              />
            </template>
          </template>
        </template>
      </Table>
      <Alert
        v-if="errors.length"
        class="mt-3"
        type="error"
        :message="errors.join('；')"
      />
    </Spin>
  </Modal>
</template>
