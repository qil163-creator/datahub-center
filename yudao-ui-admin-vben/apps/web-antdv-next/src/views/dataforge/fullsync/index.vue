<script setup lang="ts">
import type { VxeTableGridOptions } from '#/adapter/vxe-table';
import type {
  DatabaseOption,
  FullSyncInstance,
  Id,
  ResponsibleUser,
  Wizard,
} from '#/api/dataforge/fullsync';

import { computed, reactive, ref, shallowRef, watch } from 'vue';
import { useRouter } from 'vue-router';

import { useAccess } from '@vben/access';
import { Page } from '@vben/common-ui';
import { formatDate } from '@vben/utils';

import {
  Alert,
  Button,
  Input,
  message,
  Modal,
  Select,
  Switch,
  Tooltip,
} from 'antdv-next';

import {
  ACTION_ICON,
  NativeVxeButton,
  TableAction,
  useVbenVxeGrid,
} from '#/adapter/business-vxe-table';
import {
  deleteWizard,
  FULL_SYNC_ENGINE_LABEL,
  fullSyncPublicationLabel,
  getDatabaseOptions,
  getResponsibleUsers,
  getWizard,
  getWizardInstance,
  getWizardPage,
  hasFullSyncInstanceHistory,
  isPublishedFullSync,
  isRealtimeFullSync,
  publishWizard,
  reconcileWizard,
  runWizardOnce,
  scheduleWizard,
  streamWizard,
  unpublishWizard,
} from '#/api/dataforge/fullsync';
import { ConnectionIcon } from '#/components/connection-icon';
import { cronSummary } from '#/components/cron-tab/cron-summary';
import ListPagination from '#/components/list-pagination/index.vue';
import { useObjectRequest } from '#/hooks/use-object-request';

import ReferenceIcon from './modules/reference-icon.vue';
import { useFullSyncScope } from './use-scope';

import './fullsync.css';

defineOptions({ name: 'DataforgeFullSync' });
const router = useRouter();
const { hasAccessByCodes } = useAccess();
const can = (action: string) =>
  hasAccessByCodes([`dataforge:full-sync:${action}`]);
const filters = reactive({
  taskName: '',
  sourceDatabaseId: undefined as Id | undefined,
  targetDatabaseId: undefined as Id | undefined,
});
const applied = reactive({ ...filters });
const rows = ref<Wizard[]>([]);
const databases = ref<DatabaseOption[]>([]);
const users = ref<ResponsibleUser[]>([]);
const options = computed(() =>
  databases.value.map((entry) => ({ value: entry.id, label: entry.name })),
);
const selected = ref<string[]>([]);
const pageNo = ref(1);
const pageSize = ref(10);
const total = ref(0);
const loading = ref(false);
const failed = ref(false);
const optionsFailed = ref(false);
const showSearch = ref(true);
const pendingSchedule = shallowRef<{ id: string }>();
const pendingOperation = shallowRef<{ id: Id }>();
const { active, scope } = useFullSyncScope();
const request = useObjectRequest(() => scope.value);
const optionRequest = useObjectRequest(() => scope.value);
const actionRequest = useObjectRequest(() => scope.value);
const streamRequest = useObjectRequest(() => scope.value);
// 实时任务最近一次启动对应的调度实例状态，按任务编号存放；读不到时退回显示期望状态。
const streamInstances = ref<Record<string, FullSyncInstance['status']>>({});
function databaseInfo(id?: Id): Pick<DatabaseOption, 'iconPath' | 'name' | 'productId' | 'type'> {
  return databases.value.find((entry) => String(entry.id) === String(id)) ?? {
    name: id == null ? '-' : `数据连接 ${id}`,
    type: '未知类型',
  };
}
const usersById = computed(() => new Map(users.value.map((user) => [String(user.id), user])));
const creatorName = (id?: Id) => usersById.value.get(String(id))?.nickname || id?.toString();
const creatorPhone = (id?: Id) => usersById.value.get(String(id))?.mobile;
const editable = (row: Wizard) => ['DRAFT', 'FAILED'].includes(row.status);
// 周期任务的开关控制 DolphinScheduler 调度，实时任务的开关控制启动和停止，两者使用不同的接口和权限。
const canSchedule = (row: Wizard) => can('schedule') && isPublishedFullSync(row) &&
  row.config.executionMethod === 'CRON';
