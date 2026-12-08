<script lang="ts" setup>
import type { DataforgeAccessApi } from '#/api/dataforge/access';

import { computed, ref, watch } from 'vue';

import { IconifyIcon } from '@vben/icons';

import {
  Alert,
  Button,
  Divider,
  Form,
  FormItem,
  Input,
  InputNumber,
  Modal,
  Select,
} from 'antdv-next';

import {
  copyDorisOptions,
  defaultDorisOptions,
  validateDorisOptions,
  validateDorisPartition,
} from './table-mapping';

const props = withDefaults(
  defineProps<{
    open: boolean;
    options?: DataforgeAccessApi.DorisOptions;
    section?: 'all' | 'distribution' | 'partition';
    title?: string;
  }>(),
  { options: undefined, section: 'all', title: 'Doris 建表配置' },
);
const emit = defineEmits<{
  save: [value: DataforgeAccessApi.DorisOptions];
  'update:open': [value: boolean];
}>();
const draft = ref(defaultDorisOptions());
const error = ref('');
const partitionColumnsInput = ref('');
const distributionColumnsInput = ref('');
const partitionKind = computed(() => draft.value.partition?.kind ?? 'NONE');
const showPartition = computed(() => props.section !== 'distribution');
const showDistribution = computed(
  () => props.section !== 'partition' || !props.options,
);

watch(
  () => props.open,
  (open) => {
    if (open) {
      draft.value = copyDorisOptions(props.options);
      partitionColumnsInput.value =
        draft.value.partition?.columns.join(', ') ?? '';
      distributionColumnsInput.value =
        draft.value.distributionColumns.join(', ');
      error.value = '';
    }
  },
  { immediate: true },
);

function changePartition(kind: unknown) {
  if (kind !== 'LIST' && kind !== 'NONE' && kind !== 'RANGE') return;
  if (kind === 'NONE') {
    draft.value.partition = undefined;
  } else {
    const previous = draft.value.partition;
    draft.value.partition = {
      kind,
      columns: previous?.columns ?? [],
      partitions:
        previous?.partitions.map((item) => ({
          ...item,
          values:
            kind === 'RANGE'
              ? [
                  item.values[0] ?? previous.columns.map(() => ''),
                  item.values[1] ?? previous.columns.map(() => ''),
                ]
              : item.values,
        })) ?? [],
    };
  }
  partitionColumnsInput.value = draft.value.partition?.columns.join(', ') ?? '';
}

function setPartitionColumns(text: string) {
  const partition = draft.value.partition;
  if (!partition) return;
  partition.columns = text
    .split(',')
    .map((column) => column.trim())
    .filter(Boolean);
  for (const item of partition.partitions) {
    item.values = item.values.map((tuple) =>
      partition.columns.map((_, index) => tuple[index] ?? ''),
    );
  }
}

function addPartition() {
  const partition = draft.value.partition;
  if (!partition) return;
  partition.partitions.push({
    name: '',
    values: Array.from({ length: partition.kind === 'RANGE' ? 2 : 1 }, () =>
      partition.columns.map(() => ''),
    ),
  });
}

function valuePlaceholder(column: string, tupleIndex: number) {
  if (draft.value.partition?.kind !== 'RANGE') return `${column} 枚举值`;
  return tupleIndex === 0
    ? `${column} 下界值`
    : `${column} 上界值，可填 MAXVALUE`;
}

function changeDistribution(value: unknown) {
  if (value !== 'HASH' && value !== 'RANDOM') return;
  draft.value.distributionType = value;
  if (value === 'RANDOM') {
    draft.value.distributionColumns = [];
    distributionColumnsInput.value = '';
  }
}

function setDistributionColumns(text: string) {
  draft.value.distributionColumns = text
    .split(',')
    .map((value) => value.trim())
    .filter(Boolean);
}

function save() {
  const options = copyDorisOptions(draft.value);
  if (options.bucketMode === 'AUTO') delete options.bucketCount;
  if (options.distributionType === 'RANDOM') options.distributionColumns = [];
  error.value =
    props.section === 'partition' && !showDistribution.value
      ? validateDorisPartition(options.partition)
      : validateDorisOptions(
          props.section === 'distribution'
            ? { ...options, partition: undefined }
            : options,
        );
  if (error.value) return;
  emit('save', options);
  emit('update:open', false);
}
</script>

