<script setup lang="ts">
import { computed, useId } from 'vue';

import { InputNumber, Select } from 'antdv-next';

const props = defineProps<{
  bucketColumn?: string;
  bucketCount?: number;
  columns: string[];
  kind: 'bucket' | 'partition';
  partitionColumn?: string;
  product: string;
}>();
const emit = defineEmits<{
  'update:bucketColumn': [value?: string];
  'update:bucketCount': [value?: number];
  'update:partitionColumn': [value?: string];
}>();

const fieldId = useId();
const options = computed(() => props.columns.map((column) => ({ label: column, value: column })));
const isPartition = computed(() => props.kind === 'partition');
const label = computed(() => isPartition.value ? '按月分区字段' : '分桶字段');

function selectColumn(value: unknown) {
  const column = typeof value === 'string' ? value : undefined;
  if (column !== undefined && !props.columns.includes(column)) return;
  if (isPartition.value) {
    emit('update:partitionColumn', column);
    return;
  }
  emit('update:bucketColumn', column);
  if (!column) emit('update:bucketCount', undefined);
  else if (props.bucketCount == null) emit('update:bucketCount', 8);
}

function setBucketCount(value: unknown) {
  if (!props.bucketColumn) return;
  if (value == null) emit('update:bucketCount', undefined);
  else if (typeof value === 'number' && Number.isInteger(value) && value >= 1 && value <= 1024) {
    emit('update:bucketCount', value);
  }
}

function restoreDefaultBucketCount() {
  if (props.bucketColumn && props.bucketCount == null) emit('update:bucketCount', 8);
}
</script>

<template>
  <div class="fsm-mapping-fields">
    <label :for="fieldId">{{ label }}</label>
    <Select
      :id="fieldId"
      :value="isPartition ? partitionColumn : bucketColumn"
      :options="options"
      :placeholder="isPartition ? '不分区' : '随机分桶'"
      allow-clear
      show-search
      option-filter-prop="label"
      @update:value="selectColumn"
    />
    <template v-if="!isPartition && bucketColumn">
      <label :for="`${fieldId}-count`">分桶数量</label>
      <InputNumber
        :id="`${fieldId}-count`"
        :value="bucketCount"
        :min="1"
        :max="1024"
        :precision="0"
        class="w-full"
        placeholder="默认 8"
        @blur="restoreDefaultBucketCount"
        @update:value="setBucketCount"
      />
    </template>
  </div>
</template>