const canStream = (row: Wizard) => can('run') && isPublishedFullSync(row) && isRealtimeFullSync(row);
const pending = computed(() => !!pendingSchedule.value || !!pendingOperation.value);
const canRun = (row: Wizard) =>
  can('run') && isPublishedFullSync(row) && !isRealtimeFullSync(row);
const isOffline = (row: Wizard) =>
  row.status === 'SUBMITTED' && row.config.taskStatus === 0 && row.dsWorkflowCode != null;
const canPublish = (row: Wizard) => can('release') && (row.status === 'DRAFT' || isOffline(row));
// 待核对的任务，以及停在提交中太久、由服务端标记为可核对的任务。
const canReconcile = (row: Wizard) =>
  can('release') && (row.status === 'UNKNOWN' || row.reconcilable === true);
const streamStatus = (row: Wizard) => streamInstances.value[String(row.id)];
const streamEnded = (row: Wizard) => ['FAILURE', 'STOPPED', 'SUCCESS'].includes(streamStatus(row) ?? '');
/** 实例还在运行、启动或停止过程中；读不到实例状态时按期望状态判断。 */
const streamActive = (row: Wizard) => {
  if (row.dsInstanceId == null) return false;
  const status = streamStatus(row);
  return status ? !streamEnded(row) : row.config.scheduleEnabled === true;
};
function unpublishUnavailable(row: Wizard) {
  if (row.dsWorkflowCode == null) return '没有已发布的工作流';
  if (row.config.scheduleEnabled) return isRealtimeFullSync(row) ? '请先停止实时同步' : '请先关闭周期调度';
  if (isRealtimeFullSync(row) && streamActive(row)) return '请等待同步实例结束';
  return '';
}
const canUnpublish = (row: Wizard) => can('release') &&
  row.status === 'SUBMITTED' && !unpublishUnavailable(row);
function publicationHint(row: Wizard) {
  const status = fullSyncPublicationLabel(row);
  const reason = isPublishedFullSync(row) && unpublishUnavailable(row);
  if (reason) return `${status} · ${reason}`;
  if (canPublish(row)) return `${status} · 点击发布`;
  if (canUnpublish(row)) return `${status} · 点击取消发布`;
  return status;
}
// 期望在运行但实例已经结束：同步因失败或外部停止而中断，可以从断点恢复。
const canResume = (row: Wizard) => canStream(row) && row.config.scheduleEnabled === true && streamEnded(row);
const canResync = (row: Wizard) => canStream(row) && !streamActive(row);
function streamLabel(row: Wizard) {
  if (row.dsInstanceId == null) return '未启动';
  switch (streamStatus(row)) {
    case 'FAILURE': {
      return '已中断';
    }
    case 'RUNNING': {
      return row.config.scheduleEnabled ? '运行中' : '停止中';
    }
    case 'STOP_REQUESTED': {
      return '停止中';
    }
    case 'STOPPED':
    case 'SUCCESS': {
      return row.config.scheduleEnabled ? '已中断' : '已停止';
    }
    case 'WAITING': {
      return '启动中';
    }
    default: {
      return row.config.scheduleEnabled ? '已启动' : '已停止';
    }
  }
}
const scheduleText = (row: Wizard) => {
  if (isRealtimeFullSync(row)) return '实时同步';
  return row.config.executionMethod === 'CRON' ? cronSummary(row.config.cron) : '手动执行';
};
function scheduleTitle(row: Wizard) {
  const summary = scheduleText(row);
  const cron = row.config.cron;
  return row.config.executionMethod === 'CRON' && cron && summary !== cron
    ? `${summary}（${cron}）` : summary;
}
const isToggling = (row: Wizard) => pendingSchedule.value?.id === String(row.id);
const strategy = (value?: string) =>
  ({
    PARALLEL: '并行',
    SERIAL_WAIT: '串行等待',
    SERIAL_DISCARD: '串行抛弃',
    SERIAL_PRIORITY: '串行优先',
  })[value || 'SERIAL_WAIT'] || value;
