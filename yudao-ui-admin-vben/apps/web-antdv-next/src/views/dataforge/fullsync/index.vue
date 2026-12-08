<script setup lang="ts">
import type { VxeTableGridOptions } from '#/adapter/vxe-table';
import type {
  DatabaseOption,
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
  fullSyncEngineLabel,
  getDatabaseOptions,
  getResponsibleUsers,
  getWizard,
  getWizardPage,
  hasFullSyncInstanceHistory,
  isActiveFullSync,
  isConvertibleFullSyncDraft,
  isManagedExecutionMode,
  isManagedFullSync,
  isPublishedFullSync,
  isRetiredFullSyncMode,
  offlineWizard,
  publishWizard,
  reconcileWizard,
  runWizardOnce,
  scheduleWizard,
} from '#/api/dataforge/fullsync';
import { ConnectionIcon } from '#/components/connection-icon';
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
function databaseInfo(id?: Id): Pick<DatabaseOption, 'iconPath' | 'name' | 'productId' | 'type'> {
  return databases.value.find((entry) => String(entry.id) === String(id)) ?? {
    name: id == null ? '-' : `数据连接 ${id}`,
    type: '未知类型',
  };
}
const creatorName = (id?: string) =>
  users.value.find((user) => String(user.id) === id)?.nickname || id || '-';
const creatorPhone = (id?: string) =>
  users.value.find((user) => String(user.id) === id)?.mobile;
const editable = (row: Wizard) => ['DRAFT', 'FAILED'].includes(row.status);
const canEdit = (row: Wizard) => editable(row) &&
  (isManagedFullSync(row) || !isManagedExecutionMode(row.config.executionMode)) &&
  (!isRetiredFullSyncMode(row.config.executionMode) || isConvertibleFullSyncDraft(row));
// DataX、DB Switch 已停用：原任务不能再运行、重新发布或开启调度，只保留关闭调度、下线和核对。
const canSchedule = (row: Wizard) => can('schedule') && isManagedFullSync(row) &&
  isPublishedFullSync(row) && row.config.executionMethod === 'CRON' &&
  (isActiveFullSync(row) || row.config.scheduleEnabled === true);
const pending = computed(() => !!pendingSchedule.value || !!pendingOperation.value);
const canRun = (row: Wizard) =>
  can('run') && isActiveFullSync(row) && isPublishedFullSync(row) &&
  (row.dsInstanceId == null || row.repeatable === true);
const canOffline = (row: Wizard) =>
  can('release') && isManagedFullSync(row) && isPublishedFullSync(row) &&
  !row.config.scheduleEnabled;
const canRepublish = (row: Wizard) =>
  can('release') && isActiveFullSync(row) && row.status === 'SUBMITTED' &&
  row.config.taskStatus === 0 && row.dsWorkflowCode != null;
const canReconcile = (row: Wizard) =>
  can('release') && isManagedFullSync(row) && row.status === 'UNKNOWN';
