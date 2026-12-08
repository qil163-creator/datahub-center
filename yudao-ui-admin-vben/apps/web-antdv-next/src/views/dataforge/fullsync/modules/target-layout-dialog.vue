<script setup lang="ts">
import type { FoundationDatabaseApi } from '#/api/dataforge/database';
import type { FullSyncTableProperties, Id } from '#/api/dataforge/fullsync';

import { computed, onMounted, ref } from 'vue';

import { Alert, Button, Modal, Spin } from 'antdv-next';

import { getDatabaseTableMeta } from '#/api/dataforge/fullsync';
import { useObjectRequest } from '#/hooks/use-object-request';

import TargetLayoutFields from './target-layout-fields.vue';

type Layout = Pick<FullSyncTableProperties, 'bucketColumn' | 'bucketCount' | 'partitionColumn'>;
const props = defineProps<{
  databaseId: Id;
  initial: Layout;
  kind: 'bucket' | 'partition';
  product: string;
  sources: string[];
}>();
const emit = defineEmits<{ apply: [layout: Layout]; cancel: [] }>();
const request = useObjectRequest(() => props.databaseId);
const draft = ref({ ...props.initial });
const columns = ref<string[]>([]);
const loading = ref(true);
const failed = ref(false);
const partition = computed(() => props.kind === 'partition');
const canApply = computed(() => {
  if (loading.value || failed.value) return false;
  const column = partition.value ? draft.value.partitionColumn : draft.value.bucketColumn;
  if (!column) return true;
  const count = draft.value.bucketCount ?? 8;
  return columns.value.includes(column) && (partition.value || (Number.isInteger(count) && count >= 1 && count <= 1024));
});
function eligible(column: FoundationDatabaseApi.DatabaseTableColumn) {
  const type = (column.fieldTypeName ?? '').toUpperCase().trim().replace(/\(\d+\)/g, '').trim();
  if (partition.value) {
    return column.nullable === false && /^(DATE|DATEV2|DATE32|DATETIME|DATETIME2|DATETIMEV2|DATETIME64|TIMESTAMP|TIMESTAMP WITHOUT TIME ZONE)$/.test(type);
  }
  return /^(TINYINT|SMALLINT|MEDIUMINT|INTEGER|U?INT(?:2|4|8|16|32|64)?|BIGINT|(?:SMALL|BIG)?SERIAL[248]?|N?VARCHAR2?|CHARACTER VARYING|DATE|DATE32|DATEV2)( UNSIGNED)?$/.test(type);
}
async function loadColumns() {
  const current = request.begin();
  loading.value = true;
  failed.value = false;
  let common: string[] | undefined;
  try {
    // 批量编辑只展示各来源表共有的可用字段，限制同时读取的表数。
    for (let index = 0; index < props.sources.length; index += 4) {
      const metas = await Promise.all(props.sources.slice(index, index + 4)
        .map((source) => getDatabaseTableMeta(props.databaseId, source)));
      if (!current()) return;
      for (const meta of metas) {
        const names = (meta.columns ?? []).filter(eligible).map((column) => column.fieldName);
        common = common ? common.filter((column) => names.includes(column)) : names;
      }
      if (!common?.length) break;
    }
    columns.value = common ?? [];
  } catch {
    if (current()) failed.value = true;
  } finally {
    if (current()) loading.value = false;
  }
}
function apply() {
  if (!canApply.value) return;
  emit('apply', partition.value
    ? { partitionColumn: draft.value.partitionColumn }
    : {
        bucketColumn: draft.value.bucketColumn,
        bucketCount: draft.value.bucketColumn ? draft.value.bucketCount ?? 8 : undefined,
      });
}
onMounted(loadColumns);
</script>

<template>
  <Modal
    open
    centered
    class="fsm-dialog"
    :width="540"
    :title="partition ? '目标表分区设置' : '目标表分桶设置'"
    ok-text="确定"
    cancel-text="取消"
    :ok-button-props="{ disabled: !canApply }"
    @ok="apply"
    @cancel="emit('cancel')"
  >
    <Alert v-if="failed" type="error" show-icon title="来源表字段加载失败">
      <template #action><Button size="small" @click="loadColumns">重试</Button></template>
    </Alert>
    <Spin v-else :spinning="loading">
      <TargetLayoutFields
        v-model:partition-column="draft.partitionColumn"
        v-model:bucket-column="draft.bucketColumn"
        v-model:bucket-count="draft.bucketCount"
        :product="product"
        :kind="kind"
        :columns="columns"
      />
    </Spin>
  </Modal>
</template>
