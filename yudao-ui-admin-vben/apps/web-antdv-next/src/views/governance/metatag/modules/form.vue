<script lang="ts" setup>
import type { GovernanceMetaTagApi } from '#/api/governance/metatag';

import { computed, ref } from 'vue';

import { useVbenModal } from '@vben/common-ui';

import { message } from 'antdv-next';

import { useVbenForm } from '#/adapter/form';
import {
  createMetaTag,
  getMetaTag,
  updateMetaTag,
} from '#/api/governance/metatag';
import { useObjectRequest } from '#/hooks/use-object-request';
import { GOVERNANCE_MODAL_FORM } from '#/views/governance/common/form-layout';

import { useFormSchema } from '../data';

defineOptions({ name: 'GovernanceMetaTagForm' });

const emit = defineEmits<{ (e: 'success'): void }>();
const editingId = ref<GovernanceMetaTagApi.Id>();
const ready = ref(false);
const saving = ref(false);
const request = useObjectRequest(
  () => editingId.value,
  () => {
    ready.value = false;
    saving.value = false;
  },
);
const getTitle = computed(() =>
  editingId.value === undefined ? '新增元数据标签' : '编辑元数据标签',
);

const [Form, formApi] = useVbenForm({
  ...GOVERNANCE_MODAL_FORM,
  schema: useFormSchema(),
});

const [Modal, modalApi] = useVbenModal<GovernanceMetaTagApi.Tag>({
  async onConfirm() {
    if (!ready.value || saving.value) return;
    const current = request.begin();
    saving.value = true;
    modalApi.lock();
    try {
      const { valid } = await formApi.validate();
      if (!valid || !current()) return;
      const data = (await formApi.getValues()) as GovernanceMetaTagApi.Tag;
      if (!current()) return;
      await (editingId.value === undefined
        ? createMetaTag(data)
        : updateMetaTag({ ...data, id: editingId.value }));
      if (!current()) return;
      emit('success');
      message.success('保存成功');
      await modalApi.close();
    } finally {
      if (current()) {
        saving.value = false;
        modalApi.unlock();
      }
    }
  },
  async onOpenChange(isOpen: boolean) {
    ready.value = false;
    saving.value = false;
    const input = modalApi.getData();
    editingId.value = isOpen ? input?.id : undefined;
    const current = request.begin();
    if (!isOpen) {
      modalApi.unlock();
      await formApi.reset();
      return;
    }
    if (editingId.value === undefined) {
      ready.value = true;
      return;
    }
    modalApi.lock();
    try {
      const tag = await getMetaTag(editingId.value);
      if (!current() || String(tag.id) !== String(editingId.value)) return;
      await formApi.setValues(tag);
      if (current()) ready.value = true;
    } finally {
      if (current()) modalApi.unlock();
    }
  },
});
</script>

<template>
  <Modal :title="getTitle" :confirm-disabled="!ready" class="w-[800px]">
    <Form class="mx-4" />
  </Modal>
</template>
