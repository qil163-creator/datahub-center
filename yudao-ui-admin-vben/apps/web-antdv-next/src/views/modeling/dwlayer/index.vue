<script lang="ts" setup>
import type { FoundationDwLayerApi } from '#/api/modeling/dwlayer';

import {
  computed,
  onActivated,
  onBeforeUnmount,
  onDeactivated,
  ref,
  watch,
} from 'vue';
import { useRouter } from 'vue-router';

import { useAccess } from '@vben/access';
import { confirm, Page, useVbenModal } from '@vben/common-ui';
import { CommonStatusEnum, DICT_TYPE } from '@vben/constants';
import { getDictOptions } from '@vben/hooks';
import { IconifyIcon } from '@vben/icons';
import { useAccessStore, useUserStore } from '@vben/stores';

import { Button, Empty, message, Skeleton, Tag } from 'antdv-next';

import { ACTION_ICON, TableAction } from '#/adapter/vxe-table';
import {
  deleteDwLayer,
  getDwLayerList,
  updateDwLayerStatus,
} from '#/api/modeling/dwlayer';
import { useObjectRequest } from '#/hooks/use-object-request';
import {
  DASHBOARD_TARGETS,
  useDashboardNav,
} from '#/views/dashboard/shared/route-resolver';

import { getLayerCreateDefaults } from './data';
import Architecture from './modules/architecture.vue';
import Detail from './modules/detail.vue';
import Form from './modules/form.vue';

defineOptions({ name: 'DwLayer' });

const access = useAccessStore();
const user = useUserStore();
const { hasAccessByCodes } = useAccess();
const { resolve } = useDashboardNav();
const router = useRouter();
const rows = ref<FoundationDwLayerApi.DwLayer[]>([]);
const loading = ref(false);
const failed = ref(false);
const active = ref(true);
let contextRevision = 0;
const busyIds = ref(new Set<string>());
const scope = computed(() =>
  JSON.stringify([
    user.userInfo?.userId,
    user.userRoles,
    access.accessCodes,
    access.accessToken,
    access.refreshToken,
  ]),
);

const [FormModal, formModalApi] = useVbenModal({
  connectedComponent: Form,
  destroyOnClose: true,
});
const [DetailModal, detailModalApi] = useVbenModal({
  connectedComponent: Detail,
  destroyOnClose: true,
});

function resetLayers() {
  rows.value = [];
  busyIds.value = new Set();
  loading.value = false;
  failed.value = false;
}
const requests = useObjectRequest(() => scope.value, resetLayers);

function closeOverlays() {
  formModalApi.close?.();
  detailModalApi.close?.();
}

async function loadLayers() {
  const current = requests.begin();
  if (!active.value || !access.accessToken) {
    resetLayers();
    return;
  }
  loading.value = true;
  failed.value = false;
  try {
    const result = await getDwLayerList({});
    if (current()) rows.value = result;
  } catch {
    if (current()) {
      rows.value = [];
      failed.value = true;
    }
  } finally {
    if (current()) loading.value = false;
  }
}

watch(
  scope,
  (_, previousScope) => {
    contextRevision += 1;
    if (previousScope !== undefined) closeOverlays();
    void loadLayers();
  },
  { immediate: true, flush: 'sync' },
);
onDeactivated(() => {
  contextRevision += 1;
  active.value = false;
  requests.begin();
  closeOverlays();
  resetLayers();
});
onBeforeUnmount(() => {
  active.value = false;
  contextRevision += 1;
});
onActivated(() => {
  if (!active.value) {
    active.value = true;
    void loadLayers();
  }
});

