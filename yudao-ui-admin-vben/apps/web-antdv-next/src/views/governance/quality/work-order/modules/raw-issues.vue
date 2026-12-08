<script lang="ts" setup>
import type { QualityWorkOrderApi } from '#/api/governance/quality/workorder';

import { computed, onDeactivated, ref } from 'vue';

import { useAccess } from '@vben/access';
import { useVbenModal } from '@vben/common-ui';
import { useUserStore } from '@vben/stores';
import { formatDateTime } from '@vben/utils';

import {
  Alert,
  Button,
  Descriptions,
  DescriptionsItem,
  Spin,
  Table,
} from 'antdv-next';

import { getWorkOrderRawIssues } from '#/api/governance/quality/workorder';
import { useObjectRequest } from '#/hooks/use-object-request';

import { losslessId } from '../use-work-order-request';

type WorkOrderSummary = Pick<
  QualityWorkOrderApi.WorkOrder,
  'id' | 'orderCode' | 'orderName'
>;
type RawIssues = Awaited<ReturnType<typeof getWorkOrderRawIssues>>['issues'];

const { hasAccessByCodes } = useAccess();
const user = useUserStore();
const canRead = computed(() =>
  hasAccessByCodes(['governance:quality-work-order:raw-query']),
);

const order = ref<WorkOrderSummary>();
const issues = ref<RawIssues>([]);
const loading = ref(false);
const failed = ref(false);
const liveValueNotes = computed(() => [
  ...new Set(
    issues.value.flatMap(({ liveValueNote }) =>
      liveValueNote ? [liveValueNote] : [],
    ),
  ),
]);

const columns = [
  { title: '问题编号', key: 'issueId' },
  { title: '检出时间', key: 'evidenceTime', width: 190 },
  { title: '问题条数', key: 'issueCount', width: 120 },
];
type RawIssue = RawIssues[number];
function asIssue(record: object) {
  return record as RawIssue;
}

const [Modal, modalApi] = useVbenModal({
  cancelText: '关闭',
  class: 'w-[720px]',
  showConfirmButton: false,
  title: '原文明细',
  onOpenChange(isOpen) {
    if (!isOpen) reset();
  },
});
const requests = useObjectRequest(
  () => `${user.userInfo?.userId}/${canRead.value}`,
  close,
);

function reset() {
  requests.begin();
  order.value = undefined;
  issues.value = [];
  loading.value = false;
  failed.value = false;
}

function close() {
  reset();
  void modalApi.close();
}

async function load() {
  const id = losslessId(order.value?.id);
  if (!id || !canRead.value) return;

  const current = requests.begin();
  loading.value = true;
  failed.value = false;
  try {
    const result = await getWorkOrderRawIssues(id);
    if (current()) issues.value = result.issues ?? [];
  } catch {
    if (current()) failed.value = true;
  } finally {
    if (current()) loading.value = false;
  }
}

function open(row: WorkOrderSummary) {
  if (!losslessId(row.id) || !canRead.value) return;
  reset();
  order.value = { id: row.id, orderCode: row.orderCode, orderName: row.orderName };
  modalApi.open();
  void load();
}

onDeactivated(close);
defineExpose({ open });
</script>

<template>
  <Modal>
    <div v-if="order" class="mx-4">
      <Descriptions bordered size="small" :column="1">
        <DescriptionsItem label="工单编号">
          {{ order.orderCode || order.id }}
        </DescriptionsItem>
        <DescriptionsItem label="工单名称">
          {{ order.orderName || '未命名工单' }}
        </DescriptionsItem>
      </Descriptions>

      <div v-if="loading" class="flex justify-center py-8" role="status">
        <Spin aria-label="正在加载原文明细" />
      </div>
      <Alert
        v-else-if="failed"
        class="mt-3"
        title="原文明细加载失败"
        show-icon
        type="error"
      >
        <template #action>
          <Button size="small" @click="load">重试</Button>
        </template>
      </Alert>
      <template v-else>
        <Alert
          v-if="liveValueNotes.length"
          class="mt-3"
          :title="liveValueNotes.join('；')"
          show-icon
          type="info"
        />
        <Table
          aria-label="已授权明细"
          class="mt-3"
          size="small"
          :columns="columns"
          :data-source="issues"
          :pagination="false"
          :row-key="
            (record: object, index?: number) =>
              String(asIssue(record).issueId ?? index)
          "
        >
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'issueId'">
              {{ asIssue(record).issueId ?? '-' }}
            </template>
            <template v-else-if="column.key === 'evidenceTime'">
              {{ formatDateTime(asIssue(record).evidenceTime) || '-' }}
            </template>
            <template v-else-if="column.key === 'issueCount'">
              {{ asIssue(record).issueCount ?? '-' }}
            </template>
          </template>
        </Table>
      </template>
    </div>
  </Modal>
</template>