<template>
  <Modal
    :open="open"
    :title="title"
    :width="900"
    :mask-closable="false"
    destroy-on-hidden
    ok-text="确定"
    cancel-text="取消"
    @cancel="emit('update:open', false)"
    @ok="save"
  >
    <div class="max-h-[65vh] overflow-y-auto py-2">
      <Alert
        v-if="error"
        class="mb-4"
        :message="error"
        type="error"
        show-icon
      />
      <Form
        layout="horizontal"
        :label-col="{ style: { width: '110px' } }"
        :wrapper-col="{ style: { flex: '1 1 0' } }"
      >
        <template v-if="showPartition">
          <Divider class="!mt-1" title-placement="start">目标表分区</Divider>
          <FormItem label="分区方式">
            <Select
              :value="partitionKind"
              aria-label="分区方式"
              :options="[
                { label: '不分区', value: 'NONE' },
                { label: 'RANGE 范围分区', value: 'RANGE' },
                { label: 'LIST 枚举分区', value: 'LIST' },
              ]"
              @update:value="changePartition"
            />
          </FormItem>
          <template v-if="draft.partition">
            <FormItem label="分区字段" required>
              <Input
                v-model:value="partitionColumnsInput"
                aria-label="分区字段"
                placeholder="目标字段名称，多列用英文逗号分隔"
                @update:value="setPartitionColumns"
              />
            </FormItem>
            <FormItem
              v-for="(partition, index) in draft.partition.partitions"
              :key="index"
              :label="`分区 ${index + 1}`"
              required
            >
              <div class="flex flex-col gap-2">
                <div class="flex items-center gap-2">
                  <Input
                    v-model:value="partition.name"
                    :aria-label="`分区 ${index + 1} 名称`"
                    placeholder="分区名称，如 p202601"
                  />
                  <Button
                    danger
                    @click="draft.partition.partitions.splice(index, 1)"
                  >
                    <template #icon>
                      <IconifyIcon icon="lucide:trash-2" />
                    </template>
                    删除分区
                  </Button>
                </div>
                <div
                  v-for="(tuple, tupleIndex) in partition.values"
                  :key="tupleIndex"
                  class="flex items-center gap-2"
                >
                  <span
                    v-if="draft.partition.kind === 'RANGE'"
                    class="w-16 shrink-0"
                  >
                    {{ tupleIndex === 0 ? '包含下界' : '不含上界' }}
                  </span>
                  <Input
                    v-for="(column, columnIndex) in draft.partition.columns"
                    :key="columnIndex"
                    v-model:value="tuple[columnIndex]"
                    :aria-label="`${partition.name || `分区 ${index + 1}`} ${column} 值 ${tupleIndex + 1}`"
                    :placeholder="valuePlaceholder(column, tupleIndex)"
                  />
                  <Button
                    v-if="draft.partition.kind === 'LIST'"
                    :disabled="partition.values.length === 1"
                    @click="partition.values.splice(tupleIndex, 1)"
                  >
                    <template #icon>
                      <IconifyIcon icon="lucide:minus" />
                    </template>
                    移除
                  </Button>
                </div>
                <div v-if="draft.partition.kind === 'LIST'">
                  <Button
                    size="small"
                    @click="
                      partition.values.push(
                        draft.partition.columns.map(() => ''),
                      )
                    "
                  >
                    <template #icon>
                      <IconifyIcon icon="lucide:plus" />
                    </template>
                    添加一组值
                  </Button>
                </div>
              </div>
            </FormItem>
            <FormItem label=" " :colon="false">
              <Button
                :disabled="!draft.partition.columns.length"
                @click="addPartition"
              >
                <template #icon><IconifyIcon icon="lucide:plus" /></template>
                添加分区
              </Button>
            </FormItem>
          </template>
        </template>
        <template v-if="showDistribution">
          <Divider :class="{ '!mt-1': !showPartition }" title-placement="start">
            目标表分桶与副本
          </Divider>
          <div class="grid grid-cols-2 gap-x-4">
            <FormItem label="分桶方式">
              <Select
                :value="draft.distributionType"
                aria-label="分桶方式"
                :options="[
                  { label: 'HASH 哈希分桶', value: 'HASH' },
                  { label: 'RANDOM 随机分桶（仅明细模型）', value: 'RANDOM' },
                ]"
                @update:value="changeDistribution"
              />
            </FormItem>
            <FormItem label="桶数方式">
              <Select
                v-model:value="draft.bucketMode"
                aria-label="桶数方式"
                :options="[
                  { label: '自动分桶', value: 'AUTO' },
                  { label: '固定桶数', value: 'FIXED' },
                ]"
              />
            </FormItem>
            <FormItem
              v-if="draft.distributionType === 'HASH'"
              class="col-span-2"
              label="分桶字段"
              required
            >
              <Input
                v-model:value="distributionColumnsInput"
                aria-label="分桶字段"
                placeholder="目标字段名称，多列用英文逗号分隔"
                @update:value="setDistributionColumns"
              />
            </FormItem>
            <FormItem v-if="draft.bucketMode === 'FIXED'" label="桶数" required>
              <InputNumber
                v-model:value="draft.bucketCount"
                :min="1"
                :precision="0"
                class="w-full"
                aria-label="桶数"
              />
            </FormItem>
            <FormItem label="副本数量" required>
              <InputNumber
                v-model:value="draft.replicationNum"
                :min="1"
                :precision="0"
                class="w-full"
                aria-label="副本数量"
              />
            </FormItem>
          </div>
        </template>
      </Form>
    </div>
  </Modal>
</template>
