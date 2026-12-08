<script setup lang="ts">
import { ref } from 'vue';

import { Button, Modal } from 'antdv-next';

defineProps<{
  mapping: {
    source: string;
    sourceComment?: string;
    targetTable: string;
    targetComment?: string;
    partition: string;
    bucket: string;
    replicas: number | string;
  };
}>();
const emit = defineEmits<{ close: [] }>();
const showPartition = ref(false);
const showBucket = ref(false);
</script>

<template>
  <Modal open centered title="配置详情" :width="680" @cancel="emit('close')">
    <dl class="mapping-details">
      <dt>来源物理表名称</dt><dd>{{ mapping.source }}</dd>
      <dt>来源中文表名称</dt><dd>{{ mapping.sourceComment || '-' }}</dd>
      <dt>目标物理表名称</dt><dd>{{ mapping.targetTable || '-' }}</dd>
      <dt>目标中文表名称</dt><dd>{{ mapping.targetComment || '-' }}</dd>
      <dt>分区规则</dt>
      <dd>
        <Button size="small" :aria-expanded="showPartition" @click="showPartition = !showPartition">查看分区规则</Button>
        <pre v-if="showPartition">{{ mapping.partition }}</pre>
      </dd>
      <dt>分桶规则</dt>
      <dd>
        <Button size="small" :aria-expanded="showBucket" @click="showBucket = !showBucket">查看分桶规则</Button>
        <pre v-if="showBucket">{{ mapping.bucket }}</pre>
      </dd>
      <dt>副本数量</dt><dd>{{ mapping.replicas }}</dd>
    </dl>
    <template #footer><Button type="primary" @click="emit('close')">关闭</Button></template>
  </Modal>
</template>

<style scoped>
.mapping-details {
  display: grid;
  grid-template-columns: max-content minmax(0, 1fr);
  gap: 12px 16px;
  align-items: baseline;
  max-height: 60dvh;
  padding: 4px 0;
  overflow: auto;
}

.mapping-details dt {
  color: hsl(var(--muted-foreground));
  text-align: right;
}

.mapping-details dd {
  margin: 0;
  overflow-wrap: anywhere;
}

.mapping-details pre {
  padding: 8px 12px;
  margin-top: 8px;
  white-space: pre-wrap;
  background: hsl(var(--muted));
  border-radius: var(--radius);
}
</style>