/** 分层分类字典按需读取，字典异步就绪后标签与排序随之更新 */
const categoryOptions = computed(() =>
  getDictOptions(DICT_TYPE.MODELING_DW_LAYER_CATEGORY, 'string'),
);
/** 先按分类在字典中的顺序，再按分层排序；字典中缺失的分类排在最后 */
const layers = computed(() => {
  const order = new Map(
    categoryOptions.value.map((option, index) => [String(option.value), index]),
  );
  const rank = (row: FoundationDwLayerApi.DwLayer) =>
    order.get(row.category ?? '') ?? order.size;
  return rows.value.toSorted(
    (left, right) =>
      rank(left) - rank(right) ||
      (left.sortOrder ?? 0) - (right.sortOrder ?? 0),
  );
});
const modelPath = computed(() =>
  hasAccessByCodes(['modeling:model:query'])
    ? resolve(DASHBOARD_TARGETS.logicModel)
    : undefined,
);
function categoryName(row: FoundationDwLayerApi.DwLayer) {
  if (!row.category) return '未分类';
  return (
    categoryOptions.value.find((option) => option.value === row.category)
      ?.label ?? row.category
  );
}
function modelCount(row: FoundationDwLayerApi.DwLayer) {
  return row.logicModelCountAvailable &&
    row.logicModelCount !== null &&
    row.logicModelCount !== undefined
    ? BigInt(row.logicModelCount).toLocaleString('zh-CN')
    : '—';
}
function handleCreate() {
  formModalApi.setData(getLayerCreateDefaults()).open();
}
function handleEdit(row: FoundationDwLayerApi.DwLayer) {
  formModalApi.setData({ id: row.id }).open();
}
function handleDetail(row: FoundationDwLayerApi.DwLayer) {
  detailModalApi.setData({ id: row.id }).open();
}
function viewModels(row: FoundationDwLayerApi.DwLayer) {
  if (modelPath.value)
    void router.push({
      path: modelPath.value,
      query: { layerId: String(row.id) },
    });
}
async function handleDelete(row: FoundationDwLayerApi.DwLayer) {
  const context = contextRevision;
  const key = String(row.id);
  if (busyIds.value.has(key)) return;
  busyIds.value.add(key);
  try {
    await deleteDwLayer(row.id);
    if (active.value && context === contextRevision) {
      message.success('删除成功');
      await loadLayers();
    }
  } finally {
    if (context === contextRevision) busyIds.value.delete(key);
  }
}

async function handleStatus(row: FoundationDwLayerApi.DwLayer) {
  const context = contextRevision;
  const key = String(row.id);
  if (busyIds.value.has(key)) return;
  const next =
    row.status === CommonStatusEnum.ENABLE
      ? CommonStatusEnum.DISABLE
      : CommonStatusEnum.ENABLE;
  const text = next === CommonStatusEnum.ENABLE ? '启用' : '停用';
  try {
    await confirm(`确认${text}「${row.layerName ?? ''}」吗？`);
  } catch {
    return;
  }
  if (context !== contextRevision || !active.value) return;
  busyIds.value.add(key);
  try {
    await updateDwLayerStatus(row.id, next);
    if (active.value && context === contextRevision) {
      message.success(`${text}成功`);
      await loadLayers();
    }
  } finally {
    if (context === contextRevision) busyIds.value.delete(key);
  }
}
</script>

<template>
  <Page auto-content-height content-class="bg-background-deep">
    <FormModal @success="loadLayers" />
    <DetailModal />
    <div class="warehouse-page">
      <Architecture />
      <section
        class="warehouse-configuration"
        aria-labelledby="configuration-title"
      >
        <header class="configuration-heading">
          <div class="configuration-title">
            <h2 id="configuration-title">分层配置</h2>
            <span>维护分层名称、说明、负责人及表前缀，查看各层关联的真实逻辑模型。</span>
          </div>
          <div class="configuration-actions">
            <Button
              :loading="loading"
              aria-label="刷新分层"
              @click="loadLayers"
            >
              <template #icon>
                <IconifyIcon icon="lucide:refresh-cw" />
              </template>
</Button><Button
              v-if="hasAccessByCodes(['modeling:dwlayer:create'])"
              type="primary"
              @click="handleCreate"
            >
              <template #icon><IconifyIcon icon="lucide:plus" /></template>新增
            </Button>
          </div>
        </header>
      </section>
      <div v-if="loading" class="layer-grid">
        <div
          v-for="item in 6"
          :key="item"
          class="layer-card layer-card--loading"
        >
          <Skeleton active :paragraph="{ rows: 4 }" />
        </div>
      </div>
      <div v-else-if="!failed && layers.length === 0" class="warehouse-empty">
        <Empty description="暂无分层配置" /><Button
          v-if="hasAccessByCodes(['modeling:dwlayer:create'])"
          type="primary"
          @click="handleCreate"
        >
          <template #icon><IconifyIcon icon="lucide:plus" /></template>
          新增分层
        </Button>
      </div>
      <div v-else-if="!failed" class="layer-grid">
        <article v-for="row in layers" :key="String(row.id)" class="layer-card">
          <header class="layer-card__heading">
            <div>
              <strong>{{ row.layerCode || '—' }}</strong><span class="layer-card__separator">|</span>
              <h3>{{ row.layerName }}</h3>
            </div>
            <Tag
              v-if="row.status !== CommonStatusEnum.ENABLE"
              class="layer-status"
            >
              停用
