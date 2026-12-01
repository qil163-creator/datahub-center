<script lang="ts" setup>
import type { GovernanceStandardTermApi } from '#/api/governance/standardterm';

import { computed, ref } from 'vue';

import { useVbenModal } from '@vben/common-ui';
import { CommonStatusEnum } from '@vben/constants';

import { message } from 'antdv-next';

import { useVbenForm } from '#/adapter/form';
import {
  createStandardTerm,
  getStandardTerm,
  updateStandardTerm,
} from '#/api/governance/standardterm';
import { useObjectRequest } from '#/hooks/use-object-request';
import { $t } from '#/locales';
import { GOVERNANCE_MODAL_FORM } from '#/views/governance/common/form-layout';

import { useFormSchema } from '../data';

const emit = defineEmits(['success']);
const editId = ref<GovernanceStandardTermApi.StandardTerm['id']>();
const ready = ref(false);
const saving = ref(false);
const identity = ref('closed');
const request = useObjectRequest(() => identity.value, () => {
  ready.value = false;
  saving.value = false;
});
const getTitle = computed(() => {
  return editId.value !== undefined
    ? $t('ui.actionTitle.edit', ['业务术语'])
    : $t('ui.actionTitle.create', ['业务术语']);
});

const [Form, formApi] = useVbenForm({
  ...GOVERNANCE_MODAL_FORM,
  schema: useFormSchema(),
});

const [Modal, modalApi] = useVbenModal({
  async onConfirm() {
    if (!ready.value || saving.value) return;
    const current = request.capture();
    const id = editId.value;
    saving.value = true;
    modalApi.lock();
    try {
      const { valid } = await formApi.validate();
      if (!valid || !current()) return;
      const values = (await formApi.getValues()) as GovernanceStandardTermApi.StandardTerm;
      if (!current()) return;
      const data = { ...values, id, termCategoryId: values.termCategoryId ?? null };
      if (id === undefined) {
        await createStandardTerm(data);
      } else {
        await updateStandardTerm(data);
      }
      if (!current()) return;
      await modalApi.close();
      emit('success');
      message.success($t('ui.actionMessage.operationSuccess'));
    } finally {
      if (current()) {
        saving.value = false;
        modalApi.unlock();
      }
    }
  },
  async onOpenChange(isOpen: boolean) {
    if (!isOpen) {
      identity.value = 'closed';
      request.begin();
      editId.value = undefined;
      modalApi.unlock();
      await formApi.reset();
      return;
    }
    const data = modalApi.getData() as GovernanceStandardTermApi.StandardTerm;
    editId.value = data?.id;
    identity.value = data?.id === undefined ? 'new' : String(data.id);
    ready.value = false;
    saving.value = false;
    const current = request.begin();
    if (editId.value === undefined) {
      await formApi.setValues({
        status: CommonStatusEnum.ENABLE,
        termCategoryId: data?.termCategoryId,
      });
      if (current()) ready.value = true;
      return;
    }
    modalApi.lock();
    try {
      const result = await getStandardTerm(editId.value);
      if (!current()) return;
      if (!result || String(result.id) !== identity.value) {
        message.warning('术语不存在，请刷新列表后重试');
        await modalApi.close();
        return;
      }
      await formApi.setValues({
        ...result,
        categoryId: result.categoryId === null || result.categoryId === undefined ? undefined : String(result.categoryId),
        termCategoryId: result.termCategoryId === null || result.termCategoryId === undefined ? undefined : String(result.termCategoryId),
      });
      if (current()) ready.value = true;
    } catch {
      if (current()) await modalApi.close();
    } finally {
      if (current()) modalApi.unlock();
    }
  },
});
</script>

<template>
  <Modal :confirm-disabled="!ready || saving" :title="getTitle" class="w-[800px]">
    <Form class="mx-4" />
  </Modal>
</template>
