<script setup lang="ts">
import type { ModelMaterializedApi } from '#/api/modeling/model-materialized';

import ModelDiffView from '../../logictable/components/model-diff-view.vue';

defineProps<{ plan: ModelMaterializedApi.Preview }>();
const groups = [
  { key: 'tables', available: 'lineageAvailable', label: '下游库表' },
  { key: 'tasks', available: 'lineageAvailable', label: '关联任务' },
  { key: 'apis', available: 'apisAvailable', label: '关联 API' },
] as const;
</script>

<template>
  <div class="publish-preview">
    <p v-if="plan.blockedReason" role="alert" class="preview-warning">
      {{ plan.blockedReason }}
    </p>
    <h4>目标结构差异</h4>
    <ModelDiffView v-if="plan.diff" :diff="plan.diff" />
    <p v-else>无法生成目标结构差异</p>
    <h4>执行 DDL</h4>
    <pre v-if="plan.ddlStatements.length"><code>{{ plan.ddlStatements.join(';\n\n') }}</code></pre>
    <p v-else>{{ plan.blockedReason ? '当前方案无法执行' : '无需执行 DDL' }}</p>
    <h4>下游影响</h4>
    <div class="impact-groups">
      <section v-for="group in groups" :key="group.key">
        <strong>{{ group.label }}<span v-if="plan.impact[group.available]">（{{ plan.impact[group.key].length }}）</span></strong>
        <ul v-if="plan.impact[group.key].length">
          <li v-for="(item, index) in plan.impact[group.key]" :key="index">
            {{ item.name }}
            <small v-if="item.id != null || item.detail">
              <span v-if="item.id != null">#{{ item.id }}</span>
              {{ item.detail }}
            </small>
          </li>
        </ul>
        <p v-else>
          {{
            plan.impact[group.available]
              ? '已检查范围内未发现'
              : '未能核实，详见下方说明'
          }}
        </p>
      </section>
    </div>
    <ul
      v-if="plan.impact.warnings.length"
      aria-label="依赖查询范围"
      class="preview-warning"
    >
      <li v-for="warning in plan.impact.warnings" :key="warning">
        {{ warning }}
      </li>
    </ul>
  </div>
</template>

<style scoped>
.publish-preview {
  padding: 0 14px 12px;
}

h4 {
  margin: 18px 0 8px;
  font-weight: 600;
}

p,
ul {
  margin: 6px 0;
}

ul {
  padding-inline-start: 20px;
}

pre {
  max-height: 260px;
  padding: 12px;
  overflow: auto;
  background: hsl(var(--muted));
}

.impact-groups {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 12px;
}

.impact-groups small {
  display: block;
  color: hsl(var(--muted-foreground));
}

.impact-groups li {
  overflow-wrap: anywhere;
}

.preview-warning {
  color: #a15c06;
}
</style>