const wizardState = (row: Wizard) => ({
  DRAFT: '草稿',
  FAILED: '提交失败',
  SUBMITTED: row.config.taskStatus === 1 ? '已上线' : '已下线',
  SUBMITTING: '处理中',
  UNKNOWN: '结果待核对',
})[row.status] ?? row.status;
const isToggling = (row: Wizard) => pendingSchedule.value?.id === String(row.id);
const strategy = (value?: string) =>
  ({
    PARALLEL: '并行',
    SERIAL_WAIT: '串行等待',
    SERIAL_DISCARD: '串行抛弃',
    SERIAL_PRIORITY: '串行优先',
  })[value ?? 'PARALLEL'] || value;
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
    }
  } catch {
    if (current()) failed.value = true;
  } finally {
    if (current()) loading.value = false;
  }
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
  if (pending.value || !canSchedule(row) || (checked && !isActiveFullSync(row))) return;
  const current = actionRequest.begin();
  const attempt = { id: String(row.id) };
  pendingSchedule.value = attempt;
  try {
    const latest = await getWizard(row.id);
    if (!current()) return;
    if (!canSchedule(latest) || (checked && !isActiveFullSync(latest))) {
      await load();
      return;
    }
    const updated = await scheduleWizard(latest.id, latest.revision, checked);
    if (current()) {
      const index = rows.value.findIndex(
        (entry) => String(entry.id) === String(row.id),
      );
      if (index !== -1) rows.value[index] = updated;
      if (updated.status !== 'UNKNOWN') {
        message.success(updated.config.scheduleEnabled ? '调度已开启' : '调度已关闭');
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
function performRuntimeAction(row: Wizard, action: 'offline' | 'publish' | 'reconcile' | 'run') {
  const operation = {
    offline: {
      allowed: canOffline, label: '下线', request: offlineWizard,
      detail: '下线后无法发起新执行。', success: '任务已下线',
    },
    publish: {
      allowed: canRepublish, label: '重新发布', request: publishWizard,
      detail: '重新上线已发布的配置，周期调度需单独开启。', success: '任务已重新发布',
    },
    reconcile: {
      allowed: canReconcile, label: '核对结果', request: reconcileWizard,
      detail: '从调度器读取当前状态。', success: '任务状态已恢复',
    },
    run: {
      allowed: canRun, label: '执行一次', request: runWizardOnce,
      detail: '将使用当前发布配置写入已配置的目标表。', success: '已提交执行，请在同步实例中查看进度',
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
        if (updated.status === 'SUBMITTED' || (action === 'reconcile' && updated.status !== 'UNKNOWN')) {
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
  if (items.length === 0) return;
  const capturedScope = scope.value;
  Modal.confirm({
    title: '删除整库同步任务',
    content: `确认删除选中的 ${items.length} 个整库同步配置？`,
    okText: '删除',
    okButtonProps: { danger: true },
    cancelText: '取消',
    async onOk() {
      if (scope.value !== capturedScope || !can('delete')) return;
      try {
        for (const row of items) {
          if (scope.value !== capturedScope) return;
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
      { field: 'state', title: '运行状态', width: 156, slots: { default: 'state' } },
      {
        field: 'schedule',
        title: '策略与调度',
        width: 120,
        align: 'left',
        slots: { default: 'schedule' },
      },
      {
        field: 'responsible',
        title: '责任人',
        width: 100,
        align: 'left',
        slots: { default: 'responsible' },
      },
      {
        field: 'creator',
        title: '创建人',
        width: 100,
        align: 'left',
        slots: { default: 'creator' },
      },
      { field: 'createTime', title: '创建时间', width: 180, slots: { default: 'createTime' } },
      { field: 'actions', title: '操作', width: 192, fixed: 'right', showOverflow: false, slots: { default: 'actions' } },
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
watch(
  scope,
  () => {
    rows.value = [];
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
                  { label: '批量删除', type: 'primary', danger: true, icon: ACTION_ICON.DELETE, ifShow: can('delete'), disabled: !selected.length, onClick: () => remove(rows.filter((row) => selected.includes(String(row.id)))) },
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
                  <span class="fs-tag blue">{{ fullSyncEngineLabel(row) }}</span>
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
                <div class="fs-state">
                  任务状态: <span>{{ wizardState(row) }}</span>
                </div>
                <div
                  class="fs-state"
                  :title="
                    row.config.executionMethod === 'CRON'
                      ? undefined
                      : '手动执行任务无需开启调度'
                  "
                >
                  调度状态:
                  <Switch
                    aria-label="调度状态"
                    size="small"
                    :checked="
                      row.config.executionMethod === 'CRON' &&
                      row.config.scheduleEnabled === true
                    "
                    :loading="isToggling(row)"
                    :disabled="pending || !canSchedule(row)"
                    @change="(value) => toggle(row, Boolean(value))"
                  />
                </div>
              </template>
              <template #schedule="{ row }">
                <div>{{ strategy(row.config.executionStrategy) }}</div>
                <div class="fs-schedule">
                  <ReferenceIcon name="clock" />{{
                    row.config.executionMethod === 'CRON'
                      ? row.config.cron || '未配置调度周期'
                      : '手动执行'
                  }}
                </div>
              </template>
              <template #responsible="{ row }">
                <div>{{ row.config.responsibleName || '-' }}</div>
                <div class="fs-second-line">
                  {{ row.config.responsiblePhone || '-' }}
                </div>
              </template>
              <template #creator="{ row }">
                <div>{{ creatorName(row.creator) }}</div>
                <div v-if="creatorPhone(row.creator)" class="fs-second-line">
                  {{ creatorPhone(row.creator) }}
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
                      label: '详情',
                      type: 'link',
                      icon: ACTION_ICON.VIEW,
                      onClick: () => details(row),
                    },
                    {
                      label: '配置',
                      type: 'link',
                      icon: ACTION_ICON.CONFIG,
                      ifShow: can('update'),
                      disabled: !canEdit(row),
                      onClick: () => openWizard(row),
                    },
                  ]"
                  :drop-down-actions="[
                    {
                      label: '执行一次',
                      type: 'link',
                      icon: 'lucide:play',
                      ifShow: can('run') && isActiveFullSync(row) && isPublishedFullSync(row),
                      disabled: pending || !canRun(row),
                      onClick: () => performRuntimeAction(row, 'run'),
                    },
                    {
                      label: '同步实例',
                      type: 'link',
                      icon: 'lucide:clock',
                      ifShow: can('query') && hasFullSyncInstanceHistory(row),
                      onClick: () => details(row, 'instances'),
                    },
                    {
                      label: '下线',
                      type: 'link',
                      icon: 'lucide:circle-arrow-down',
                      ifShow: can('release') && isManagedFullSync(row) && isPublishedFullSync(row),
                      disabled: pending || !canOffline(row),
                      onClick: () => performRuntimeAction(row, 'offline'),
                    },
                    {
                      label: '重新发布',
                      type: 'link',
                      icon: ACTION_ICON.PUBLISH,
                      ifShow: canRepublish(row),
                      disabled: pending,
                      onClick: () => performRuntimeAction(row, 'publish'),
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
                      disabled: !editable(row),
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