async function load() {
  if (!active.value || !can('query')) return;
  const current = request.begin();
  loading.value = true;
  failed.value = false;
  try {
    const result = await getWizardPage({
      pageNo: pageNo.value,
      pageSize: pageSize.value,
      ...applied,
    });
    if (current()) {
      rows.value = result.list;
      total.value = result.total;
      selected.value = [];
      void gridApi.grid?.clearCheckboxRow();
      void loadStreamStates();
    }
  } catch {
    if (current()) failed.value = true;
  } finally {
    if (current()) loading.value = false;
  }
}
/** 读取当前页实时任务的实例状态；单个任务读取失败不影响其他任务，也不弹出错误提示。 */
async function loadStreamStates() {
  const current = streamRequest.begin();
  const targets = rows.value.filter((row) =>
    isRealtimeFullSync(row) && isPublishedFullSync(row) && row.dsInstanceId != null);
  const results = await Promise.allSettled(targets.map((row) =>
    getWizardInstance(row.id, row.dsInstanceId!, { silentError: true })));
  if (!current()) return;
  streamInstances.value = Object.fromEntries(targets.flatMap((row, index) => {
    const result = results[index];
    return result?.status === 'fulfilled' ? [[String(row.id), result.value.status]] : [];
  }));
}
async function loadOptions() {
  const current = optionRequest.begin();
  optionsFailed.value = false;
  try {
    const [databaseResult, userResult] = await Promise.allSettled([
      getDatabaseOptions(),
      getResponsibleUsers(),
    ]);
    if (!current()) return;
    if (databaseResult.status === 'fulfilled')
      databases.value = databaseResult.value;
    else optionsFailed.value = true;
    if (userResult.status === 'fulfilled') users.value = userResult.value;
  } catch {
    if (current()) optionsFailed.value = true;
  }
}
function search() {
  Object.assign(applied, filters);
  pageNo.value = 1;
  void load();
}
function reset() {
  filters.taskName = '';
  filters.sourceDatabaseId = undefined;
  filters.targetDatabaseId = undefined;
  search();
}
function openWizard(row?: Wizard) {
  void router.push({
    name: 'DataforgeFullSyncWizard',
    params: row ? { id: String(row.id) } : {},
    query: { mode: row ? 'edit' : 'create' },
  });
}
function details(row: Wizard, tab?: 'instances') {
  void router.push({
    name: 'DataforgeFullSyncDetail',
    params: { id: String(row.id) },
    query: tab ? { tab } : {},
  });
}
async function toggle(
  row: Wizard,
  checked: boolean,
) {
  const realtime = isRealtimeFullSync(row);
  const allowed = realtime ? canStream : canSchedule;
  if (pending.value || !allowed(row)) return;
  const current = actionRequest.begin();
  const attempt = { id: String(row.id) };
  pendingSchedule.value = attempt;
  try {
    const latest = await getWizard(row.id);
    if (!current()) return;
    // 执行方式或发布状态已经变化时只刷新，不按旧行的含义操作。
    if (isRealtimeFullSync(latest) !== realtime || !allowed(latest)) {
      await load();
      return;
    }
    const updated = realtime
      ? await streamWizard(latest.id, latest.revision, checked)
      : await scheduleWizard(latest.id, latest.revision, checked);
    if (current()) {
      const index = rows.value.findIndex(
        (entry) => String(entry.id) === String(row.id),
      );
      if (index !== -1) rows.value[index] = updated;
      if (updated.status !== 'UNKNOWN') {
        const enabled = updated.config.scheduleEnabled;
        const done = realtime
          ? `已提交${enabled ? '启动' : '停止'}，请稍后查看运行状态`
          : `调度已${enabled ? '开启' : '关闭'}`;
        message.success(done);
      }
      await load();
    }
  } catch {
    // 请求出错也要重新读取，调度器可能已收到请求。
    if (current()) await load();
  } finally {
    if (pendingSchedule.value === attempt) pendingSchedule.value = undefined;
  }
}
/**
 * 手动任务只做一次全量追加：执行过以后，只有上一次没有成功才能再次执行。
 * 读不到上次实例时仍让用户确认，是否允许由服务端判断。
 */
