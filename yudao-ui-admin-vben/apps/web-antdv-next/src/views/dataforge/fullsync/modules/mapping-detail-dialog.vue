<script setup lang="ts">
import { ref } from 'vue';

import { Button, Descriptions, DescriptionsItem, Modal } from 'antdv-next';

defineProps<{
  mapping: {
    bucket: string;
    partition: string;
    replicas: number | string;
    source: string;
    sourceComment?: string;
    targetComment?: string;
    targetTable: string;
  };
}>();
const emit = defineEmits<{ close: [] }>();
const showPartition = ref(false);
const showBucket = ref(false);
</script>

<template>
  <Modal open centered title="配置详情" :width="720" @cancel="emit('close')">
    <Descriptions
      bordered
      size="small"
      :column="1"
      :styles="{ label: { width: '140px' } }"
    >
      <DescriptionsItem label="来源物理表名称">
        {{ mapping.source }}
      </DescriptionsItem>
      <DescriptionsItem label="来源中文表名称">
        {{ mapping.sourceComment || '-' }}
      </DescriptionsItem>
      <DescriptionsItem label="目标物理表名称">
        {{ mapping.targetTable || '-' }}
      </DescriptionsItem>
      <DescriptionsItem label="目标中文表名称">
        {{ mapping.targetComment || '-' }}
      </DescriptionsItem>
      <DescriptionsItem label="分区规则">
        <Button
          size="small"
          :aria-expanded="showPartition"
          @click="showPartition = !showPartition"
        >
          查看分区规则
        </Button>
        <pre v-if="showPartition" class="mapping-rule">{{
          mapping.partition
        }}</pre>
      </DescriptionsItem>
      <DescriptionsItem label="分桶规则">
        <Button
          size="small"
          :aria-expanded="showBucket"
          @click="showBucket = !showBucket"
        >
          查看分桶规则
        </Button>
        <pre v-if="showBucket" class="mapping-rule">{{ mapping.bucket }}</pre>
      </DescriptionsItem>
      <DescriptionsItem label="副本数量">
        {{ mapping.replicas }}
      </DescriptionsItem>
    </Descriptions>
    <template #footer>
      <Button type="primary" @click="emit('close')">关闭</Button>
    </template>
  </Modal>
</template>

<style scoped>
.mapping-rule {
  max-height: 240px;
  padding: 8px 12px;
  margin: 8px 0 0;
  overflow: auto;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
  background: hsl(var(--muted));
  border-radius: var(--radius);
}
</style>
