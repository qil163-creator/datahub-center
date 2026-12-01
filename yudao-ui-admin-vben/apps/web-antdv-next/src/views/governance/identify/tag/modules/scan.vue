<script lang="ts" setup>
import type { SafetyIdentifyApi } from '#/api/governance/identify';

import { ref } from 'vue';

import { useVbenModal } from '@vben/common-ui';

import { message, Select } from 'antdv-next';

import {
  getTagSources,
  getTagTables,
  triggerSafetyScan,
} from '#/api/governance/identify';

defineOptions({ name: 'SafetyScanModal' });

const emit = defineEmits<{ (e: 'success'): void }>();

const databases = ref<SafetyIdentifyApi.Option[]>([]);
const tables = ref<string[]>([]);
const tablesLoading = ref(false);
const databaseId = ref<SafetyIdentifyApi.Id>();
const tableNames = ref<string[]>([]);

function databaseOptions() {
  return databases.value.map((db) => ({ label: db.value, value: db.key }));
}

function tableOptions() {
  return tables.value.map((table) => ({
    label: table,
    value: table,
  }));
}

let tableRequest = 0;
let openRequest = 0;
async function handleDatabaseChange(value: SafetyIdentifyApi.Id | undefined) {
  const request = ++tableRequest;
  tablesLoading.value = false;
  tableNames.value = [];
  tables.value = [];
  if (!value) {
    return;
  }
  tablesLoading.value = true;
  try {
    const result = await getTagTables(value);
    if (request === tableRequest) tables.value = result;
  } finally {
    if (request === tableRequest) tablesLoading.value = false;
  }
}

const [ModalComponent, modalApi] = useVbenModal({
  class: 'w-[800px]',
  async onConfirm() {
    if (!databaseId.value) {
      message.error('请选择要扫描的数据源');
      return;
    }
    modalApi.lock();
    try {
      await triggerSafetyScan({
        databaseId: databaseId.value,
        tableNames: tableNames.value.length > 0 ? tableNames.value : undefined,
      });
      await modalApi.close();
      emit('success');
      message.success('扫描已提交，完成后可在「扫描记录」中查看结果');
    } finally {
      modalApi.unlock();
    }
  },
  async onOpenChange(isOpen: boolean) {
    const request = ++openRequest;
    if (!isOpen) {
      tableRequest++;
      tablesLoading.value = false;
      databaseId.value = undefined;
      tableNames.value = [];
      tables.value = [];
      return;
    }
    const result = await getTagSources();
    if (request === openRequest) databases.value = result;
  },
});
</script>

<template>
  <ModalComponent title="执行敏感数据扫描">
    <div
      class="scan-form governance-modal-form governance-form-item-horizontal"
    >
      <div class="form-item">
        <label class="form-item__label form-item__label--required">数据源</label>
        <Select
          v-model:value="databaseId"
          :options="databaseOptions()"
          allow-clear
          show-search
          option-filter-prop="label"
          class="w-full"
          placeholder="选择要扫描的数据源"
          @change="handleDatabaseChange"
        />
      </div>
      <div class="form-item">
        <label class="form-item__label">扫描表范围</label>
        <Select
          v-model:value="tableNames"
          :options="tableOptions()"
          :loading="tablesLoading"
          allow-clear
          mode="multiple"
          option-filter-prop="label"
          class="w-full"
          placeholder="留空表示扫描该数据源下全部表"
        />
        <div class="form-item__tip">
          将按启用中的识别规则匹配字段名/注释/采样数据，命中字段生成"待确认"打标
        </div>
      </div>
    </div>
  </ModalComponent>
</template>

<style lang="scss" scoped>
@import '../../../common/custom-modal-form.css';
</style>
