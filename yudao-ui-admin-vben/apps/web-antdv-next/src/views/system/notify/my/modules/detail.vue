<script lang="ts" setup>
import type { SystemNotifyMessageApi } from '#/api/system/notify/message';

import { computed, ref } from 'vue';
import { RouterLink } from 'vue-router';

import { useVbenModal } from '@vben/common-ui';

import { useDescription } from '#/components/description';

import { useDetailSchema } from '../data';
import { notificationOpsPath } from '../ops-link';

const formData = ref<SystemNotifyMessageApi.NotifyMessage>();
const opsPath = computed(() => notificationOpsPath(formData.value));

const [Descriptions] = useDescription({
  bordered: true,
  column: 1,
  schema: useDetailSchema(),
});

const [Modal, modalApi] = useVbenModal({
  async onOpenChange(isOpen: boolean) {
    if (!isOpen) {
      formData.value = undefined;
      return;
    }
    // 加载数据
    const data = modalApi.getData() as SystemNotifyMessageApi.NotifyMessage;
    if (!data || !data.id) {
      return;
    }
    modalApi.lock();
    try {
      formData.value = data;
    } finally {
      modalApi.unlock();
    }
  },
});
</script>

<template>
  <Modal
    title="站内信详情"
    class="w-1/3"
    :show-cancel-button="false"
    :show-confirm-button="false"
  >
    <Descriptions :data="formData" />
    <RouterLink v-if="opsPath" :to="opsPath" class="mt-4 inline-block" @click="modalApi.close()">
      查看告警详情与日志
    </RouterLink>
  </Modal>
</template>
