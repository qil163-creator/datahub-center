<script setup lang="ts">
import type { TargetLayout } from './target-layout-rules';

import type { FoundationDatabaseApi } from '#/api/dataforge/database';
import type { Id } from '#/api/dataforge/fullsync';

import { computed, onMounted, ref } from 'vue';

import { Alert, Button, Modal, Spin } from 'antdv-next';

import { getDatabaseTableMeta } from '#/api/dataforge/fullsync';
import { useObjectRequest } from '#/hooks/use-object-request';
import TableInputSqlEditor from '#/views/dataforge/integration/modules/table-input-sql-editor.vue';

import TargetLayoutFields from './target-layout-fields.vue';
import { formatBucketRule, formatPartitionRule, parseTargetLayout } from './target-layout-rules';

const props = defineProps<{
  databaseId: Id;
  initial: TargetLayout;
  kind: 'bucket' | 'partition';
  product: string;
  sources: string[];
}>();
const emit = defineEmits<{ apply: [layout: TargetLayout]; cancel: [] }>();
const request = useObjectRequest(() => props.databaseId);
const partition = computed(() => props.kind === 'partition');
const title = computed(() => partition.value ? '目标表分区设置' : '目标表分桶设置');
const sql = ref((partition.value ? formatPartitionRule : formatBucketRule)(props.initial, props.product));
const choosingFields = ref(false);
const fields = ref<TargetLayout>({});
const columns = ref<string[]>([]);
const loading = ref(true);
const failed = ref(false);
const parsed = computed(() => {
  try {
    return { layout: parseTargetLayout(sql.value, props.kind, props.product, columns.value) };
  } catch (error) {
    return { error: error instanceof Error ? error.message : '规则无效' };
  }
});
const example = computed(() => {
  const [first, second] = columns.value;
  if (!first) return '';
  if (!partition.value) return formatBucketRule({
    bucketColumns: second ? [first, second] : [first], bucketCount: 3,
  }, props.product);
  const layout: TargetLayout = { partitionColumn: first };
  if (props.product !== 'CLICKHOUSE') layout.partitionRanges = [
    { name: 'p202501', lessThan: '2025-01-01' },
    { name: 'p202502', lessThan: '2025-02-01' },
    { name: 'pmax', lessThan: 'MAXVALUE' },
  ];
  return formatPartitionRule(layout, props.product);
});
function eligible(column: FoundationDatabaseApi.DatabaseTableColumn) {
  if (!/^[A-Za-z_]\w{0,62}$/.test(column.fieldName)) return false;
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
  if (!loading.value && !failed.value && parsed.value.layout) emit('apply', parsed.value.layout);
}
function chooseFields() {
  fields.value = { ...parsed.value.layout };
  choosingFields.value = true;
}
function useFields() {
  const layout = partition.value
    ? { partitionColumn: fields.value.partitionColumn }
    : { bucketColumn: fields.value.bucketColumn, bucketCount: fields.value.bucketCount };
  sql.value = (partition.value ? formatPartitionRule : formatBucketRule)(layout, props.product);
  choosingFields.value = false;
}
onMounted(loadColumns);
</script>

<template>
  <Modal
    open
    centered
    class="fsm-dialog"
    :width="800"
    :title="title"
    @cancel="emit('cancel')"
  >
    <Alert v-if="failed" type="error" show-icon title="来源表字段加载失败">
      <template #action><Button size="small" @click="loadColumns">重试</Button></template>
    </Alert>
    <Spin v-else :spinning="loading">
      <TableInputSqlEditor
        v-model="sql"
        height="min(55dvh, 540px)"
        :aria-label="title"
        :placeholder="example || (partition ? '留空表示不分区' : '留空表示随机分桶')"
        :language="product === 'CLICKHOUSE' ? 'sql' : 'mysql'"
        render-validation-decorations="off"
      />
      <p v-if="!loading && parsed.error" class="fsm-layout-error" role="alert">{{ parsed.error }}</p>
      <div v-if="choosingFields" class="fsm-layout-fields">
        <TargetLayoutFields
          v-model:partition-column="fields.partitionColumn"
          v-model:bucket-column="fields.bucketColumn"
          v-model:bucket-count="fields.bucketCount"
          :product="product"
          :kind="kind"
          :columns="columns"
        />
        <Button @click="useFields">生成 SQL</Button>
      </div>
    </Spin>
    <template #footer>
      <div class="fsm-layout-footer">
        <Button v-if="columns.length && !choosingFields" type="link" @click="chooseFields">按字段生成</Button>
        <Button v-if="example && !sql.trim()" type="link" @click="sql = example">插入示例</Button>
        <span class="fsm-layout-spacer"></span>
        <Button @click="emit('cancel')">取消</Button>
        <Button type="primary" :disabled="loading || failed || !parsed.layout" @click="apply">确定</Button>
      </div>
    </template>
  </Modal>
</template>

<style scoped>
.fsm-layout-footer {
  display: flex;
  gap: 8px;
  align-items: center;
}

.fsm-layout-spacer {
  flex: 1;
}

.fsm-layout-fields {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  margin-top: 12px;
}

.fsm-layout-error {
  margin: 8px 0 0;
  color: #c45656;
}
</style>