async function runOnce(row: Wizard) {
  if (row.repeatable === true || row.dsInstanceId == null) {
    performRuntimeAction(row, 'run');
    return;
  }
  if (pending.value || !canRun(row)) return;
  const current = actionRequest.begin();
  const attempt = { id: row.id };
  pendingOperation.value = attempt;
  let last: FullSyncInstance['status'] | undefined;
  try {
    last = (await getWizardInstance(row.id, row.dsInstanceId, { silentError: true })).status;
  } catch {
    // 实例可能已被调度器清理。
  } finally {
    if (pendingOperation.value === attempt) pendingOperation.value = undefined;
  }
  if (!current()) return;
  if (last === 'SUCCESS') {
    message.warning('上一次执行已经成功，手动任务只做一次全量追加；如需再次同步请新建任务');
  } else if (last === 'RUNNING' || last === 'WAITING' || last === 'STOP_REQUESTED') {
    message.warning('上一次执行尚未结束，请在同步实例中查看进度');
  } else {
    performRuntimeAction(row, 'rerun');
  }
}
function performRuntimeAction(
  row: Wizard,
  action: 'publish' | 'reconcile' | 'rerun' | 'resume' | 'resync' | 'run' | 'unpublish',
) {
  const operation = {
    unpublish: {
      allowed: canUnpublish, label: '取消发布', request: unpublishWizard,
      detail: '任务将返回草稿，可重新编辑配置。', success: '已取消发布，任务已返回草稿',
    },
    publish: {
      allowed: canPublish, label: isOffline(row) ? '重新发布' : '发布', request: publishWizard,
      detail: '将校验并发布当前配置。', success: '任务已发布',
    },
    reconcile: {
      allowed: canReconcile, label: '核对结果', request: reconcileWizard,
      detail: '从调度器读取当前状态。', success: '任务状态已恢复',
    },
    resume: {
      allowed: canResume, label: '恢复运行',
      request: (id: Id, revision: Id) => streamWizard(id, revision, true),
      detail: '将从上次同步到的位置继续。', success: '已提交启动，请稍后查看运行状态',
    },
    resync: {
      allowed: canResync, label: '重新同步',
      request: (id: Id, revision: Id) => streamWizard(id, revision, true, true),
      detail: row.config.cdcStartupMode === 'LATEST'
        ? '将放弃上次同步到的位置，只同步此后产生的变更，停止期间的变更不会补上。'
        : '将放弃上次同步到的位置，重新同步全部现有数据后继续同步变更。目标表已有的数据不会清空，按主键覆盖。',
      success: '已提交重新同步，请稍后查看运行状态',
    },
    run: {
      allowed: canRun, label: '执行一次', request: runWizardOnce,
      detail: '将使用当前发布配置写入已配置的目标表。', success: '已提交执行，请在同步实例中查看进度',
    },
    rerun: {
      allowed: canRun, label: '重新执行',
      request: (id: Id, revision: Id) => runWizardOnce(id, revision, true),
      detail: '上一次执行没有成功。重新执行会把全部表再追加一遍，已写入目标表的数据不会自动清理，请先清理后再执行。',
      success: '已提交执行，请在同步实例中查看进度',
    },
  }[action];
  if (pending.value || !operation.allowed(row)) return;
  const capturedScope = scope.value;
  Modal.confirm({
    title: `${operation.label}整库同步任务`,
    content: `确认${operation.label}「${row.config.taskName}」？${operation.detail}`,
    okText: operation.label,
    cancelText: '取消',
    async onOk() {
      if (scope.value !== capturedScope || pending.value || !operation.allowed(row)) return;
      const attempt = { id: row.id };
      pendingOperation.value = attempt;
      try {
        const updated = await operation.request(row.id, row.revision);
        if (scope.value !== capturedScope) return;
        if (action === 'publish' || action === 'unpublish') {
          const done = action === 'publish' ? isPublishedFullSync(updated) : updated.status === 'DRAFT';
          if (done) message.success(operation.success);
          else message.error(updated.lastError || `${operation.label}结果待核对，请查看最新任务状态。`);
        } else if (updated.status === 'SUBMITTED' || (action === 'reconcile' && updated.status !== 'UNKNOWN')) {
          message.success(operation.success);
        }
      } catch {
        // 请求层提示错误，执行结果以刷新后的服务端状态为准。
      } finally {
        if (scope.value === capturedScope) await load();
        if (pendingOperation.value === attempt) pendingOperation.value = undefined;
      }
    },
  });
}
function remove(items: Wizard[]) {
  if (!items.length || pending.value || !can('delete') || !items.every(editable)) return;
  const capturedScope = scope.value;
  // 启动过的实时任务在 PostgreSQL 来源上留有复制槽和发布，平台不会去来源库删除它们。
  const slots = items
    .filter((row) => isRealtimeFullSync(row) && (row.streamRunNo ?? 0) > 0 && row.streamSlotName)
    .map((row) => row.streamSlotName);
  Modal.confirm({
    title: '删除整库同步任务',
    content:
      `确认删除选中的 ${items.length} 个整库同步配置？` +
      (slots.length > 0
        ? `来源库是 PostgreSQL 时，复制槽和发布（${slots.join('、')}）不会随任务删除，请通知数据库管理员清理，否则来源库的日志会持续堆积。`
        : ''),
    okText: '删除',
    okButtonProps: { danger: true },
    cancelText: '取消',
    async onOk() {
      if (scope.value !== capturedScope || !can('delete') || pending.value) return;
      const attempt = { id: items[0]!.id };
      pendingOperation.value = attempt;
      try {
        for (const row of items) {
          if (scope.value !== capturedScope || !can('delete')) return;
          await deleteWizard(row.id, row.revision);
        }
        if (scope.value === capturedScope) {
          message.success('删除成功');
          if (rows.value.length === items.length && pageNo.value > 1)
            pageNo.value--;
        }
      } catch {
        // 请求层展示错误，刷新后可重新选择尚未删除的配置。
      } finally {
        if (scope.value === capturedScope) {
          selected.value = [];
          await load();
        }
        if (pendingOperation.value === attempt) pendingOperation.value = undefined;
      }
    },
  });
}
const [Grid, gridApi] = useVbenVxeGrid<Wizard>({
  gridOptions: {
    columns: [
      { type: 'checkbox', width: 45 },
      { field: 'id', title: '编号', width: 52 },
      {
        field: 'info',
        title: '任务信息',
        minWidth: 396,
        align: 'left',
        headerAlign: 'center',
        slots: { default: 'info' },
      },
      { field: 'link', title: '数据链路 (源 -> 目标)', minWidth: 370, slots: { default: 'link' } },
      { field: 'state', title: '运行状态', width: 148, align: 'left', slots: { default: 'state' } },
      {
        field: 'schedule',
        title: '策略与调度',
        width: 208,
        align: 'left',
        slots: { default: 'schedule' },
      },
      {
        field: 'responsible',
        title: '责任人',
        width: 116,
        align: 'left',
        slots: { default: 'responsible' },
      },
      {
        field: 'creator',
        title: '创建人',
        width: 116,
        align: 'left',
        slots: { default: 'creator' },
      },
      { field: 'createTime', title: '创建时间', width: 180, slots: { default: 'createTime' } },
      { field: 'actions', title: '操作', width: 220, fixed: 'right', showOverflow: false, slots: { default: 'actions' } },
    ],
    checkboxConfig: { checkMethod: ({ row }) => editable(row as Wizard) },
    data: [],
    height: 'auto',
    loading: false,
    pagerConfig: { enabled: false },
    proxyConfig: { enabled: false },
    rowConfig: { keyField: 'id', isHover: true },
    showOverflow: false,
    toolbarConfig: { refresh: true, refreshOptions: { queryMethod: load }, custom: true, zoom: false },
  } as VxeTableGridOptions<Wizard>,
  gridEvents: {
    checkboxChange: ({ records }: { records: Wizard[] }) => {
      selected.value = records.map((row) => String(row.id));
    },
    checkboxAll: ({ records }: { records: Wizard[] }) => {
      selected.value = records.map((row) => String(row.id));
    },
  },
});
watch(loading, (value) => gridApi.setLoading(value), { immediate: true });
// 启动和停止需要一点时间才会反映到调度实例上，过渡期间定时刷新实例状态。
const streamSettling = computed(() => rows.value.some((row) => {
  const status = streamStatus(row);
  return status === 'WAITING' || status === 'STOP_REQUESTED' ||
    (status === 'RUNNING' && row.config.scheduleEnabled !== true);
}));
watch([active, streamSettling], ([enabled, settling], _, onCleanup) => {
  if (!enabled || !settling) return;
  const timer = setInterval(() => void loadStreamStates(), 3000);
  onCleanup(() => clearInterval(timer));
});
watch(
  scope,
  () => {
    rows.value = [];
    streamInstances.value = {};
    databases.value = [];
    users.value = [];
    selected.value = [];
    pendingSchedule.value = undefined;
    pendingOperation.value = undefined;
    loading.value = false;
    failed.value = false;
    if (active.value) {
      void load();
      void loadOptions();
    }
  },
  { immediate: true },
);
</script>

