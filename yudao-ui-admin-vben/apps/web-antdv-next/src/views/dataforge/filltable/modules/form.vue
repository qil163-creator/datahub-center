<script lang="ts" setup>
import type { DataforgeFillTableApi } from '#/api/dataforge/filltable';

import { computed, ref } from 'vue';

import { useVbenModal } from '@vben/common-ui';

import { message } from 'antdv-next';

import { getDatabaseSimpleList } from '#/api/dataforge/database';
import {
  createFillTable,
  getFillOdsTarget,
  getFillTable,
  getFillTableColumnList,
  updateFillTable,
} from '#/api/dataforge/filltable';
import { $t } from '#/locales';
import {
  DATAFORGE_FORM_MODAL_CLASS,
  useDataforgeForm,
} from '#/views/dataforge/common/form-layout';

import {
  businessKeyOptions,
  rollupGroupOptions,
  toFillTableFormValues,
  toFillTableSaveData,
  useFormSchema,
} from '../data';

defineOptions({ name: 'DataforgeFillTableForm' });

const emit = defineEmits(['success']);

const editingId = ref<number>();
const getTitle = computed(() =>
  editingId.value
    ? $t('ui.actionTitle.edit', ['填报表'])
    : $t('ui.actionTitle.create', ['填报表']),
);

const [Form, formApi] = useDataforgeForm({
  schema: useFormSchema(),
});

let openRequest = 0;

async function setBusinessKeyOptions(
  options: { label: string; value: string }[],
  groupOptions: { label: string; value: string }[] = [],
) {
  await formApi.updateSchema([
    { componentProps: { options }, fieldName: 'businessKeyList' },
    { componentProps: { options: groupOptions }, fieldName: 'rollupGroupList' },
  ]);
}

const [Modal, modalApi] = useVbenModal({
  async onConfirm() {
    const { valid } = await formApi.validate();
    if (!valid) {
      return;
    }
    modalApi.lock();
    try {
      const values = toFillTableSaveData(
        (await formApi.getValues()) as DataforgeFillTableApi.FillTable,
      );
      await (editingId.value
        ? updateFillTable(values)
        : createFillTable(values));
      await modalApi.close();
      emit('success');
      message.success($t('ui.actionMessage.operationSuccess'));
    } finally {
      modalApi.unlock();
    }
  },
  async onOpenChange(isOpen: boolean) {
    const request = ++openRequest;
    if (!isOpen) {
      editingId.value = undefined;
      await formApi.reset();
      return;
    }
    await formApi.reset();
    await setBusinessKeyOptions([]);
    const data = modalApi.getData() as
      | DataforgeFillTableApi.FillTable
      | undefined;
    modalApi.lock();
    try {
      if (data?.id) {
        const [detail, columns] = await Promise.all([
          getFillTable(data.id),
          getFillTableColumnList(data.id),
        ]);
        if (request !== openRequest) return;
        const ods = detail.tableEngName?.startsWith('ods_') ?? false;
        const databases = ods ? [] : await getDatabaseSimpleList();
        const targets = databases.map((item) => ({
          label: item.name ?? String(item.id),
          value: item.id,
        }));
        if (request !== openRequest) return;
        if (detail.databaseId != null && !targets.some((target) => target.value === detail.databaseId)) {
          targets.push({ value: detail.databaseId, label: detail.databaseName ?? String(detail.databaseId) });
        }
        editingId.value = detail.id;
        await formApi.updateSchema([
          { fieldName: 'databaseId', componentProps: { disabled: ods, options: targets, showSearch: true, optionFilterProp: 'label' } },
          { fieldName: 'tableEngName', componentProps: { prefix: '', maxlength: 64, placeholder: '物理表英文名' } },
        ]);
        await setBusinessKeyOptions(businessKeyOptions(columns), rollupGroupOptions(columns));
        if (request === openRequest) await formApi.setValues(toFillTableFormValues(detail));
      } else {
        editingId.value = undefined;
        const target = await getFillOdsTarget();
        if (request !== openRequest) return;
        await formApi.updateSchema([
          { fieldName: 'databaseId', componentProps: { disabled: true, options: [{ value: target.id, label: target.name }] } },
          { fieldName: 'tableEngName', componentProps: { prefix: 'ods_', maxlength: 59, placeholder: '如 student_info' } },
        ]);
        if (request === openRequest) await formApi.setValues({ databaseId: target.id });
      }
    } catch {
      if (request !== openRequest) return;
      await modalApi.close();
    } finally {
      if (request === openRequest) modalApi.unlock();
    }
  },
});
</script>

<template>
  <Modal :title="getTitle" :class="DATAFORGE_FORM_MODAL_CLASS">
    <Form class="mx-4" />
  </Modal>
</template>
