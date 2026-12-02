<script setup lang="ts">
import type { GovernanceMetaObjectApi } from '#/api/governance/metaobject';

import { computed, ref, watch } from 'vue';

import { Alert, Button, Empty, Modal, Spin, Tag } from 'antdv-next';

import { getMetaSchemaImpact } from '#/api/governance/metaobject';

const props = defineProps<{ requestIdentity: string; tableId: GovernanceMetaObjectApi.Id }>();
const emit = defineEmits<{ close: [] }>();
const report = ref<GovernanceMetaObjectApi.SchemaImpact>();
const loading = ref(false);
const error = ref(false);
const requested = ref(0);
const deliveryLabels = {
  DELIVERED: '已发送',
  FAILED: '投递失败',
  PENDING: '等待投递',
  SENDING: '投递中',
  UNASSIGNED: '尚未定责',
};
const propertyLabels: Record<string, string> = {
  DATA_TYPE: '数据类型变更',
  LENGTH: '长度收窄',
  PRECISION: '精度收窄',
  SCALE: '小数位数缩减',
};

const sections = computed(() => [
  { title: '下游表', rows: report.value?.downstream },
  { title: '关联任务', rows: report.value?.tasks },
  { title: '关联资产', rows: report.value?.assets },
  { title: '在线 API', rows: report.value?.apis },
]);

watch(
  [() => props.requestIdentity, () => props.tableId, requested],
  async ([_identity, tableId], _previous, onCleanup) => {
    const request = new AbortController();
    onCleanup(() => request.abort());
    report.value = undefined;
    error.value = false;
    loading.value = true;
    try {
      const result = await getMetaSchemaImpact(tableId, undefined, request.signal);
      if (!request.signal.aborted) report.value = result;
    } catch {
      if (!request.signal.aborted) error.value = true;
    } finally {
      if (!request.signal.aborted) loading.value = false;
    }
  },
  { immediate: true },
);
</script>

<template>
  <Modal
    :open="true"
    title="结构风险及影响"
    :width="780"
    :footer="null"
    @cancel="emit('close')"
  >
    <Spin v-if="loading" size="large" />
    <Alert v-else-if="error" type="error" message="结构变更及影响读取失败">
      <template #action>
        <Button size="small" @click="requested++">重试</Button>
      </template>
    </Alert>
    <template v-else-if="report?.instanceId">
      <h3 class="mb-2 font-medium">采集实例 #{{ report.instanceId }}</h3>
      <ul class="mb-4 space-y-2">
        <li v-for="change in report.changes" :key="change.id">
          <Tag color="orange">
            {{ change.changeType === 3 ? '采集未发现' : propertyLabels[change.property ?? ''] }}
          </Tag>
          <span>{{ change.name }}</span>
          <span v-if="change.changeType !== 3" class="ml-2">
            {{ change.beforeValue ?? '未记录' }} → {{ change.afterValue ?? '未记录' }}
          </span>
        </li>
      </ul>
      <div class="mb-4 grid gap-3 sm:grid-cols-2">
        <section v-for="section in sections" :key="section.title">
          <h3 class="mb-2 font-medium">{{ section.title }}</h3>
          <ul v-if="section.rows?.length" class="space-y-1">
            <li v-for="row in section.rows" :key="`${row.id}/${row.detail ?? ''}`">
              {{ row.name || `#${row.id}` }}
              <span v-if="row.detail" class="ml-1 text-muted-foreground">{{ row.detail }}</span>
            </li>
          </ul>
          <span v-else class="text-muted-foreground">暂无已确认引用</span>
        </section>
      </div>
      <section v-if="report.deliveries.length" class="mb-4">
        <h3 class="mb-2 font-medium">责任人通知</h3>
        <Tag v-for="delivery in report.deliveries" :key="delivery.recipientId">
          <template v-if="delivery.status !== 'UNASSIGNED'">用户 #{{ delivery.recipientId }} · </template>
          {{ deliveryLabels[delivery.status] }}
        </Tag>
      </section>
      <ul v-if="report.coverage.length" class="space-y-1 text-muted-foreground">
        <li v-for="item in report.coverage" :key="item">{{ item }}</li>
      </ul>
    </template>
    <Empty v-else description="暂无已记录的结构风险变更" />
  </Modal>
</template>