<template>
    <Page auto-content-height content-class="qdata-fullsync fs-list-page">
      <div class="fs-page">
        <Alert
          v-if="!can('query')"
          type="warning"
          title="没有整库同步查询权限"
          show-icon
        />


        <form
          v-if="showSearch"
          class="fs-panel fs-search"
          @submit.prevent="search"
        >
          <label><span>任务名称</span><Input
              v-model:value="filters.taskName"
              placeholder="请输入任务名称"
              allow-clear
          /></label>
          <label><span>源数据库</span><Select
              v-model:value="filters.sourceDatabaseId"
              :options="options"
              placeholder="请选择源数据库"
              allow-clear
              show-search
              option-filter-prop="label"
          /></label>
          <label><span>目标数据库</span><Select
              v-model:value="filters.targetDatabaseId"
              :options="options"
              placeholder="请选择目标数据库"
              allow-clear
              show-search
              option-filter-prop="label"
          /></label>
          <div class="fs-search-actions">
            <Button html-type="submit" type="primary">
              查询
</Button><Button @click="reset">重置</Button>
          </div>
        </form>
        <section class="fs-panel fs-list-panel">
          <Grid class="fs-list-grid" table-title="整库同步任务列表" :table-data="rows">
            <template #toolbar-tools>
              <TableAction
                :actions="[
                  { label: '新增', type: 'primary', icon: ACTION_ICON.ADD, ifShow: can('create'), onClick: () => openWizard() },
                  { label: '批量删除', type: 'primary', danger: true, icon: ACTION_ICON.DELETE, ifShow: can('delete'), disabled: pending || !selected.length, onClick: () => remove(rows.filter((row) => selected.includes(String(row.id)))) },
                ]"
              />
              <NativeVxeButton
                class="ml-2"
                aria-label="显示或隐藏搜索"
                title="搜索"
                icon="vxe-icon-search"
                circle
                :status="showSearch ? 'primary' : undefined"
                :aria-pressed="showSearch"
                @click="showSearch = !showSearch"
              />
            </template>
              <template #info="{ row }">
                <div class="fs-task-title">
                  <button
                    type="button"
                    class="fs-link min-w-0 text-left hover:underline"
                    :title="row.config.taskName"
                    @click="details(row)"
                  >
                    <span class="truncate">{{ row.config.taskName }}</span>
                  </button>
                  <span class="fs-tag purple">同步{{ row.config.sourceSelectedTables?.length || 0 }}张表</span>
                  <span class="fs-tag blue">{{ FULL_SYNC_ENGINE_LABEL }}</span>
                </div>
                <div class="fs-secondary fs-description">
                  {{ row.config.description || '-' }}
                </div>
              </template>
              <template #link="{ row }">
                <div class="fs-data-link">
                  <template
                    v-for="(database, index) in [
                      databaseInfo(row.config.sourceDatabaseId),
                      databaseInfo(row.config.targetDatabaseId),
                    ]"
                    :key="index"
                  >
                    <ReferenceIcon v-if="index === 1" name="arrow" />
                    <Tooltip :title="database.name">
                      <span class="fs-db-name" :class="{ target: index === 1 }">
                        <ConnectionIcon
                          :icon-path="database.iconPath"
                          :type-code="database.productId || database.type"
                          :alt="database.type"
                          class="size-4 shrink-0"
                        />
                        <span class="line-clamp-2 min-w-0">{{ database.name }}</span>
                      </span>
                    </Tooltip>
                  </template>
                </div>
              </template>
              <template #state="{ row }">
                <div class="fs-cell-lines">
                  <div class="fs-state" :title="publicationHint(row)">
                    <span>任务状态:</span>
                    <Switch
                      :aria-label="`任务状态：${fullSyncPublicationLabel(row)}`"
                      size="small"
                      :checked="isPublishedFullSync(row)"
                      :disabled="pending || !(isPublishedFullSync(row) ? canUnpublish(row) : canPublish(row))"
                      @change="(checked) => performRuntimeAction(row, checked ? 'publish' : 'unpublish')"
                    />
                    <span v-if="row.status === 'FAILED' || row.status === 'SUBMITTING' || row.status === 'UNKNOWN'" class="fs-state-note">
                      {{ fullSyncPublicationLabel(row) }}
                    </span>
                  </div>
                  <div v-if="isRealtimeFullSync(row)" class="fs-state">
                    <span>实时同步:</span>
                    <Switch
                      aria-label="实时同步"
                      size="small"
                      :checked="row.config.scheduleEnabled === true"
                      :loading="isToggling(row)"
                      :disabled="pending || !canStream(row)"
                      @change="(value) => toggle(row, Boolean(value))"
                    />
                    <span v-if="isPublishedFullSync(row)" class="fs-state-note">{{ streamLabel(row) }}</span>
                  </div>
                  <div
                    v-else
                    class="fs-state"
                    :title="row.config.executionMethod === 'CRON' ? undefined : '手动执行任务无需开启调度'"
                  >
                    <span>调度状态:</span>
                    <Switch
                      aria-label="调度状态"
                      size="small"
                      :checked="row.config.executionMethod === 'CRON' && row.config.scheduleEnabled === true"
                      :loading="isToggling(row)"
                      :disabled="pending || !canSchedule(row)"
                      @change="(value) => toggle(row, Boolean(value))"
                    />
                  </div>
                </div>
              </template>
              <template #schedule="{ row }">
                <div class="fs-cell-lines">
                  <span>{{ strategy(row.config.executionStrategy) }}</span>
                  <div class="fs-schedule" :title="scheduleTitle(row)">
                    <ReferenceIcon name="clock" /><span>{{ scheduleText(row) }}</span>
                  </div>
                </div>
              </template>
              <template #responsible="{ row }">
                <div class="fs-cell-lines fs-contact">
                  <span :title="row.config.responsibleName">{{ row.config.responsibleName || '—' }}</span>
                  <span :title="row.config.responsiblePhone">{{ row.config.responsiblePhone || '—' }}</span>
                </div>
              </template>
              <template #creator="{ row }">
                <div class="fs-cell-lines fs-contact">
                  <span :title="creatorName(row.creator)">{{ creatorName(row.creator) || '—' }}</span>
                  <span :title="creatorPhone(row.creator)">{{ creatorPhone(row.creator) || '—' }}</span>
                </div>
              </template>
              <template #createTime="{ row }">
                {{
                  row.createTime
                    ? formatDate(row.createTime, 'YYYY-MM-DD HH:mm')
                    : '-'
                }}
              </template>
              <template #actions="{ row }">
                <TableAction
                  class="inline-flex items-center whitespace-nowrap"
                  :actions="[
                    {
                      label: '配置任务',
                      type: 'link',
                      icon: ACTION_ICON.EDIT,
                      ifShow: can('update'),
                      disabled: pending || !editable(row),
                      onClick: () => openWizard(row),
                    },
                    {
                      label: '详情',
                      type: 'link',
                      icon: ACTION_ICON.VIEW,
                      onClick: () => details(row),
                    },
                  ]"
                  :drop-down-actions="[
                    {
                      label: '执行一次',
                      type: 'link',
                      icon: 'lucide:play',
                      ifShow: can('run') && isPublishedFullSync(row) && !isRealtimeFullSync(row),
                      disabled: pending || !canRun(row),
                      onClick: () => runOnce(row),
                    },
                    {
                      label: '恢复运行',
                      type: 'link',
                      icon: 'lucide:play',
                      ifShow: canResume(row),
                      disabled: pending,
                      onClick: () => performRuntimeAction(row, 'resume'),
                    },
                    {
                      label: '重新同步',
                      type: 'link',
                      icon: 'lucide:refresh-cw',
                      ifShow: canStream(row),
                      disabled: pending || !canResync(row),
                      onClick: () => performRuntimeAction(row, 'resync'),
                    },
                    {
                      label: '同步实例',
                      type: 'link',
                      icon: 'lucide:clock',
                      ifShow: can('query') && hasFullSyncInstanceHistory(row),
                      onClick: () => details(row, 'instances'),
                    },
                    {
                      label: '核对结果',
                      type: 'link',
                      icon: ACTION_ICON.AUDIT,
                      ifShow: canReconcile(row),
                      disabled: pending,
                      onClick: () => performRuntimeAction(row, 'reconcile'),
                    },
                    {
                      label: '删除任务',
                      type: 'link',
                      danger: true,
                      icon: ACTION_ICON.DELETE,
                      ifShow: can('delete'),
                      disabled: pending || !editable(row),
                      onClick: () => remove([row]),
                    },
                  ]"
                />
              </template>
            <template #empty><div class="fs-empty">暂无记录</div></template>
            <template #pager>
              <ListPagination
            :current="pageNo"
            :page-size="pageSize"
            :page-size-options="[10, 20, 50, 100]"
            :total="total"
            @change="(page, size) => { pageNo = page; pageSize = size; load(); }"
              />
            </template>
          </Grid>
        </section>
      </div>
    </Page>
</template>