</Tag><span v-else class="layer-category" :title="categoryName(row)">{{
              categoryName(row)
            }}</span>
          </header>
          <p class="layer-card__description" :title="row.description">
            {{
              row.description ||
              '暂无分层说明，可在修改中完善此分层的职责与使用约定。'
            }}
          </p>
          <div class="layer-card__metrics">
            <div>
              <span class="layer-metric-icon"><IconifyIcon icon="lucide:boxes" /></span>
              <div>
                <strong
                  :title="
                    row.logicModelCountAvailable
                      ? String(row.logicModelCount ?? '')
                      : '暂无逻辑模型查询权限'
                  "
                  >{{ modelCount(row)
                  }}<small v-if="row.logicModelCountAvailable">
                    个</small></strong><span>逻辑模型数</span>
              </div>
            </div>
            <div>
              <span class="layer-metric-icon"><IconifyIcon icon="lucide:clipboard-list" /></span>
              <div>
                <strong :title="row.tablePrefix">{{
                  row.tablePrefix || '—'
                }}</strong><span>表前缀</span>
              </div>
            </div>
            <div>
              <span class="layer-metric-icon"><IconifyIcon icon="lucide:user-round" /></span>
              <div>
                <strong :title="row.ownerName ?? undefined">{{
                  row.ownerName ||
                  (row.ownerUserId ? `用户 ${row.ownerUserId}` : '未设置')
                }}</strong><span>负责人</span>
              </div>
            </div>
          </div>
          <footer class="layer-card__actions">
            <TableAction
              :actions="[
                {
                  label: '查看模型',
                  type: 'link',
                  icon: 'lucide:file-text',
                  auth: ['modeling:model:query'],
                  ifShow: !!modelPath && row.logicModelCountAvailable,
                  onClick: () => viewModels(row),
                },
                {
                  label: '详情',
                  type: 'link',
                  icon: ACTION_ICON.VIEW,
                  auth: ['modeling:dwlayer:query'],
                  onClick: () => handleDetail(row),
                },
                {
                  label: '修改',
                  type: 'link',
                  icon: ACTION_ICON.EDIT,
                  auth: ['modeling:dwlayer:update'],
                  disabled: busyIds.has(String(row.id)),
                  onClick: () => handleEdit(row),
                },
              ]"
              :drop-down-actions="[
                {
                  label:
                    row.status === CommonStatusEnum.ENABLE ? '停用' : '启用',
                  icon:
                    row.status === CommonStatusEnum.ENABLE
                      ? 'lucide:circle-off'
                      : 'lucide:circle-check',
                  auth: ['modeling:dwlayer:update'],
                  disabled: busyIds.has(String(row.id)),
                  onClick: () => handleStatus(row),
                },
                {
                  label: '删除',
                  icon: ACTION_ICON.DELETE,
                  danger: true,
                  auth: ['modeling:dwlayer:delete'],
                  ifShow: row.isBuiltin !== 1,
                  disabled:
                    row.status === CommonStatusEnum.ENABLE ||
                    busyIds.has(String(row.id)),
                  popConfirm: {
                    title: `确认删除「${row.layerName}」？`,
                    confirm: () => handleDelete(row),
                  },
                },
              ]"
            />
          </footer>
        </article>
      </div>
    </div>
  </Page>
</template>

<style scoped>
.warehouse-page {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-height: 100%;
  padding-bottom: 14px;
  background: hsl(var(--background-deep));
}

.warehouse-configuration {
  background: hsl(var(--card));
  border-radius: 4px;
}

.configuration-heading {
  display: flex;
  gap: 12px;
  align-items: center;
  justify-content: space-between;
  padding: 16px 18px;
}

