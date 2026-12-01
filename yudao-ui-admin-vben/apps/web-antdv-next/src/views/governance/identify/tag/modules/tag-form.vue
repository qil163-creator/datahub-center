<script lang="ts" setup>
import type { SafetyIdentifyApi } from '#/api/governance/identify';

import { reactive, ref } from 'vue';

import { useVbenModal } from '@vben/common-ui';

import { message, Select, TextArea } from 'antdv-next';

import {
  createFieldTag,
  getTagClassifications,
  getTagColumns,
  getTagSources,
  getTagTables,
} from '#/api/governance/identify';

defineOptions({ name: 'SafetyFieldTagForm' });

const emit = defineEmits<{ (e: 'success'): void }>();

const model = reactive<SafetyIdentifyApi.FieldTag>({});
const databases = ref<SafetyIdentifyApi.Option[]>([]);
const tables = ref<string[]>([]);
const columns = ref<SafetyIdentifyApi.Column[]>([]);
const categories = ref<SafetyIdentifyApi.Option[]>([]);
const levels = ref<SafetyIdentifyApi.Option[]>([]);
const tablesLoading = ref(false);
const columnsLoading = ref(false);

function databaseOptions() {
  return databases.value.map((db) => ({ label: db.value, value: db.key }));
}

function tableOptions() {
  return tables.value.map((table) => ({
    label: table,
    value: table,
  }));
}

function columnOptions() {
  return columns.value.map((column) => ({
    label: column.typeName
      ? `${column.columnName}（${column.typeName}）`
      : column.columnName,
    value: column.columnName,
  }));
}

function categoryOptions() {
  return categories.value.map((item) => ({
    label: item.value,
    value: item.key,
  }));
}

function levelOptions() {
  return levels.value.map((item) => ({
    label: item.value,
    value: item.key,
  }));
}

let sourceRequest = 0;
let tableRequest = 0;
let formRequest = 0;

function resetModel() {
  formRequest++;
  sourceRequest++;
  tableRequest++;
  tablesLoading.value = false;
  columnsLoading.value = false;
  databases.value = [];
  categories.value = [];
  levels.value = [];
  Object.assign(model, {
    id: undefined,
    databaseId: undefined,
    tableName: undefined,
    columnName: undefined,
    categoryId: undefined,
    categoryName: undefined,
    levelId: undefined,
    levelName: undefined,
    levelColor: undefined,
    identifyRuleId: undefined,
    scanRunId: undefined,
    source: undefined,
    tagStatus: undefined,
    hitDesc: undefined,
    confirmTime: undefined,
    remark: undefined,
    createTime: undefined,
  });
  tables.value = [];
  columns.value = [];
}

async function handleDatabaseChange(value: SafetyIdentifyApi.Id | undefined) {
  const request = ++sourceRequest;
  tableRequest++;
  columnsLoading.value = false;
  tablesLoading.value = false;
  model.tableName = undefined;
  model.columnName = undefined;
  tables.value = [];
  columns.value = [];
  if (!value) {
    return;
  }
  tablesLoading.value = true;
  try {
    const result = await getTagTables(value);
    if (request === sourceRequest) tables.value = result ?? [];
  } finally {
    if (request === sourceRequest) tablesLoading.value = false;
  }
}

async function handleTableChange(value: string | undefined) {
  const request = ++tableRequest;
  columnsLoading.value = false;
  model.columnName = undefined;
  columns.value = [];
  if (!model.databaseId || !value) {
    return;
  }
  columnsLoading.value = true;
  try {
    const result = await getTagColumns(model.databaseId, value);
    if (request === tableRequest) columns.value = result ?? [];
  } finally {
    if (request === tableRequest) columnsLoading.value = false;
  }
}

const [ModalComponent, modalApi] = useVbenModal({
  class: 'w-[800px]',
  async onConfirm() {
    if (!model.databaseId || !model.tableName || !model.columnName) {
      message.error('请选择数据源、表和字段');
      return;
    }
    if (!model.categoryId) {
      message.error('请选择数据分类');
      return;
    }
    modalApi.lock();
    try {
      await createFieldTag({ ...model });
      await modalApi.close();
      emit('success');
      message.success('打标已确认，请查看列表中的元数据回写状态');
    } finally {
      modalApi.unlock();
    }
  },
  async onOpenChange(isOpen: boolean) {
    if (!isOpen) {
      resetModel();
      return;
    }
    resetModel();
    const request = formRequest;
    const [databaseList, options] = await Promise.all([
      getTagSources(),
      getTagClassifications(),
    ]);
    if (request !== formRequest) return;
    databases.value = databaseList;
    categories.value = options.categories;
    levels.value = options.levels;
  },
});
</script>

<template>
  <ModalComponent title="人工打标">
    <div class="tag-form governance-modal-form governance-form-item-horizontal">
      <div class="form-item">
        <label class="form-item__label form-item__label--required">数据源</label>
        <Select
          v-model:value="model.databaseId"
          :options="databaseOptions()"
          allow-clear
          show-search
          option-filter-prop="label"
          class="w-full"
          placeholder="请选择数据源"
          @change="handleDatabaseChange"
        />
      </div>
      <div class="form-item">
        <label class="form-item__label form-item__label--required">数据表</label>
        <Select
          v-model:value="model.tableName"
          :options="tableOptions()"
          :loading="tablesLoading"
          allow-clear
          show-search
          option-filter-prop="label"
          class="w-full"
          placeholder="请选择数据表"
          @change="handleTableChange"
        />
      </div>
      <div class="form-item">
        <label class="form-item__label form-item__label--required">字段</label>
        <Select
          v-model:value="model.columnName"
          :options="columnOptions()"
          :loading="columnsLoading"
          allow-clear
          show-search
          option-filter-prop="label"
          class="w-full"
          placeholder="请选择字段"
        />
      </div>
      <div class="form-item">
        <label class="form-item__label form-item__label--required">
          数据分类
        </label>
        <Select
          v-model:value="model.categoryId"
          :options="categoryOptions()"
          allow-clear
          show-search
          option-filter-prop="label"
          class="w-full"
          placeholder="请选择数据分类"
        />
      </div>
      <div class="form-item">
        <label class="form-item__label">数据分级</label>
        <Select
          v-model:value="model.levelId"
          :options="levelOptions()"
          allow-clear
          class="w-full"
          placeholder="留空取分类上配置的分级"
        />
      </div>
      <div class="form-item">
        <label class="form-item__label">备注</label>
        <TextArea v-model:value="model.remark" :rows="2" placeholder="选填" />
      </div>
      <div class="form-item__tip">
        元数据尚未采集时，标签会保留为待回写。采集完成后可在列表中重试。
      </div>
    </div>
  </ModalComponent>
</template>

<style lang="scss" scoped>
@import '../../../common/custom-modal-form.css';
</style>
