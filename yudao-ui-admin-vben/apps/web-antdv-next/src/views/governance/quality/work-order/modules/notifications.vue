<script lang="ts" setup>
import type { QualityWorkOrderApi } from '#/api/governance/quality/workorder';
import type {
  NotifyRetryRequest,
  NotifyReviewRequest,
  WorkOrderNotify,
} from '#/api/governance/quality/workorder-notify';

import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue';

import { useAccess } from '@vben/access';
import { confirm, useVbenModal } from '@vben/common-ui';
import { IconifyIcon } from '@vben/icons';
import { useAccessStore, useUserStore } from '@vben/stores';
import { formatDateTime } from '@vben/utils';

import {
  Alert,
  Button,
  Descriptions,
  DescriptionsItem,
  Form,
  FormItem,
  Input,
  Select,
  Spin,
  Table,
  Tag,
  TextArea,
} from 'antdv-next';

import { createCommandTracker } from '#/api/dataforge/execution/command';
import {
  authorizeWorkOrderNotifyRetry,
  getWorkOrderNotifyDetail,
  getWorkOrderNotifyPage,
  reviewWorkOrderNotify,
} from '#/api/governance/quality/workorder-notify';
import { ACTION_ICON, TableAction } from '#/components/table-action';
import { parseResourceId } from '#/utils/resource-id';

import {
  GOVERNANCE_ANTD_FORM_LABEL_COL,
  GOVERNANCE_ANTD_FORM_WRAPPER_COL,
} from '../../../common/form-layout';

import '../../../common/custom-modal-form.css';

const props = defineProps<{ workOrderId: QualityWorkOrderApi.Id }>();
const access = useAccessStore();
const user = useUserStore();
const { hasAccessByCodes } = useAccess();
const canRead = computed(() =>
  hasAccessByCodes(['governance:quality-work-order:query']),
);
const canProcess = computed(
  () =>
    canRead.value &&
    hasAccessByCodes(['governance:quality-work-order:process']),
);
const identity = () =>
  JSON.stringify([
    props.workOrderId,
    access.accessToken,
    access.refreshToken,
    user.userInfo?.userId,
  ]);
const commands = createCommandTracker(identity);
const expanded = ref(false);
const rows = ref<WorkOrderNotify[]>([]);
const pageNo = ref(1);
const total = ref(0);
const loading = ref(false);
const detailOpen = ref(false);
const detail = ref<WorkOrderNotify>();
const detailLoading = ref(false);
const detailError = ref('');
const note = ref('');
const busy = ref(false);
const form = reactive({
  outcome: 'NOT_DELIVERED' as NotifyReviewRequest['outcome'],
  reason: '',
  messageId: '',
});
type Pending =
  | { body: Omit<NotifyRetryRequest, 'requestId'>; kind: 'retry' }
  | { body: Omit<NotifyReviewRequest, 'requestId'>; kind: 'review' };
