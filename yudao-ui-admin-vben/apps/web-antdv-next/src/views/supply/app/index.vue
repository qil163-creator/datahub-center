<script lang="ts" setup>
import type { VxeTableGridOptions } from '#/adapter/vxe-table';
import type { SupplyAppApi } from '#/api/supply/app';

import { computed, reactive } from 'vue';
import { useRouter } from 'vue-router';

import { useAccess } from '@vben/access';
import { confirm, Page, useVbenModal } from '@vben/common-ui';

import { Alert, message } from 'antdv-next';

import { ACTION_ICON, TableAction, useVbenVxeGrid } from '#/adapter/business-vxe-table';
import {
  deleteSupplyApp,
  getSupplyAppPage,
  resetSupplyAppSecret,
  updateSupplyAppStatus,
} from '#/api/supply/app';
import { $t } from '#/locales';
import { parseResourceId } from '#/utils/resource-id';
import TextPreview from '#/views/governance/common/text-preview.vue';

import { useGridColumns, useGridFormSchema } from './data';
import Form from './modules/form.vue';

defineOptions({ name: 'SupplyApp' });

const router = useRouter();
const { hasAccessByCodes } = useAccess();
const canQuery = computed(() => hasAccessByCodes(['supply:app:query']));
const canReadAppKey = computed(() => hasAccessByCodes(['supply:app:update']));
const pendingStatus = reactive(new Set<string>());
const [FormModal, formModalApi] = useVbenModal({
  connectedComponent: Form,
  destroyOnClose: true,
});

const [SecretPreview, secretPreviewApi] = useVbenModal({
  connectedComponent: TextPreview,
  destroyOnClose: true,
});

function handleRefresh() {
  gridApi.query();
}

function handleCreate() {
  formModalApi.setData(null).open();
}

function handleEdit(row: SupplyAppApi.App) {
  formModalApi.setData(row).open();
}

function handleDetail(row: SupplyAppApi.App) {
  const id = parseResourceId(row.id);
  if (!id) {
    message.warning('应用编号无效，请刷新列表后重试');
    return;
  }
  void router.push({ name: 'SupplyAppDetailPage', params: { id } });
}

function onFormSuccess(created?: SupplyAppApi.App) {
  handleRefresh();
  if (created?.appKey) {
    secretPreviewApi
      .setData({
        title: '应用已创建',
        text: `AppKey：${created.appKey}\nAppSecret：${created.secret ?? ''}`,
      })
      .open();
  }
}

async function handleResetSecret(row: SupplyAppApi.App) {
  try {
    await confirm(
      `确认要重置"${row.name}"的应用秘钥吗？重置后旧秘钥立即失效。`,
    );
  } catch {
    return;
  }
  const secret = await resetSupplyAppSecret(row.id!);
  secretPreviewApi
    .setData({
      title: '秘钥已重置',
      text: `新秘钥：${secret}`,
    })
    .open();
  handleRefresh();
}

async function changeAppStatus(row: SupplyAppApi.App, next: 0 | 1) {
  const id = parseResourceId(row.id);
  if (!id) {
    message.warning('应用编号无效，请刷新列表后重试');
    return;
  }
  if (pendingStatus.has(id)) return;
  pendingStatus.add(id);
  try {
    await updateSupplyAppStatus(id, next);
    message.success(next === 0 ? '应用已暂停' : '应用已恢复');
    await gridApi.query();
  } finally {
    pendingStatus.delete(id);
  }
}

async function handleDelete(row: SupplyAppApi.App) {
  const hideLoading = message.loading({
    content: $t('ui.actionMessage.deleting', [row.name || row.id]),
    duration: 0,
  });
  try {
    await deleteSupplyApp(row.id!);
    message.success($t('ui.actionMessage.deleteSuccess', [row.name || row.id]));
    handleRefresh();
  } finally {
    hideLoading();
  }
}

const [Grid, gridApi] = useVbenVxeGrid({
  formOptions: {
    schema: useGridFormSchema(),
  },
  gridOptions: {
    columns: useGridColumns(),
    height: 'auto',
    showHeaderOverflow: 'tooltip',
    proxyConfig: {
      ajax: {
        query: async ({ page }, formValues) => {
          if (!canQuery.value) return { list: [], total: 0 };
          return await getSupplyAppPage({
            pageNo: page.currentPage,
            pageSize: page.pageSize,
            ...formValues,
          });
        },
      },
    },
    rowConfig: {
      keyField: 'id',
      isHover: true,
    },
    toolbarConfig: {
      refresh: true,
      search: true,
    },
  } as VxeTableGridOptions<SupplyAppApi.App>,
});
</script>

<template>
  <Page auto-content-height>
    <FormModal @success="onFormSuccess" />
    <SecretPreview />
    <Alert v-if="!canQuery" type="warning" message="无应用查询权限" />
    <Grid :key="String(canQuery)" class="supply-app-grid" table-title="应用列表">
      <template #app-key="{ row }">
        {{ canReadAppKey ? row.appKey || '-' : '无查看权限' }}
      </template>
      <template #toolbar-tools>
        <TableAction
          :actions="[
            {
              label: $t('common.create'),
              type: 'primary',
              icon: ACTION_ICON.ADD,
              auth: ['supply:app:create'],
              onClick: handleCreate,
            },
          ]"
        />
      </template>
      <template #actions="{ row }">
        <TableAction
          :actions="[
            {
              label: '详情',
              type: 'link',
              icon: ACTION_ICON.VIEW,
              auth: ['supply:app:query'],
              onClick: handleDetail.bind(null, row),
            },
            {
              label: $t('common.edit'),
              type: 'link',
              icon: ACTION_ICON.EDIT,
              auth: ['supply:app:update'],
              onClick: handleEdit.bind(null, row),
            },
          ]"
          :drop-down-actions="[
            {
              label: row.appStatus === 1 ? '暂停应用' : '恢复应用',
              icon: row.appStatus === 1 ? 'lucide:pause' : 'lucide:play',
              auth: ['supply:app:update'],
              ifShow: row.appStatus === 0 || row.appStatus === 1,
              disabled: pendingStatus.has(String(row.id)),
              popConfirm: {
                title: row.appStatus === 1
                  ? `确认暂停“${row.name}”吗？暂停后，该应用的 API 授权立即停用。`
                  : `确认恢复“${row.name}”吗？恢复后，仍在有效期内的授权可继续使用。`,
                confirm: changeAppStatus.bind(null, row, row.appStatus === 1 ? 0 : 1),
              },
            },
            {
              label: '重置秘钥',
              type: 'link',
              icon: 'lucide:key-round',
              auth: ['supply:app:update'],
              onClick: handleResetSecret.bind(null, row),
            },
            {
              label: $t('common.delete'),
              type: 'link',
              danger: true,
              icon: ACTION_ICON.DELETE,
              auth: ['supply:app:delete'],
              popConfirm: {
                title: $t('ui.actionMessage.deleteConfirm', [
                  row.name || row.id,
                ]),
                confirm: handleDelete.bind(null, row),
              },
            },
          ]"
        />
      </template>
    </Grid>
  </Page>
</template>

<style scoped>
.supply-app-grid :deep(.vxe-body--column) {
  font-size: 12px;
}
</style>
