<script lang="ts" setup>
import type { OperationState, WriteOperation } from '#/api/supply/operation';

import { computed, onBeforeUnmount, ref, watch } from 'vue';

import { useAccess } from '@vben/access';
import { IconifyIcon } from '@vben/icons';
import { useAccessStore } from '@vben/stores';

import {
  Alert,
  Button,
  Card,
  Descriptions,
  DescriptionsItem,
  Form,
  FormItem,
  Input,
  message,
  Modal,
  Select,
  Space,
  Tag,
} from 'antdv-next';

import {
  getWriteOperations,
  resolveWriteOperation,
} from '#/api/supply/operation';
import TableViewport from '#/components/table-viewport/index.vue';

import { formatSupplyDateTime } from '../../utils/format';
import { createLatestGuard } from '../../utils/latest';

defineOptions({ name: 'SupplyWriteOperation' });
const access = useAccessStore();
const { hasAccessByCodes } = useAccess();
const hasResolvePermission = computed(() =>
  hasAccessByCodes(['supply:data-api:operation-resolve']),
);
const guard = createLatestGuard();
let alive = true;
const rows = ref<WriteOperation[]>([]);
const state = ref<OperationState>();
const apiId = ref('');
const operationKey = ref('');
const loading = ref(false);
const more = ref(false);
const afterId = ref<number | string>();
const selected = ref<WriteOperation>();
const decision = ref<'CONFIRMED_NOT_APPLIED' | 'CONFIRMED_SUCCEEDED'>(
  'CONFIRMED_SUCCEEDED',
);
const reason = ref('');
const evidence = ref('');
const saving = ref(false);
const labels: Record<OperationState, string> = {
  RUNNING: '执行中',
  SUCCEEDED: '已确认成功',
  UNKNOWN: '结果未知',
  CONFIRMED_SUCCEEDED: '人工确认成功',
  CONFIRMED_NOT_APPLIED: '人工确认未写入',
};
const options = Object.entries(labels).map(([value, label]) => ({
  value,
  label,
}));
const canResolve = computed(
  () => selected.value?.state === 'UNKNOWN' && hasResolvePermission.value,
);

async function load(reset = true) {
  if (!alive) return;
  if (apiId.value && !/^[1-9]\d*$/.test(apiId.value)) {
    message.warning('API编号应为正整数');
    return;
  }
  if (reset) afterId.value = undefined;
  const stale = guard.next();
  loading.value = true;
  try {
    const result = await getWriteOperations({
      apiId: apiId.value || undefined,
      operationKey: operationKey.value.trim() || undefined,
      state: state.value,
      afterId: afterId.value,
    });
    if (stale()) return;
    rows.value = result.slice(0, 50);
    more.value = result.length > 50;
  } finally {
    if (!stale()) loading.value = false;
  }
}
function nextPage() {
  afterId.value = rows.value.at(-1)?.id;
  void load(false);
}
function open(row: WriteOperation) {
  selected.value = row;
  reason.value = '';
  evidence.value = '';
  decision.value = 'CONFIRMED_SUCCEEDED';
}
async function save() {
  if (!alive || !selected.value || saving.value || !canResolve.value) return;
  if (!reason.value.trim() || !evidence.value.trim()) {
    message.warning('请填写核查原因及目标库核查证据引用');
    return;
  }
  const session = `${access.accessToken}/${access.refreshToken}`;
  saving.value = true;
  try {
    await resolveWriteOperation({
      id: selected.value.id,
      decision: decision.value,
      reason: reason.value.trim(),
      evidence: evidence.value.trim(),
    });
    if (!alive || session !== `${access.accessToken}/${access.refreshToken}`)
      return;
    message.success('已记录核查结论，原业务操作编号仍不会再次执行');
    selected.value = undefined;
    await load();
  } finally {
    saving.value = false;
  }
}
watch(
  () => `${access.accessToken}/${access.refreshToken}`,
  () => {
    guard.invalidate();
    rows.value = [];
    selected.value = undefined;
    afterId.value = undefined;
    void load();
  },
  { immediate: true },
);
onBeforeUnmount(() => {
  alive = false;
  guard.invalidate();
});
</script>

