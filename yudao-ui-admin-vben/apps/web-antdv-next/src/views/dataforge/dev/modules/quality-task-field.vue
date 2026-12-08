<script setup lang="ts">
import type { DataforgeDevApi } from '#/api/dataforge/dev';

import { onBeforeUnmount, ref } from 'vue';

import { Select } from 'antdv-next';

import { getQualityTaskSimpleList } from '#/api/governance/quality/task';

/** 成果质量验收任务选择（选填），研发任务与 ETL 流程共用。 */
// bare：只渲染选择框，标签由外层表单项提供。
defineProps<{ bare?: boolean }>();
const qualityTaskId = defineModel<DataforgeDevApi.Id>('qualityTaskId');
const qualityTasks = ref<{ label: string; value: string }[]>([]);
const loading = ref(false);
let alive = true;

onBeforeUnmount(() => {
  alive = false;
});

async function loadQualityTasks() {
  if (loading.value) return;
  loading.value = true;
  try {
    const list = await getQualityTaskSimpleList();
    if (alive)
      qualityTasks.value = list
        .filter((item) => item.id !== null && item.id !== undefined)
        .map((item) => ({
          label: item.taskName ?? String(item.id),
          value: String(item.id),
        }));
  } catch {
    // 请求失败时保留当前选项。
  } finally {
    if (alive) loading.value = false;
  }
}
</script>

<template>
  <component
    :is="bare ? 'div' : 'label'"
    :class="bare ? undefined : 'mb-3 flex flex-col gap-1'"
  >
    <span v-if="!bare">质量验收任务（选填）</span>
    <Select
      :value="
        qualityTaskId === null || qualityTaskId === undefined
          ? undefined
          : String(qualityTaskId)
      "
      :options="qualityTasks"
      :loading="loading"
      allow-clear
      class="w-full"
      show-search
      option-filter-prop="label"
      placeholder="选择质量任务，运行后进行质量验收"
      @focus="loadQualityTasks"
      @change="(id?: string) => (qualityTaskId = id)"
    />
  </component>
</template>
