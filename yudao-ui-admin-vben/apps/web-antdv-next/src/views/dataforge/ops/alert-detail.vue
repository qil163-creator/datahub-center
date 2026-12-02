<script setup lang="ts">
import type { OpsInstanceApi } from '#/api/dataforge/ops';

import { computed, ref, watch } from 'vue';
import { RouterLink, useRoute, useRouter } from 'vue-router';

import { useAccess } from '@vben/access';

import { Alert, Button, Empty, Spin } from 'antdv-next';

import { getOpsInstance, getOpsInstancePage } from '#/api/dataforge/ops';
import { useObjectRequest } from '#/hooks/use-object-request';
import { parseLongRouteId } from '#/utils/resource-id';

import InstanceDetail from './modules/instance-detail.vue';

import './style.css';

const route = useRoute();
const router = useRouter();
const { hasAccessByCodes } = useAccess();
const canRead = computed(() => hasAccessByCodes(['dataforge:ops-instance:query']));
const listPaths = {
  DATA_ACCESS: '/develop/operations/full-sync',
  DEVELOPMENT: '/develop/operations/development',
  ETL: '/develop/operations/integration',
  FULL_SYNC: '/develop/operations/full-sync',
  INTEGRATION: '/develop/operations/integration',
  JOB: '/develop/operations/job',
} satisfies Record<OpsInstanceApi.Kind, string>;
const identity = computed<OpsInstanceApi.Identity | undefined>(() => {
  const { id, kind, origin } = route.params;
  const parsed = parseLongRouteId(id);
  if (!parsed || typeof kind !== 'string' || !Object.hasOwn(listPaths, kind)) return;
  if (origin !== 'PLATFORM' && !(kind === 'INTEGRATION' && origin === 'MANAGED')) return;
  return { id: parsed, kind: kind as OpsInstanceApi.Kind, origin };
});
const taskScope = computed(() => route.query.scope === 'task');
const state = ref<OpsInstanceApi.Instance>();
const recent = ref<OpsInstanceApi.Instance[]>([]);
const loading = ref(false);
const failed = ref(false);
const request = useObjectRequest(() => [route.fullPath, canRead.value], reset);

function reset() {
  state.value = undefined;
  recent.value = [];
  loading.value = false;
  failed.value = false;
}

async function load() {
  const target = identity.value;
  if (!target || !canRead.value) return;
  const current = request.begin();
  loading.value = true;
  failed.value = false;
  try {
    if (taskScope.value) {
      const page = await getOpsInstancePage({
        kind: target.kind, taskId: target.id, pageNo: 1, pageSize: 10,
        sortField: 'createTime', sortOrder: 'desc',
      });
      if (current()) recent.value = page.list;
    } else {
      const result = await getOpsInstance(target);
      if (current()) state.value = result;
    }
  } catch {
    if (current()) failed.value = true;
  } finally {
    if (current()) loading.value = false;
  }
}

function back() {
  const path = identity.value ? listPaths[identity.value.kind] : '/develop/operations';
  void router.push(path);
}

function taskLink(kind: OpsInstanceApi.Kind, id: OpsInstanceApi.Id, runId?: OpsInstanceApi.Id) {
  switch (kind) {
    case 'DATA_ACCESS': return { path: '/develop/integrate/access', query: { taskId: String(id) } };
    case 'DEVELOPMENT': return `/develop/dev/detail/${id}`;
    case 'ETL': return { path: '/develop/etl/record', query: { pipelineId: String(id), recordId: runId && String(runId) } };
    case 'INTEGRATION': return `/dataforge/integration/designer/${id}`;
    case 'JOB': return `/dataforge/job/detail/${id}`;
    default: return listPaths[kind];
  }
}

function instanceLink(instance: OpsInstanceApi.Instance) {
  return `/develop/operations/instance/${instance.kind}/${instance.origin}/${instance.id}`;
}

watch([identity, taskScope, canRead], () => {
  reset();
  void load();
}, { immediate: true });
</script>

<template>
  <div class="p-4">
    <Alert v-if="!canRead" type="warning" message="当前身份无权查看运维实例" />
    <Alert v-else-if="!identity" type="warning" message="告警中的实例标识无效" />
    <Alert v-else-if="failed && !state" type="error" message="无法读取此运维记录">
      <template #action><Button @click="load">重试</Button></template>
    </Alert>
    <Spin v-else :spinning="loading && !state">
      <template v-if="taskScope">
        <Alert
          type="warning"
          :message="`任务 #${identity.id} 曾超过计划宽限期，以下是目前已有的运行记录`"
        />
        <div class="flex gap-4 my-3">
          <RouterLink :to="taskLink(identity.kind, identity.id)">打开任务处置入口</RouterLink>
          <Button size="small" @click="load">刷新运行记录</Button>
        </div>
        <ul v-if="recent.length">
          <li v-for="item in recent" :key="`${item.origin}/${item.id}`">
            <RouterLink :to="instanceLink(item)">{{ item.instanceName }} #{{ item.id }}</RouterLink>
          </li>
        </ul>
        <Empty v-else-if="!loading" description="暂未生成运行实例" />
      </template>
      <template v-else-if="state">
        <div class="mb-3">
          <RouterLink :to="taskLink(state.kind, state.taskId, state.id)">打开任务处置入口</RouterLink>
        </div>
        <InstanceDetail :record="state" open-logs @back="back" @refresh="load" />
      </template>
    </Spin>
  </div>
</template>