const pending = ref<Pending>();
let listSeq = 0;
let detailSeq = 0;
const statuses: Record<string, { color: string; label: string }> = {
  PENDING: { color: 'default', label: '待投递' },
  SENDING: { color: 'processing', label: '发送中' },
  SENT: { color: 'success', label: '已获发送回执' },
  FAILED: { color: 'error', label: '明确未发送，等待自动重试' },
  UNKNOWN: { color: 'warning', label: '结果未知，将按幂等键自动重试' },
  EXHAUSTED: { color: 'error', label: '自动投递次数耗尽，待人工核验' },
};
/** 结果未知或自动投递次数耗尽的通知才进入人工核验 */
function isManuallyReviewable(status?: string) {
  return status === 'UNKNOWN' || status === 'EXHAUSTED';
}
const resolutions: Record<string, string> = {
  UNRESOLVED: '尚未人工核验',
  MANUAL_DELIVERED: '人工确认已送达（未系统核验）',
  MANUAL_NOT_DELIVERED: '人工确认未送达（尚未授权重投）',
  RETRY_AUTHORIZED: '已人工授权重新投递',
};
const columns = [
  { title: '通知编号', key: 'id' },
  { title: '事件类型', key: 'eventType' },
  { title: '接收人', key: 'receiver' },
  { title: '投递状态', key: 'status' },
  { title: '人工处置', key: 'resolution' },
  { title: '操作', key: 'actions', width: 140, fixed: 'right' as const },
];
const reviewColumns = [
  { title: '记录编号', key: 'id' },
  { title: '处置动作', key: 'actionType' },
  { title: '处置结论', key: 'outcome' },
  { title: '操作者', key: 'actor' },
  { title: '处置时间', key: 'createTime', width: 170 },
  { title: '原因', key: 'reason' },
  { title: '依据核验记录', key: 'decisionId' },
  { title: '登记消息编号', key: 'operatorMessageId' },
];
const outcomes: Record<string, string> = {
  DELIVERED: '人工确认已送达（未系统核验）',
  NOT_DELIVERED: '人工确认未送达',
};
const [DetailModal, detailApi] = useVbenModal({
  title: '通知核验与处置',
  class: 'w-[880px]',
  cancelText: '关闭',
  showConfirmButton: false,
  onOpenChange(isOpen: boolean) {
    if (!isOpen && detailOpen.value) closeDetail();
  },
});
const canReview = computed(
  () =>
    canProcess.value &&
    isManuallyReviewable(detail.value?.sendStatus) &&
    (detail.value?.resolutionStatus ?? 'UNRESOLVED') === 'UNRESOLVED',
);
const retryDecision = computed(() =>
  detail.value?.reviews?.find(
    (review) =>
      review.outcome === 'NOT_DELIVERED' &&
      review.resultingResolutionVersion === detail.value?.resolutionVersion,
  ),
);
const canRetry = computed(
  () =>
    canProcess.value &&
    isManuallyReviewable(detail.value?.sendStatus) &&
    detail.value?.resolutionStatus === 'MANUAL_NOT_DELIVERED' &&
    detail.value.manualRetryCount < 8 &&
    !!retryDecision.value,
);
function row(record: object) {
  return record as WorkOrderNotify;
}
function reviewRow(record: object) {
  return record as NonNullable<WorkOrderNotify['reviews']>[number];
}
function resolutionLabel(record: WorkOrderNotify) {
  if (
    isManuallyReviewable(record.sendStatus) &&
    record.resolutionStatus === 'UNRESOLVED' &&
    record.resolutionVersion > 0
  )
    return '需重新人工核验';
  return (
    resolutions[record.resolutionStatus ?? 'UNRESOLVED'] ??
    record.resolutionStatus
  );
}
function closeDetail() {
  detailSeq++;
  commands.invalidate();
  detailOpen.value = false;
  // 同步收起，避免紧接着的打开被异步关闭覆盖
  detailApi.setState({ isOpen: false });
  detail.value = undefined;
  detailError.value = '';
  detailLoading.value = false;
  note.value = '';
  busy.value = false;
  pending.value = undefined;
  Object.assign(form, { outcome: 'NOT_DELIVERED', reason: '', messageId: '' });
}
function reset() {
  listSeq++;
  expanded.value = false;
  rows.value = [];
  total.value = 0;
  pageNo.value = 1;
  loading.value = false;
  closeDetail();
}
async function loadPage(page = pageNo.value) {
  if (!expanded.value || !canRead.value) return;
  const seq = ++listSeq;
  rows.value = [];
  pageNo.value = page;
  loading.value = true;
  try {
    const result = await getWorkOrderNotifyPage({
      workOrderId: props.workOrderId,
      pageNo: page,
      pageSize: 10,
    });
    if (seq !== listSeq) return;
    if (
      result.list.some(
        (item) => String(item.workOrderId) !== String(props.workOrderId),
      )
    )
      throw new Error('NOTIFY_IDENTITY');
    rows.value = result.list;
    total.value = result.total;
  } catch {
    // 读取失败由全局请求错误提示反馈，列表保持为空。
  } finally {
    if (seq === listSeq) loading.value = false;
  }
}
function toggle() {
  if (expanded.value) reset();
  else {
    expanded.value = true;
    void loadPage(1);
  }
}
async function openDetail(id: QualityWorkOrderApi.Id, refresh = false) {
  if (!canRead.value || busy.value) return;
  if (!refresh) closeDetail();
  const seq = ++detailSeq;
  detailOpen.value = true;
  detailApi.open();
  detail.value = undefined;
  detailLoading.value = true;
  detailError.value = '';
  try {
    const result = await getWorkOrderNotifyDetail(id);
    if (seq !== detailSeq || !detailOpen.value) return;
    if (
      String(result.id) !== String(id) ||
      String(result.workOrderId) !== String(props.workOrderId)
    )
      throw new Error('NOTIFY_IDENTITY');
    detail.value = result;
  } catch {
    if (seq === detailSeq)
      detailError.value = '通知详情未取得，不能提交人工结论或授权重投。';
  } finally {
    if (seq === detailSeq) detailLoading.value = false;
  }
}
async function send(command: Pending) {
  if (!canProcess.value || busy.value || detailLoading.value || !detail.value)
    return;
  pending.value = command;
  const seq = detailSeq;
  const scope = identity();
  const current = () =>
    seq === detailSeq &&
    scope === identity() &&
    detailOpen.value &&
    canProcess.value;
  busy.value = true;
  detailError.value = '';
  try {
    const result =
      command.kind === 'review'
        ? await commands.execute(
            'notify-review',
            command.body,
            reviewWorkOrderNotify,
          )
        : await commands.execute(
            'notify-retry',
            command.body,
            authorizeWorkOrderNotifyRetry,
          );
    if (!result || !current()) return;
    if (
      String(result.id) !== String(command.body.id) ||
      String(result.workOrderId) !== String(props.workOrderId)
    )
      throw new Error('NOTIFY_IDENTITY');
    detail.value = result;
    pending.value = undefined;
    form.reason = '';
    form.messageId = '';
    note.value =
      command.kind === 'review'
        ? '人工结论已记录；这不代表系统自动核实，也不会自动重新投递。'
        : '重新投递已获人工授权，实际发送结果以投递状态为准。';
    await loadPage();
  } catch {
    if (current())
      detailError.value =
        '提交结果未确认。请刷新核查；如需重试，仅原样重试当前请求，勿重新填写另一结论。';
  } finally {
    if (current()) busy.value = false;
  }
}
function review() {
  if (!canReview.value || pending.value || !detail.value) return;
  const reason = form.reason.trim();
  const operatorMessageId =
    form.outcome === 'DELIVERED'
      ? parseResourceId(form.messageId.trim())
      : undefined;
  if (
    !reason ||
    reason.length > 1000 ||
    (form.outcome === 'DELIVERED' && !operatorMessageId)
  ) {
    detailError.value =
      '请填写不超过 1000 字的核验依据；确认已送达时还需填写完整的站内信消息编号。';
    return;
  }
  void send({
    kind: 'review',
    body: {
      id: detail.value.id,
      expectedResolutionVersion: detail.value.resolutionVersion,
      outcome: form.outcome,
      reason,
      ...(operatorMessageId ? { operatorMessageId } : {}),
    },
  });
}
async function authorizeRetry() {
  if (
    !canRetry.value ||
    pending.value ||
    busy.value ||
    !detail.value ||
    !retryDecision.value
  )
    return;
  const reason = form.reason.trim();
  if (!reason || reason.length > 1000) {
    detailError.value = '请填写不超过 1000 字的重新投递授权原因。';
    return;
  }
  const command: Pending = {
    kind: 'retry',
    body: {
      id: detail.value.id,
      decisionId: retryDecision.value.id,
      expectedResolutionVersion: detail.value.resolutionVersion,
      reason,
    },
  };
  const seq = detailSeq;
  busy.value = true;
  try {
    await confirm(
      '此结论来自人工核验，系统不能自动证明未发送。重新投递可能产生重复提醒，确认授权吗？',
    );
    if (seq !== detailSeq || !detailOpen.value || !canRetry.value) return;
    busy.value = false;
    await send(command);
  } catch {
    /* 取消确认不产生请求。 */
  } finally {
    if (seq === detailSeq) busy.value = false;
  }
}
watch(
  () => [
    props.workOrderId,
    access.accessToken,
    access.refreshToken,
    user.userInfo?.userId,
    canRead.value,
    canProcess.value,
  ],
  reset,
  { flush: 'sync' },
);
onBeforeUnmount(reset);
</script>

