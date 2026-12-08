<script setup lang="ts">
import type { FullSyncInstance, Id } from '#/api/dataforge/fullsync';

import { computed, ref, watch } from 'vue';

import { useAccess } from '@vben/access';

import { Alert, Button, message, Modal, Spin, Table } from 'antdv-next';

import {
  getWizardInstance,
  getWizardInstanceLog,
  getWizardInstances,
  stopWizardInstance,
} from '#/api/dataforge/fullsync';
import ListPagination from '#/components/list-pagination/index.vue';
import { useObjectRequest } from '#/hooks/use-object-request';

import StatusBadge from '../../ops/modules/status-badge.vue';
import { useFullSyncScope } from '../use-scope';

/** realtime：实时同步的实例由任务列表的启停开关控制，这里只供查看。 */
const props = defineProps<{ linkedInstanceId?: Id; realtime?: boolean; taskId: Id }>();
const { active, scope } = useFullSyncScope(() => props.taskId);
const { hasAccessByCodes } = useAccess();
const canRun = computed(() => hasAccessByCodes(['dataforge:full-sync:run']));
const request = useObjectRequest(() => scope.value);
const stopRequest = useObjectRequest(() => scope.value);
const linkedRequest = useObjectRequest(() => [scope.value, props.linkedInstanceId]);
const linkedFailed = ref(false);
const rows = ref<FullSyncInstance[]>([]);
const total = ref(0);
const pageNo = ref(1);
const pageSize = ref(10);
const loading = ref(false);
const failed = ref(false);
const selected = ref<FullSyncInstance>();
const log = ref<{ available: boolean; message: string }>();
const logLoading = ref(false);
const logFailed = ref(false);
const logRequest = useObjectRequest(() => [scope.value, selected.value?.id]);
const stopping = ref<Id>();
const instancesActive = computed(() => rows.value.some((row) =>
  ['RUNNING', 'STOP_REQUESTED', 'WAITING'].includes(row.status),
));

const columns = [
  { dataIndex: 'name', title: '实例名称', width: 290 },
  { key: 'status', title: '运行状态', width: 120 },
  { dataIndex: 'workflowVersion', title: '调度版本', width: 100 },
  { dataIndex: 'startTime', title: '开始时间', width: 190 },
  { dataIndex: 'endTime', title: '结束时间', width: 190 },
  { key: 'actions', title: '操作', width: 170, fixed: 'right' as const },
];

async function load(page = pageNo.value, size = pageSize.value) {
  if (!active.value) return;
  const current = request.begin();
  loading.value = true;
  failed.value = false;
  try {
    const result = await getWizardInstances(props.taskId, page, size);
    if (!current()) return;
    rows.value = result.list;
    total.value = result.total;
    pageNo.value = page;
    pageSize.value = size;
  } catch {
    if (current()) failed.value = true;
  } finally {
    if (current()) loading.value = false;
  }
}

async function loadLog() {
  if (!selected.value || !active.value) return;
  const instanceId = selected.value.id;
  const current = logRequest.begin();
  logLoading.value = true;
  logFailed.value = false;
  try {
    const result = await getWizardInstanceLog(props.taskId, instanceId);
    if (current()) log.value = result;
  } catch {
    if (current()) logFailed.value = true;
  } finally {
    if (current()) logLoading.value = false;
  }
}

function stop(instanceId: Id) {
  const canStop = () => active.value && canRun.value && stopping.value == null &&
    [...rows.value, selected.value].some((row) =>
      row && String(row.id) === String(instanceId) && row.canStop === true);
  if (!canStop()) return;
  const current = stopRequest.begin();
  Modal.confirm({
    title: '停止同步实例',
    content: '向 DolphinScheduler 发送停止请求。请查看实例状态确认停止结果，核对目标表中已写入的数据。',
    okText: '停止实例',
    cancelText: '取消',
    async onOk() {
      if (!current() || !canStop()) return;
      stopping.value = instanceId;
      try {
        const accepted = await stopWizardInstance(props.taskId, instanceId);
        if (current() && accepted) message.success('已发送停止请求，等待调度器确认');
      } finally {
        if (current()) {
          await load();
          if (current() && String(selected.value?.id) === String(instanceId)) {
            try {
              const latest = rows.value.find((row) => String(row.id) === String(instanceId))
                ?? await getWizardInstance(props.taskId, instanceId);
              if (current() && String(selected.value?.id) === String(instanceId)) selected.value = latest;
            } catch {
              if (current()) linkedFailed.value = true;
            }
          }
          if (current()) stopping.value = undefined;
        }
      }
    },
  });
}