.configuration-title {
  display: flex;
  gap: 12px;
  align-items: center;
  min-width: 0;
}

.configuration-heading h2 {
  display: flex;
  gap: 8px;
  align-items: center;
  margin: 0;
  font-size: 16px;
  font-weight: 500;
  white-space: nowrap;
}

.configuration-heading h2::before {
  width: 4px;
  height: 14px;
  content: '';
  background: #4966ff;
  border-radius: 4px;
}

.configuration-title > span {
  font-size: 12px;
  color: hsl(var(--muted-foreground));
}

.configuration-actions {
  display: flex;
  flex-shrink: 0;
  gap: 10px;
  align-items: center;
}

.layer-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 14px;
}

.layer-card {
  display: flex;
  flex-direction: column;
  min-width: 0;
  background: hsl(var(--card));
  border: 1px solid hsl(var(--border) / 35%);
  border-radius: 4px;
}

.layer-card--loading {
  min-height: 225px;
  padding: 20px;
}

.layer-card__heading {
  display: flex;
  gap: 12px;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  background: linear-gradient(
    90deg,
    color-mix(in srgb, hsl(var(--card)) 96%, #4966ff),
    hsl(var(--card))
  );
}

.layer-card__heading > div {
  display: flex;
  gap: 8px;
  align-items: center;
  min-width: 0;
}

.layer-card__heading strong {
  font-size: 18px;
  font-weight: 600;
  color: #4966ff;
}

.layer-card__separator {
  color: #b6bfd7;
}

.layer-card__heading h3 {
  margin: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  font-size: 14px;
  font-weight: 500;
  color: hsl(var(--foreground));
  white-space: nowrap;
}

.layer-category {
  max-width: 25%;
  overflow: hidden;
  text-overflow: ellipsis;
  font-size: 12px;
  color: hsl(var(--muted-foreground));
  white-space: nowrap;
}

.layer-status {
  flex-shrink: 0;
  margin: 0;
  font-size: 12px;
}

.layer-card__description {
  display: -webkit-box;
  min-height: 54px;
  padding: 8px 16px 0;
  margin: 0;
  overflow: hidden;
  -webkit-line-clamp: 2;
  font-size: 12px;
  line-height: 1.8;
  color: hsl(var(--muted-foreground));
  -webkit-box-orient: vertical;
}

.layer-card__metrics {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
  padding: 20px 16px;
}

.layer-card__metrics > div {
  display: flex;
  gap: 8px;
  align-items: center;
  min-width: 0;
}

.layer-metric-icon {
  display: grid;
  flex-shrink: 0;
  place-items: center;
  width: 29px;
  height: 29px;
  font-size: 17px;
  color: #5e79fa;
  background: color-mix(in srgb, hsl(var(--card)) 95%, #4966ff);
  border-radius: 4px;
}

.layer-card__metrics > div > div {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.layer-card__metrics strong {
  overflow: hidden;
  text-overflow: ellipsis;
  font-size: 14px;
  font-weight: 400;
  white-space: nowrap;
}

.layer-card__metrics small {
  font-size: 12px;
}

.layer-card__metrics div > span:not(.layer-metric-icon) {
  font-size: 12px;
  color: hsl(var(--muted-foreground));
}

.layer-card__actions {
  display: flex;
  justify-content: flex-end;
  padding: 7px 12px;
  margin-top: auto;
  border-top: 1px solid hsl(var(--border) / 40%);
}

.layer-card__actions :deep(.ant-btn) {
  font-size: 14px;
}

.warehouse-empty {
  display: flex;
  flex-direction: column;
  gap: 15px;
  align-items: center;
  padding: 45px 20px;
  background: hsl(var(--card));
  border-radius: 4px;
}

@media (max-width: 1250px) {
  .layer-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .configuration-heading {
    flex-wrap: wrap;
  }
}

@media (max-width: 720px) {
  .configuration-title {
    flex-direction: column;
    gap: 6px;
    align-items: flex-start;
  }

  .layer-grid {
    grid-template-columns: 1fr;
  }

  .configuration-actions {
    margin-left: auto;
  }

  .layer-card__metrics {
    padding: 18px 16px;
  }
}
</style>
