<script lang="ts" setup>
import type { FoundationSystemSourceApi } from '#/api/dataforge/systemsource';
import type { SystemDeptApi } from '#/api/system/dept';
import type { SystemUserApi } from '#/api/system/user';

import { computed, ref } from 'vue';

import { useVbenModal } from '@vben/common-ui';
import { CommonStatusEnum } from '@vben/constants';

import { message } from 'antdv-next';

import { useVbenForm } from '#/adapter/form';
import {
  createSystemSource,
  getSystemSource,
  updateSystemSource,
} from '#/api/dataforge/systemsource';
import { getSimpleDeptList } from '#/api/system/dept';
import { getSimpleUserList } from '#/api/system/user';
import { useObjectRequest } from '#/hooks/use-object-request';
import { $t } from '#/locales';

import { useFormSchema } from '../data';
import {
  buildSourceDeptTree,
  getSourceOwnerInfo,
  getSourceOwnerOptions,
  toSourceId,
} from '../lookups';

const emit = defineEmits(['success']);
const loading = ref(true);
const formData = ref<FoundationSystemSourceApi.SystemSource>();
const deptList = ref<SystemDeptApi.Dept[]>([]);
const userList = ref<SystemUserApi.User[]>([]);
const deptTree = computed(() =>
  buildSourceDeptTree(deptList.value, formData.value?.deptId),
);
const formRequest = useObjectRequest(
  () => '',
  () => {
    deptList.value = [];
    userList.value = [];
    formData.value = undefined;
    void modalApi.close();
  },
);

const getTitle = computed(() => {
  return formData.value?.id
    ? $t('ui.actionTitle.edit', ['来源系统'])
    : $t('ui.actionTitle.create', ['来源系统']);
});

function getOwnerOptions(deptId?: string) {
  return getSourceOwnerOptions(userList.value, deptId, formData.value);
}

const [Form, formApi] = useVbenForm({
  commonConfig: {
    componentProps: {
      class: 'w-full',
    },
    formItemClass: 'col-span-1',
    labelWidth: 130,
  },
  wrapperClass: 'grid-cols-2',
  layout: 'horizontal',
  schema: useFormSchema(() => deptTree.value, getOwnerOptions),
  showDefaultActions: false,
  handleValuesChange: async (values, changedFields) => {
    if (loading.value) return;
    if (
      changedFields.includes('deptId') &&
      values.ownerUserId &&
      !getOwnerOptions(values.deptId).some(
        (option) => option.value === values.ownerUserId,
      )
    ) {
      await formApi.setValues({ ownerUserId: undefined, ownerMobile: '' });
      return;
    }
    if (changedFields.includes('ownerUserId')) {
      const { ownerMobile } = getSourceOwnerInfo(
        userList.value,
        values.ownerUserId,
      );
      await formApi.setFieldValue('ownerMobile', ownerMobile ?? '');
    }
  },
});

async function buildSubmitData(): Promise<FoundationSystemSourceApi.SaveReq> {
  const values =
    (await formApi.getValues()) as FoundationSystemSourceApi.SaveReq;
  return {
    id: values.id,
    name: values.name,
    icon: values.icon,
    url: values.url,
    type: values.type,
    ownerUserId: values.ownerUserId,
    description: values.description,
    sortOrder: Number(values.sortOrder ?? 0),
    deptId: values.deptId,
    status: values.status,
    remark: values.remark,
  };
}

const [Modal, modalApi] = useVbenModal<
  Partial<Pick<FoundationSystemSourceApi.SystemSource, 'deptId' | 'id'>>
>({
  async onConfirm() {
    if (loading.value) return;
    const { valid } = await formApi.validate();
    if (!valid) {
      return;
    }
    modalApi.lock();
    try {
      const data = await buildSubmitData();
      await (formData.value?.id
        ? updateSystemSource(data)
        : createSystemSource(data));
      await modalApi.close();
      emit('success');
      message.success($t('ui.actionMessage.operationSuccess'));
    } finally {
      modalApi.unlock();
    }
  },
  async onOpenChange(isOpen: boolean) {
    const current = formRequest.begin();
    loading.value = true;
    if (!isOpen) {
      formData.value = undefined;
      modalApi.unlock();
      await formApi.reset();
      return;
    }
    modalApi.lock();
    try {
      const data = modalApi.getData();
      const [depts, users, source] = await Promise.all([
        getSimpleDeptList(),
        getSimpleUserList(),
        data?.id ? getSystemSource(data.id) : undefined,
      ]);
      if (!current()) return;
      await formApi.reset();
      if (!current()) return;
      deptList.value = depts;
      userList.value = users;
      formData.value = source;
      const { ownerMobile } = getSourceOwnerInfo(users, source?.ownerUserId);
      await formApi.setValues({
        ...source,
        status: Number(source?.status ?? CommonStatusEnum.ENABLE),
        sortOrder: source?.sortOrder ?? 0,
        deptId: toSourceId(source?.deptId ?? data?.deptId),
        ownerUserId: toSourceId(source?.ownerUserId),
        ownerMobile: ownerMobile ?? '',
      });
    } catch {
      if (current()) await modalApi.close();
    } finally {
      if (current()) {
        loading.value = false;
        modalApi.unlock();
      }
    }
  },
});
</script>

<template>
  <Modal :title="getTitle" class="w-[800px]">
    <div :inert="loading">
      <Form class="mx-4" />
    </div>
  </Modal>
</template>