<template>
  <div class="flex h-full min-h-0 flex-1 flex-col overflow-hidden">
    <Alert
      class="mb-4 shrink-0"
      type="info"
      show-icon
      message="同一业务操作编号只受理一次。结果未知时先核查目标库，不能换编号盲目重试；人工核查只登记证据，不重新执行SQL。"
    />
    <Card
      class="min-h-0 flex-1 overflow-hidden"
      :styles="{
        body: {
          display: 'flex',
          flexDirection: 'column',
          height: '100%',
          minHeight: 0,
          overflow: 'hidden',
        },
      }"
    >
      <Space class="mb-4 shrink-0" wrap>
        <Input
          v-model:value="apiId"
          placeholder="API编号"
          allow-clear
          aria-label="API编号"
        />
        <Select
          v-model:value="state"
          :options="options"
          placeholder="操作状态"
          allow-clear
          class="w-48"
        />
        <Input
          v-model:value="operationKey"
          placeholder="业务操作编号（精确匹配）"
          :maxlength="128"
          allow-clear
          aria-label="业务操作编号"
        />
        <Button type="primary" :loading="loading" @click="load()">查询</Button>
      </Space>
      <TableViewport
        class="supply-font-table"
        :data-source="rows"
        :loading="loading"
        :pagination="false"
        row-key="id"
        :scroll="{ x: 1200 }"
        :columns="[
          { title: '操作编号', dataIndex: 'operationKey', width: 240 },
          { title: 'API / 应用', key: 'identity', width: 180 },
          { title: '发布编号', dataIndex: 'releaseId', width: 150 },
          { title: '状态', key: 'state', width: 150 },
          { title: '追踪编号', dataIndex: 'traceId', width: 180 },
          { title: '受理时间', key: 'time', width: 180 },
          { title: '操作', key: 'action', width: 180, fixed: 'right' },
        ]"
      >
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'identity'">
            {{ record.apiId }} / {{ record.appId }}
          </template>
          <Tag
            v-else-if="column.key === 'state'"
            :color="record.state === 'UNKNOWN' ? 'warning' : 'default'"
          >
            {{ labels[record.state as OperationState] ?? record.state }}
          </Tag>
          <template v-else-if="column.key === 'time'">
            {{ formatSupplyDateTime(record.createTime) }}
          </template>
          <Button
            v-else-if="column.key === 'action'"
            type="link"
            @click="open(record)"
          >
            <template #icon><IconifyIcon icon="lucide:file-search" /></template>
            {{
              hasResolvePermission && record.state === 'UNKNOWN'
                ? '详情 / 核查'
                : '详情'
            }}
          </Button>
        </template>
      </TableViewport>
      <Space class="mt-4 shrink-0">
        <Button :disabled="loading || !afterId" @click="load()">
          回到最新
        </Button>
        <Button :disabled="loading || !more" @click="nextPage"> 下一页 </Button>
      </Space>
    </Card>
    <Modal
      :open="!!selected"
      :title="canResolve ? '写操作核查' : '写操作详情'"
      :width="640"
      :footer="null"
      :mask-closable="!saving"
      :closable="!saving"
      @cancel="selected = undefined"
    >
      <template v-if="selected">
        <Descriptions class="my-4" bordered size="small" :column="1">
          <DescriptionsItem label="业务操作编号">
            <span class="break-all">{{ selected.operationKey }}</span>
          </DescriptionsItem>
          <DescriptionsItem label="操作状态">
            <Tag
              class="m-0!"
              :color="selected.state === 'UNKNOWN' ? 'warning' : 'default'"
            >
              {{ labels[selected.state] ?? selected.state }}
            </Tag>
          </DescriptionsItem>
          <template v-if="selected.resolvedAt">
            <DescriptionsItem label="核查人">
              {{ selected.resolvedBy }}
            </DescriptionsItem>
            <DescriptionsItem label="核查时间">
              {{ formatSupplyDateTime(selected.resolvedAt) }}
            </DescriptionsItem>
            <DescriptionsItem label="核查结论">
              {{ selected.resolution }}
            </DescriptionsItem>
            <DescriptionsItem label="证据引用">
              <span class="whitespace-pre-wrap break-all">{{
                selected.evidence
              }}</span>
            </DescriptionsItem>
          </template>
        </Descriptions>
        <Form
          v-if="!selected.resolvedAt && canResolve"
          layout="horizontal"
          :label-col="{ style: { width: '110px' } }"
          :wrapper-col="{ style: { flex: '1 1 0' } }"
        >
          <FormItem label="核查结论" required>
            <Select
              v-model:value="decision"
              :options="[
                { label: '已确认写入成功', value: 'CONFIRMED_SUCCEEDED' },
                { label: '已确认未写入', value: 'CONFIRMED_NOT_APPLIED' },
              ]"
            />
          </FormItem>
          <FormItem label="核查原因" required>
            <Input.TextArea
              v-model:value="reason"
              :maxlength="1000"
              :rows="3"
              placeholder="请输入核查原因"
            />
          </FormItem>
          <FormItem label="证据引用" required>
            <Input.TextArea
              v-model:value="evidence"
              :maxlength="2000"
              :rows="4"
              placeholder="填写审计记录或核查工单编号，不填写SQL参数、密钥和个人信息"
            />
          </FormItem>
          <div class="flex justify-end">
            <Button type="primary" :loading="saving" @click="save">
              记录核查结论
            </Button>
          </div>
        </Form>
        <Alert
          v-else-if="!selected.resolvedAt && selected.state === 'UNKNOWN'"
          type="info"
          show-icon
          message="等待有核查权限的人员登记结论。"
        />
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.supply-font-table :deep(.ant-table-thead > tr > th),
.supply-font-table :deep(.ant-table-tbody > tr > td) {
  font-size: 12px;
}
</style>