watch(selected, () => {
  log.value = undefined;
  logLoading.value = false;
  logFailed.value = false;
  if (selected.value) void loadLog();
});

async function openLinkedInstance() {
  const instanceId = props.linkedInstanceId;
  if (!active.value || !instanceId) return;
  const current = linkedRequest.begin();
  linkedFailed.value = false;
  try {
    const instance = await getWizardInstance(props.taskId, instanceId);
    if (current()) selected.value = instance;
  } catch {
    if (current()) linkedFailed.value = true;
  }
}

watch([scope, () => props.linkedInstanceId], () => {
  linkedFailed.value = false;
  if (props.linkedInstanceId) void openLinkedInstance();
}, { immediate: true });

watch([active, instancesActive, failed], ([enabled, running, queryFailed], _, onCleanup) => {
  if (!enabled || !running || queryFailed) return;
  const timer = setInterval(() => {
    if (!loading.value) void load();
  }, 3000);
  onCleanup(() => clearInterval(timer));
});

watch(scope, () => {
  rows.value = [];
  total.value = 0;
  pageNo.value = 1;
  loading.value = false;
  failed.value = false;
  selected.value = undefined;
  stopping.value = undefined;
  void load();
}, { immediate: true });
</script>

<template>
  <section class="p-4" aria-label="整库同步实例">
    <div class="mb-3 flex items-center justify-end gap-3">
      <span v-if="realtime" class="text-muted-foreground mr-auto text-sm">
        每次启动实时同步产生一个实例，实例运行期间同步持续进行。启动和停止请在任务列表操作。
      </span>
      <Button :loading="loading" @click="load()">刷新实例</Button>
    </div>
    <Alert v-if="linkedFailed" class="mb-3" title="无法定位告警对应的调度实例" type="error" show-icon>
      <template #action><Button size="small" @click="openLinkedInstance">重试</Button></template>
    </Alert>
    <Alert v-if="failed" class="mb-3" title="同步实例读取失败，请重试" type="error" show-icon />
    <Table
      :columns="columns"
      :data-source="rows"
      :loading="loading"
      :pagination="false"
      :scroll="{ x: 'max-content' }"
      row-key="id"
      size="small"
    >
      <template #bodyCell="{ column, record, text }">
        <template v-if="column.key === 'status'">
          <span v-if="record.status === 'STOP_REQUESTED'">停止中</span>
          <StatusBadge v-else :status="record.status" />
        </template>
        <template v-else-if="column.key === 'actions'">
          <Button size="small" type="link" @click="selected = record">查看日志</Button>
          <Button
            v-if="canRun && record.canStop"
            danger
            size="small"
            type="link"
            :loading="String(stopping) === String(record.id)"
            :disabled="stopping != null"
            @click="stop(record.id)"
          >
            停止
          </Button>
        </template>
        <template v-else>{{ text ?? '-' }}</template>
      </template>
      <template #emptyText>{{ failed ? '实例列表不可用' : '暂无同步实例' }}</template>
    </Table>
    <ListPagination
      :current="pageNo"
      :page-size="pageSize"
      :page-size-options="[10, 20, 50]"
      :total="total"
      @change="load"
    />
  </section>
  <Modal
    :open="selected !== undefined"
    :title="selected?.name ? `执行日志 · ${selected.name}` : '执行日志'"
    :width="880"
    :footer="null"
    @cancel="selected = undefined"
  >
    <div v-if="selected" class="mb-2 flex flex-wrap items-center justify-between gap-2">
      <div class="flex flex-wrap items-center gap-3">
        <span>实例 #{{ selected.id }}</span>
        <span v-if="selected.status === 'STOP_REQUESTED'">停止中</span>
        <StatusBadge v-else :status="selected.status" />
        <span>调度版本 {{ selected.workflowVersion ?? '未提供' }}</span>
      </div>
      <div class="flex gap-2">
        <Button :loading="logLoading" @click="loadLog">刷新日志</Button>
        <Button
          v-if="canRun && selected.canStop"
          danger
          :loading="String(stopping) === String(selected.id)"
          :disabled="stopping != null"
          @click="stop(selected.id)"
        >
          停止实例
        </Button>
      </div>
    </div>
    <Alert v-if="logFailed" title="执行日志读取失败，请重试" type="error" show-icon />
    <Spin v-else :spinning="logLoading">
      <pre v-if="log?.message" class="max-h-[65vh] overflow-auto whitespace-pre-wrap break-words rounded border p-3 text-sm">{{ log.message }}</pre>
      <p v-else-if="!logLoading">{{ log?.available ? '暂无日志内容' : '日志尚未可用' }}</p>
    </Spin>
  </Modal>
</template>
