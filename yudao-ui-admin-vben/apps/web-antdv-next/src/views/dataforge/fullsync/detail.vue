<script setup lang="ts">
import type {
  DatabaseOption,
  ResponsibleUser,
  Wizard,
} from '#/api/dataforge/fullsync';

import { computed, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';

import { useAccess } from '@vben/access';
import { Page } from '@vben/common-ui';
import { formatDate } from '@vben/utils';

import {
  Alert,
  ConfigProvider,
  Spin,
  Table,
  theme,
} from 'antdv-next';

import {
  FULL_SYNC_ENGINE_LABEL,
  fullSyncExecutionMethodLabels,
  getDatabaseOptions,
  getResponsibleUsers,
  getWizard,
  hasFullSyncInstanceHistory,
  isPublishedFullSync,
  isRealtimeFullSync,
  LIST_PATH,
} from '#/api/dataforge/fullsync';
import DetailBackButton from '#/components/detail-back-button/index.vue';
import { useObjectRequest } from '#/hooks/use-object-request';

import InstanceHistory from './modules/instance-history.vue';
import { useFullSyncScope } from './use-scope';

import '#/components/detail-fill-table.css';
import './fullsync.css';

defineOptions({ name: 'DataforgeFullSyncDetail' });
const route = useRoute();
const router = useRouter();
const linkedInstanceId = computed(() => typeof route.query.instanceId === 'string' && /^[1-9]\d{0,9}$/.test(route.query.instanceId) ? route.query.instanceId : undefined);
const { hasAccessByCodes } = useAccess();
const id = computed(() =>
  typeof route.params.id === 'string' && /^\d+$/.test(route.params.id)
    ? route.params.id
    : '',
);
const task = ref<Wizard>();
const databases = ref<DatabaseOption[]>([]);
const users = ref<ResponsibleUser[]>([]);
const creatorName = computed(
  () =>
    users.value.find((user) => String(user.id) === task.value?.creator)
      ?.nickname ||
    task.value?.creator ||
    '-',
);
const tab = ref(route.query.tab === 'instances' ? 'instances' : 'mappings');
const loading = ref(false);
const failed = ref(false);
const { active, scope } = useFullSyncScope(() => id.value);
const request = useObjectRequest(() => scope.value);
const allowed = computed(() => hasAccessByCodes(['dataforge:full-sync:query']));
const config = computed(() => task.value?.config);
const hasInstanceHistory = computed(() => !!task.value && hasFullSyncInstanceHistory(task.value));
const realtime = computed(() => !!task.value && isRealtimeFullSync(task.value));
const tabs = computed(() => [
  { key: 'mappings', label: '多表映射' },
  { key: 'info', label: '基本信息' },
  ...(hasInstanceHistory.value ? [{ key: 'instances', label: '同步实例' }] : []),
]);
const publicationState = computed(() => {
  if (!task.value) return '';
  if (task.value.status === 'UNKNOWN') return '结果待核对';
  if (task.value.status === 'SUBMITTING') return '处理中';
  if (task.value.status === 'FAILED') return '提交失败';
  if (task.value.status === 'DRAFT') return '草稿';
  return isPublishedFullSync(task.value) ? '已上线' : '已下线';
});
const mappingColumns = [
  { key: 'index', title: '编号', width: 50 },
  { key: 'source', title: '来源物理表名称', width: 240 },
  { key: 'sourceComment', title: '来源中文表名称', width: 240 },
  { key: 'targetTable', title: '目标物理表名称', width: 240 },
  { key: 'targetComment', title: '目标中文表名称', width: 240 },
];
const mappings = computed(
  () =>
    config.value?.sourceSelectedTables.map((source, index) => ({
      source,
      index: index + 1,
      ...config.value?.tableProperties?.[source],
      targetTable:
        config.value?.configMap?.[source]?.targetTableName ||
        config.value?.tableProperties?.[source]?.targetTable ||
        source,
      targetComment:
        config.value?.configMap?.[source]?.targetTableComment ??
        config.value?.tableProperties?.[source]?.targetComment,
    })) || [],
);
const db = (databaseId: unknown) =>
  databases.value.find((entry) => String(entry.id) === String(databaseId));
const format = (value?: number) =>
  value ? formatDate(value, 'YYYY-MM-DD HH:mm') : '-';
const basicInfo = computed(() => {
  const c = config.value;
  if (!c || !task.value) return [];
  const priority: Record<string, string> = {
    HIGHEST: '最高',
    HIGH: '高',
    MEDIUM: '中',
    LOW: '低',
    LOWEST: '最低',
  };
  const method = c.executionMethod ?? 'MANUAL';
  return [
    ['责任人', c.responsibleName],
    ['责任人电话', c.responsiblePhone],
    ['源库类型', db(c.sourceDatabaseId)?.type],
    ['目标库类型', db(c.targetDatabaseId)?.type],
    ['执行引擎', FULL_SYNC_ENGINE_LABEL],
    ['执行方式', fullSyncExecutionMethodLabels[method]],
    ...(method === 'CRON' ? [
      ['调度周期', c.cron],
      ['调度状态', c.scheduleEnabled ? '已开启' : '未开启'],
    ] : []),
    ...(method === 'REALTIME' ? [
      ['启动方式', c.cdcStartupMode === 'LATEST' ? '只同步启动之后的变更' : '先同步现有数据，再持续同步变更'],
      ['删除处理', c.cdcSyncDelete === false ? '来源删除数据时，保留目标数据' : '来源删除数据时，同步删除目标数据'],
      ['实时同步', c.scheduleEnabled ? '已启动' : '未启动'],
      // 运维在 SeaTunnel Zeta 上核对作业时使用；从未启动过时没有编号。
      ['Zeta 作业编号', task.value.streamJobId],
      // 仅 PostgreSQL 来源使用；任务永久下线后由数据库管理员删除同名的复制槽和发布。
      ...(task.value.streamSlotName ? [['复制槽与发布名称', task.value.streamSlotName]] : []),
    ] : []),
    ['任务优先级', priority[c.taskPriority ?? 'MEDIUM']],
    ['Worker分组', c.workerGroup],
    ...(method === 'MANUAL' ? [] : [
      ['失败重试次数', c.retryTimes],
      ['失败重试间隔（分）', c.retryInterval],
    ]),
    ...(method === 'REALTIME' ? [] : [['延迟执行时间（分）', c.delayTime]]),
  ];
});
async function load() {
  if (!active.value || !id.value || !allowed.value) return;
  const current = request.begin();
  loading.value = true;
  failed.value = false;
  try {
    const result = await getWizard(id.value);
    if (current()) {
      task.value = result;
      if (tab.value === 'instances' && !hasInstanceHistory.value) tab.value = 'mappings';
    }
    const [options, userResult] = await Promise.allSettled([
      getDatabaseOptions(),
      getResponsibleUsers(),
    ]);
    if (!current()) return;
    if (options.status === 'fulfilled') databases.value = options.value;
    if (userResult.status === 'fulfilled') users.value = userResult.value;
  } catch {
    if (current()) failed.value = true;
  } finally {
    if (current()) loading.value = false;
  }
}
function recordValue(record: object, key: unknown) {
  return (record as Record<string, unknown>)[String(key)] || '-';
}
watch(
  scope,
  () => {
    task.value = undefined;
    databases.value = [];
    users.value = [];
    failed.value = false;
    loading.value = false;
    void load();
  },
  { immediate: true },
);
watch(() => route.query.tab, (value) => {
  tab.value = value === 'instances' && (!task.value || hasInstanceHistory.value) ? 'instances' : 'mappings';
});
</script>
<template>
  <ConfigProvider
    :theme="{
      algorithm: theme.defaultAlgorithm,
      inherit: false,
      token: { colorPrimary: '#2663ff', borderRadius: 2 },
    }"
  >
    <Page auto-content-height content-class="qdata-fullsync">
      <div class="fs-page">
        <Alert
          v-if="!id || !allowed"
          type="warning"
          title="任务编号无效或没有查询权限"
          show-icon
        />

        <Spin :spinning="loading">
          <section v-if="task && config" class="fs-panel fs-detail-header">
            <div class="fs-detail-heading">
              <span class="fs-id">{{ task.id }}</span><strong>{{ config.taskName }}</strong><span class="fs-tag blue">{{
                publicationState
              }}</span><span class="fs-tag purple">{{ FULL_SYNC_ENGINE_LABEL }}</span><DetailBackButton @click="router.push(LIST_PATH)" />
            </div>
            <div class="fs-description-grid">
              <div class="fs-description-label">源数据库</div>
              <div>
                {{
                  db(config.sourceDatabaseId)?.databaseName ||
                  db(config.sourceDatabaseId)?.name ||
                  config.sourceDatabaseId
                }}
              </div>
              <div class="fs-description-label">目标数据库</div>
              <div>
                {{
                  db(config.targetDatabaseId)?.databaseName ||
                  db(config.targetDatabaseId)?.name ||
                  config.targetDatabaseId
                }}
              </div>
              <div class="fs-description-label">同步表数量</div>
              <div>{{ config.sourceSelectedTables.length }}</div>
              <div class="fs-description-label">描述</div>
              <div class="fs-description-wide">
                {{ config.description || '-' }}
              </div>
              <div class="fs-description-label">创建人</div>
              <div>{{ creatorName }}</div>
              <div class="fs-description-label">创建时间</div>
              <div>{{ format(task.createTime) }}</div>
              <div class="fs-description-label">更新时间</div>
              <div>{{ format(task.updateTime) }}</div>
            </div>
          </section>
        </Spin>
        <section v-if="config" class="fs-panel fs-detail-main">
          <nav class="fs-tabs" aria-label="整库同步详情">
            <button
              v-for="item in tabs"
              :key="item.key"
              :class="{ active: tab === item.key }"
              :aria-current="tab === item.key ? 'page' : undefined"
              @click="tab = item.key"
            >
              {{ item.label }}
            </button>
          </nav>
          <Table
            v-if="tab === 'mappings'"
            class="fs-bordered-table detail-fill-table"
            :columns="mappingColumns"
            :data-source="mappings"
            row-key="source"
            :pagination="false"
            :scroll="{ x: 'max-content' }"
            bordered
          >
            <template #bodyCell="{ column, record }">
              {{ recordValue(record, column.key) }}
            </template>
          </Table>
          <InstanceHistory
            v-else-if="tab === 'instances' && hasInstanceHistory && task"
            :task-id="task.id"
            :linked-instance-id="linkedInstanceId"
            :realtime="realtime"
          />
          <div v-else class="fs-info-grid">
            <template v-for="(entry, index) in basicInfo" :key="index">
              <div class="fs-description-label">{{ entry[0] }}</div>
              <div>{{ entry[1] ?? '-' }}</div>
            </template>
          </div>
        </section>
      </div>
    </Page>
  </ConfigProvider>
</template>

<style scoped>
.fs-page {
  gap: 16px;
}

.fs-detail-header,
.fs-detail-main {
  padding: 20px;
  background: hsl(var(--card));
  border-radius: var(--radius);
}

.fs-detail-main {
  display: flex;
  flex-direction: column;
  padding-top: 8px;
}

.fs-detail-heading {
  margin-bottom: 20px;
}

.fs-tabs {
  margin-bottom: 20px;
}

.fs-page .fs-description-grid,
.fs-page .fs-info-grid {
  gap: 1px;
  overflow: hidden;
  background: hsl(var(--border));
  border: 1px solid hsl(var(--border));
  border-radius: var(--radius);
}

.fs-page .fs-description-grid > div,
.fs-page .fs-info-grid > div {
  min-width: 0;
  color: hsl(var(--foreground));
  background: hsl(var(--card));
  border: 0;
}

.fs-page .fs-description-grid > .fs-description-label,
.fs-page .fs-info-grid > .fs-description-label {
  color: hsl(var(--muted-foreground));
  background: hsl(var(--muted) / 45%);
}

@media (width <= 640px) {
  .fs-detail-header {
    padding: 16px;
  }

  .fs-detail-main {
    padding: 8px 16px 16px;
  }
}
</style>