<template>
  <section v-if="canRead" aria-label="工单通知投递">
    <div class="governance-modal-section">
      通知记录
      <Button
        v-if="expanded"
        class="ml-auto"
        :disabled="loading || busy"
        @click="loadPage()"
      >
        <template #icon><IconifyIcon icon="lucide:refresh-cw" /></template>
        刷新通知列表
      </Button>
      <Button
        :class="{ 'ml-auto': !expanded }"
        :aria-expanded="expanded"
        @click="toggle"
      >
        <template #icon>
          <IconifyIcon
            :icon="expanded ? 'lucide:chevron-up' : 'lucide:chevron-down'"
          />
        </template>
        {{ expanded ? '收起通知记录' : '查看通知记录' }}
      </Button>
    </div>
    <Table
      v-if="expanded"
      :columns="columns"
      :data-source="rows"
      :loading="loading"
      size="small"
      :scroll="{ x: 'max-content' }"
      :row-key="(record: WorkOrderNotify) => String(record.id)"
      :pagination="{
        current: pageNo,
        pageSize: 10,
        total,
        showSizeChanger: false,
        onChange: loadPage,
      }"
    >
      <template #bodyCell="{ column, record }">
        <template v-if="column.key === 'id'">
          {{ row(record).id }}
        </template>
        <template v-else-if="column.key === 'eventType'">
          {{ row(record).eventType }}
        </template>
        <template v-else-if="column.key === 'receiver'">
          {{ row(record).receiverUserId }}
        </template>
        <Tag
          v-else-if="column.key === 'status'"
          class="m-0!"
          :color="statuses[row(record).sendStatus]?.color ?? 'default'"
        >
          {{
            statuses[row(record).sendStatus]?.label ?? row(record).sendStatus
          }}
        </Tag>
        <template v-else-if="column.key === 'resolution'">
          {{ resolutionLabel(row(record)) }}
        </template>
        <TableAction
          v-else-if="column.key === 'actions'"
          :actions="[
            {
              label: '查看通知详情',
              type: 'link',
              icon: ACTION_ICON.VIEW,
              disabled: busy,
              onClick: () => openDetail(row(record).id),
            },
          ]"
        />
      </template>
    </Table>

    <DetailModal>
      <div class="mx-4">
        <div
          v-if="detailLoading"
          class="flex justify-center py-8"
          role="status"
        >
          <Spin aria-label="正在读取最新通知详情" />
        </div>
        <Alert
          v-if="detailError"
          class="mb-3"
          type="error"
          :message="detailError"
          show-icon
        />
        <Alert
          v-if="note"
          class="mb-3"
          type="info"
          :message="note"
          show-icon
        />
        <template v-if="detail">
          <Descriptions bordered size="small" :column="2">
            <DescriptionsItem label="通知编号">
              {{ detail.id }}
            </DescriptionsItem>
            <DescriptionsItem label="事件类型">
              {{ detail.eventType }}
            </DescriptionsItem>
            <DescriptionsItem label="接收人">
              {{ detail.receiverUserId }}
            </DescriptionsItem>
            <DescriptionsItem label="创建时间">
              {{ formatDateTime(detail.createTime) }}
            </DescriptionsItem>
            <DescriptionsItem label="通知内容" :span="2">
              {{ detail.payloadSummary || '-' }}
            </DescriptionsItem>
            <DescriptionsItem label="投递状态">
              <Tag class="m-0!" :color="statuses[detail.sendStatus]?.color">
                {{ statuses[detail.sendStatus]?.label ?? detail.sendStatus }}
              </Tag>
            </DescriptionsItem>
            <DescriptionsItem label="人工处置">
              {{ resolutionLabel(detail) }}
            </DescriptionsItem>
            <DescriptionsItem label="自动投递失败">
              {{ detail.retryCount }} / 8 次
            </DescriptionsItem>
            <DescriptionsItem label="人工授权重试">
              {{ detail.manualRetryCount }} / 8 次
            </DescriptionsItem>
            <DescriptionsItem label="处置版本">
              {{ detail.resolutionVersion }}
            </DescriptionsItem>
            <DescriptionsItem label="登记消息编号">
              {{ detail.operatorMessageId ?? '-' }}
            </DescriptionsItem>
            <DescriptionsItem v-if="detail.lastError" label="最近错误" :span="2">
              <span class="whitespace-pre-wrap break-all">{{
                detail.lastError
              }}</span>
            </DescriptionsItem>
          </Descriptions>
          <Alert
            v-if="
              isManuallyReviewable(detail.sendStatus) &&
              detail.manualRetryCount >= 8
            "
            class="mt-3"
            type="warning"
            message="已达到 8 次人工重试上限，不能再次授权重投，请联系运维处理。"
            show-icon
          />

          <template v-if="canReview || canRetry">
            <div class="governance-modal-section">
              {{ canRetry ? '授权重新投递' : '人工核验' }}
            </div>
            <Form
              layout="horizontal"
              :label-col="GOVERNANCE_ANTD_FORM_LABEL_COL"
              :wrapper-col="GOVERNANCE_ANTD_FORM_WRAPPER_COL"
            >
              <FormItem v-if="canReview" label="核验结论" required>
                <Select
                  v-model:value="form.outcome"
                  aria-label="人工核验结论"
                  :disabled="busy || !!pending"
                  :options="[
                    { value: 'NOT_DELIVERED', label: '人工确认未送达' },
                    { value: 'DELIVERED', label: '人工确认已送达' },
                  ]"
                  class="w-full"
                />
              </FormItem>
              <FormItem
                v-if="canReview && form.outcome === 'DELIVERED'"
                label="消息编号"
                required
              >
                <Input
                  v-model:value="form.messageId"
                  aria-label="人工登记消息编号"
                  placeholder="请输入完整的站内信消息编号"
                  :disabled="busy || !!pending"
                />
              </FormItem>
              <FormItem :label="canRetry ? '授权原因' : '核验依据'" required>
                <TextArea
                  v-model:value="form.reason"
                  aria-label="通知核验依据"
                  :maxlength="1000"
                  :rows="3"
                  :disabled="busy || !!pending"
                  :placeholder="
                    canRetry
                      ? '请输入授权重新投递的原因'
                      : '请输入人工核验依据与结论原因'
                  "
                />
              </FormItem>
            </Form>
          </template>

          <div class="governance-modal-section">人工处置记录</div>
          <Alert
            v-if="detail.reviewsTruncated"
            class="mb-3"
            type="info"
            message="这里只展示最近 50 条人工处置记录，较早历史未在本页展开。"
            show-icon
          />
          <Table
            :columns="reviewColumns"
            :data-source="detail.reviews ?? []"
            :pagination="false"
            size="small"
            :scroll="{ x: 'max-content' }"
            :row-key="(record: object) => String(reviewRow(record).id)"
          >
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'id'">
                {{ reviewRow(record).id }}
              </template>
              <template v-else-if="column.key === 'actionType'">
                {{
                  reviewRow(record).actionType === 'AUTHORIZE_RETRY'
                    ? '授权重新投递'
                    : '人工核验'
                }}
              </template>
              <template v-else-if="column.key === 'outcome'">
                {{
                  outcomes[reviewRow(record).outcome ?? ''] ??
                  reviewRow(record).outcome ??
                  '-'
                }}
              </template>
              <template v-else-if="column.key === 'actor'">
                {{ reviewRow(record).actorUserId }}
              </template>
              <template v-else-if="column.key === 'createTime'">
                {{ formatDateTime(reviewRow(record).createTime) }}
              </template>
              <template v-else-if="column.key === 'reason'">
                <span
                  class="inline-block max-w-[280px] whitespace-pre-wrap break-all"
                >
                  {{ reviewRow(record).reason }}
                </span>
              </template>
              <template v-else-if="column.key === 'decisionId'">
                {{ reviewRow(record).decisionId ?? '-' }}
              </template>
              <template v-else-if="column.key === 'operatorMessageId'">
                {{ reviewRow(record).operatorMessageId ?? '-' }}
              </template>
            </template>
          </Table>
        </template>
      </div>

      <template #prepend-footer>
        <Button
          v-if="detail"
          class="mr-auto"
          :disabled="busy"
          @click="openDetail(detail.id, true)"
        >
          <template #icon><IconifyIcon icon="lucide:refresh-cw" /></template>
          刷新核验状态
        </Button>
      </template>
      <template v-if="detail" #append-footer>
        <Button
          v-if="pending"
          type="primary"
          :loading="busy"
          :disabled="detailLoading || !canProcess"
          @click="send(pending)"
        >
          <template #icon><IconifyIcon icon="lucide:refresh-cw" /></template>
          原样重试未确认通知请求
        </Button>
        <Button
          v-else-if="canReview"
          type="primary"
          :loading="busy"
          @click="review"
        >
          <template #icon>
            <IconifyIcon icon="lucide:notebook-pen" />
          </template>
          记录人工结论
        </Button>
        <Button
          v-else-if="canRetry"
          type="primary"
          :loading="busy"
          @click="authorizeRetry"
        >
          <template #icon><IconifyIcon icon="lucide:send" /></template>
          授权重新投递
        </Button>
      </template>
    </DetailModal>
  </section>
</template>
