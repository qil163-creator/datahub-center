<script setup lang="ts">
import type { Dayjs } from 'dayjs';

import type { QualityWorkOrderApi } from '#/api/governance/quality/workorder';

import {
  computed,
  onBeforeUnmount,
  onDeactivated,
  reactive,
  ref,
  watch,
} from 'vue';
import { useRouter } from 'vue-router';

import { useAccess } from '@vben/access';
import { useVbenModal } from '@vben/common-ui';
import { IconifyIcon } from '@vben/icons';
import { useAccessStore, useUserStore } from '@vben/stores';
import { formatDateTime } from '@vben/utils';

import {
  Alert,
  Button,
  Checkbox,
  DatePicker,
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

import { replayEtlTargetBatch } from '#/api/dataforge/etl';
import { createCommandTracker } from '#/api/dataforge/execution/command';
import {
  confirmWorkOrder,
  extendWorkOrderDeadline,
  getWorkOrder,
  recheckWorkOrder,
  reopenWorkOrder,
  submitWorkOrderResolution,
} from '#/api/governance/quality/workorder';

import {
  GOVERNANCE_ANTD_FORM_LABEL_COL,
  GOVERNANCE_ANTD_FORM_WRAPPER_COL,
} from '../../../common/form-layout';
import { createWorkOrderRequestGuard } from '../use-work-order-request';
import WorkOrderNotifications from './notifications.vue';
import {
  acceptance,
  ACTION_LABELS,
  CLOSE_LABELS,
  evidenceReasons,
  RECHECK_COLORS,
  RECHECK_LABELS,
  STATUS_LABELS,
  SUBMISSION_LABELS,
} from './resolution-state';

import '../../../common/custom-modal-form.css';

const emit = defineEmits<{ saved: [] }>();
const access = useAccessStore();
const user = useUserStore();
const { hasAccessByCodes } = useAccess();
const router = useRouter();
const identity = () =>
  JSON.stringify([
    access.accessToken,
    access.refreshToken,
    user.userInfo?.userId,
  ]);
const permitted = (action: string) =>
  hasAccessByCodes([`governance:quality-work-order:${action}`]);
const canRead = computed(() => permitted('query'));
const shown = ref(false);
const loading = ref(false);
const busy = ref(false);
const error = ref('');
const note = ref('');
const order = ref<QualityWorkOrderApi.WorkOrder>();
const orderId = ref<QualityWorkOrderApi.Id>();
const expiry = ref<Dayjs>();
const newDeadline = ref<Dayjs>();
const deadlineBasis = ref('');
const form = reactive({
  type: 'SOURCE_FIX' as QualityWorkOrderApi.SubmissionType,
  content: '',
  evidenceRef: '',
  repairOrderId: '',
  exceptionScope: '',
  reason: '',
});
const replayForm = reactive({
  snapshotMode: 'ORIGINAL' as 'LATEST_PUBLISHED' | 'ORIGINAL',
  reason: '',
  confirmed: false,
});
const replayPending = ref(false);
const replayPayload = ref<
  | undefined
  | {
      confirmedTargetReplacement: true;
      reason: string;
      snapshotMode: 'LATEST_PUBLISHED' | 'ORIGINAL';
      submissionId: QualityWorkOrderApi.Id;
      workOrderId: QualityWorkOrderApi.Id;
    }
>();
const commandApi = {
  confirm: confirmWorkOrder,
  extend: extendWorkOrderDeadline,
  recheck: recheckWorkOrder,
  reopen: reopenWorkOrder,
  submit: submitWorkOrderResolution,
};
const commandPermission = {
  confirm: 'confirm',
  extend: 'process',
  recheck: 'process',
  reopen: 'reopen',
  submit: 'process',
};
type Operation = keyof typeof commandApi;
type Pending = Omit<QualityWorkOrderApi.Command, 'requestId'> & {
  operation: Operation;
};
const pending = ref<Pending>();
const requests = createWorkOrderRequestGuard();
let generation = 0;
const commands = createCommandTracker(() => `${identity()}:${generation}`);
const replayCommands = createCommandTracker(identity);
const writable = computed(
  () => !!order.value && Number.isInteger(order.value.lockVersion),
);
const hasBaseline = computed(
  () => order.value?.taskId !== undefined && order.value.taskId !== null,
);
const isEtlInline = computed(() => order.value?.sourceType === 'ETL_INLINE');
const allowed = (action: string, permission: string) =>
  writable.value &&
  permitted(permission) &&
  !!order.value?.allowedActions?.includes(action);
const canSubmit = computed(() => allowed('SUBMIT', 'process'));
const canRecheck = computed(
  () => !isEtlInline.value && allowed('RECHECK', 'process'),
);
const canConfirm = computed(
  () =>
    allowed('CONFIRM', 'confirm') &&
    (!isEtlInline.value ||
      (order.value?.currentSubmission?.submissionType === 'SOURCE_FIX' &&
        order.value?.confirmationPendingType === 'RECHECK_PASS')) &&
    order.value?.currentSubmission?.submittedBy !== undefined &&
    order.value.currentSubmission.submittedBy !== null &&
    String(order.value.currentSubmission.submittedBy) !==
      String(user.userInfo?.userId) &&
    (order.value.confirmerUserId === undefined ||
      order.value.confirmerUserId === null ||
      String(order.value.confirmerUserId) === String(user.userInfo?.userId)),
);
const canEtlReplay = computed(
  () =>
    isEtlInline.value &&
    hasAccessByCodes(['dataforge:etl:run']) &&
    order.value?.currentSubmission?.submissionType === 'SOURCE_FIX' &&
    order.value?.orderStatus === 'PENDING_RECHECK' &&
    !busy.value,
);
const conclusion = computed(() =>
  order.value ? acceptance(order.value) : undefined,
);
const recheckColumns = computed(() => [
  { title: '轮次', key: 'attemptNo', width: 76 },
  { title: '质检实例', key: 'instanceId', width: 110 },
  { title: '复检状态', key: 'status', width: 130 },
  { title: '可比性', key: 'comparable', width: 140 },
  { title: '判定凭证', key: 'evidence' },
  { title: '发起时间', key: 'requestedAt', width: 165 },
  { title: '结束时间', key: 'finishedAt', width: 165 },
  // 只有存在失败原因的轮次时才占用一列
  ...(order.value?.currentSubmission?.rechecks?.some(
    (attempt) => attempt.lastError,
  )
    ? [{ title: '错误信息', key: 'lastError', width: 220 }]
    : []),
]);
const historyColumns = [
  { title: '操作时间', key: 'createTime', width: 170 },
  { title: '操作', key: 'actionType', width: 150 },
  { title: '状态变更', key: 'status', width: 190 },
  { title: '原因', key: 'reason' },
];
function asRecheck(record: object) {
  return record as QualityWorkOrderApi.Recheck;
}
function asAction(record: object) {
  return record as QualityWorkOrderApi.Action;
}
function statusLabel(status?: string) {
  return STATUS_LABELS[status ?? '']?.[0] ?? status ?? '-';
}
const typeOptions = computed(() =>
  Object.entries(SUBMISSION_LABELS).map(([value, label]) => ({
    value,
    label,
    disabled: isEtlInline.value
      ? value !== 'SOURCE_FIX'
      : !hasBaseline.value && ['PLATFORM_REPAIR', 'SOURCE_FIX'].includes(value),
  })),
);

function reset() {
  ++generation;
  requests.begin();
  commands.invalidate();
  order.value = undefined;
  orderId.value = undefined;
  pending.value = undefined;
  error.value = '';
  note.value = '';
  loading.value = false;
  busy.value = false;
  expiry.value = undefined;
  newDeadline.value = undefined;
  deadlineBasis.value = '';
  if (!replayPending.value) {
    replayPayload.value = undefined;
    Object.assign(replayForm, {
      snapshotMode: 'ORIGINAL',
      reason: '',
      confirmed: false,
    });
  }
  Object.assign(form, {
    type: 'SOURCE_FIX',
    content: '',
    evidenceRef: '',
    repairOrderId: '',
    exceptionScope: '',
    reason: '',
  });
}
const [Modal, modalApi] = useVbenModal({
  title: '工单处理与复检记录',
  class: 'w-[960px]',
  cancelText: '关闭',
  showConfirmButton: false,
  onOpenChange(isOpen: boolean) {
    shown.value = isOpen;
    if (!isOpen) reset();
  },
});
function open(id: QualityWorkOrderApi.Id) {
  reset();
  orderId.value = id;
  shown.value = true;
  modalApi.open();
  void load();
}
defineExpose({ open });
async function load() {
  if (
    !shown.value ||
    orderId.value === undefined ||
    orderId.value === null ||
    busy.value
  )
    return;
  const request = requests.begin();
  const scope = identity();
  const current = () =>
    shown.value &&
    requests.isLatest(request) &&
    scope === identity() &&
    canRead.value;
  order.value = undefined;
  if (!canRead.value) {
    error.value = '无权查看工单';
    return;
  }
  loading.value = true;
  error.value = '';
  try {
    const result = await getWorkOrder(orderId.value);
    if (!current()) return;
    if (
      String(result.id) !== String(orderId.value) ||
      !Number.isInteger(result.lockVersion)
    )
      throw new Error('不完整的工单详情');
    order.value = result;
    if (pending.value && result.lockVersion !== pending.value.expectedVersion) {
      pending.value = undefined;
      commands.invalidate();
      note.value = '工单版本已更新，请核对下方最新状态和操作记录后再处理。';
    }
    if (isEtlInline.value) form.type = 'SOURCE_FIX';
    else if (
      !hasBaseline.value &&
      ['PLATFORM_REPAIR', 'SOURCE_FIX'].includes(form.type)
    )
      form.type = 'EXPLAIN';
  } catch {
    if (current())
      error.value = '未取得最新工单，请刷新核对后再操作。';
  } finally {
    if (current()) loading.value = false;
  }
}
async function startEtlReplay() {
  const current = order.value;
  if (!canEtlReplay.value || !current?.id || !current.currentSubmissionId)
    return;
  if (
    replayPending.value &&
    replayPayload.value &&
    (String(replayPayload.value.workOrderId) !== String(current.id) ||
      String(replayPayload.value.submissionId) !==
        String(current.currentSubmissionId))
  ) {
    error.value = `工单 #${replayPayload.value.workOrderId} 的回放请求结果仍未确认，请先打开该工单原样重试。`;
    return;
  }
  if (!replayForm.confirmed) {
    error.value = '请先确认回放会受控替换原目标批次并保留原批次审计证据';
    return;
  }
  if (!replayForm.reason.trim()) {
    error.value = '请填写本次 ETL 回放原因';
    return;
  }
  replayPayload.value ??= {
    workOrderId: current.id,
    submissionId: current.currentSubmissionId,
    snapshotMode: replayForm.snapshotMode,
    reason: replayForm.reason.trim(),
    confirmedTargetReplacement: true,
  };
  const request = requests.begin();
  const scope = identity();
  busy.value = true;
  const response = await replayCommands
    .execute(
      `etl-target-replay:${current.id}`,
      { ...replayPayload.value },
      replayEtlTargetBatch,
    )
    .catch(() => {
      if (requests.isLatest(request) && scope === identity()) {
        replayPending.value = true;
        error.value =
          '回放请求结果未确认。请使用同一请求重试，或稍后到执行记录核对。';
      }
      return undefined;
    })
    .finally(() => {
      if (requests.isLatest(request) && scope === identity())
        busy.value = false;
    });
  if (!response || scope !== identity()) return;
  replayPending.value = false;
  replayPayload.value = undefined;
  shown.value = false;
  modalApi.close();
  await router.push({
    name: 'DataforgeEtlRecord',
    query: { recordId: String(response.recordId) },
  });
}
function payload(
  operation: Operation,
  confirmAction?: QualityWorkOrderApi.ConfirmAction,
): Pending | undefined {
  const current = order.value;
  if (
    !current ||
    !writable.value ||
    current.id === undefined ||
    current.id === null ||
    current.lockVersion === undefined ||
    current.lockVersion === null
  )
    return;
  const base: Pending = {
    operation,
    id: current.id,
    expectedVersion: current.lockVersion,
  };
  if (operation === 'reopen') {
    if (!allowed('REOPEN', 'reopen')) return;
    base.reason = form.reason.trim() || undefined;
  } else if (operation === 'extend') {
    if (!allowed('EXTEND', 'process')) return;
    const timestamp = newDeadline.value?.valueOf();
    if (
      !timestamp ||
      timestamp <= Math.max(Date.now(), Number(current.deadline) || 0)
    ) {
      error.value = '请选择晚于当前时间和原截止时间的新截止时间';
      return;
    }
    base.newDeadline = timestamp;
    base.deadlineBasis = deadlineBasis.value.trim() || undefined;
  } else if (operation === 'submit') {
    if (!canSubmit.value) return;
    if (isEtlInline.value && form.type !== 'SOURCE_FIX') {
      error.value = 'ETL 内联工单仅支持提交源端整改说明';
      return;
    }
    if (!Object.hasOwn(SUBMISSION_LABELS, form.type)) {
      error.value = '请选择有效整改类型';
      return;
    }
    if (!form.content.trim()) {
      error.value =
        form.type === 'EXCEPTION' ? '请填写例外依据' : '请填写整改或说明内容';
      return;
    }
    if (
      !isEtlInline.value &&
      !hasBaseline.value &&
      ['PLATFORM_REPAIR', 'SOURCE_FIX'].includes(form.type)
    ) {
      error.value = '无检测基线，请选择说明确认或例外申请';
      return;
    }
    Object.assign(base, {
      submissionType: form.type,
      content: form.content.trim(),
      evidenceRef: form.evidenceRef.trim() || undefined,
    });
    if (form.type === 'PLATFORM_REPAIR') {
      const repairId = form.repairOrderId.trim();
      if (
        !/^[1-9]\d{0,18}$/.test(repairId) ||
        (repairId.length === 19 && repairId > '9223372036854775807')
      ) {
        error.value = '请输入有效修复单编号';
        return;
      }
      base.repairOrderId = repairId;
    }
    if (form.type === 'EXCEPTION') {
      const timestamp = expiry.value?.valueOf();
      if (
        !form.exceptionScope.trim() ||
        !timestamp ||
        timestamp <= Date.now()
      ) {
        error.value = '请填写例外范围并选择未来的到期时间';
        return;
      }
      base.exceptionScope = form.exceptionScope.trim();
      base.exceptionExpireAt = timestamp;
    }
  } else {
    if (
      current.currentSubmissionId === undefined ||
      current.currentSubmissionId === null
    ) {
      error.value = '缺少当前提交，请刷新核对';
      return;
    }
    base.submissionId = current.currentSubmissionId;
    if (operation === 'recheck') {
      if (!canRecheck.value) return;
    } else {
      if (
        !canConfirm.value ||
        !confirmAction ||
        (confirmAction !== 'RETURN' &&
          conclusion.value?.action !== confirmAction)
      )
        return;
      if (confirmAction === 'RETURN' && !form.reason.trim()) {
        error.value = '退回整改必须填写原因';
        return;
      }
      base.confirmAction = confirmAction;
      base.reason = form.reason.trim();
    }
  }
  return base;
}
async function send(
  operation: Operation,
  action?: QualityWorkOrderApi.ConfirmAction,
) {
  if (busy.value || loading.value || !canRead.value) return;
  error.value = '';
  const command = pending.value ?? payload(operation, action);
  if (!command) return;
  if (!permitted(commandPermission[command.operation])) return;
  // 未确认请求只允许原样重试；新命令须先刷新核对，不能更换幂等身份。
  pending.value = command;
  const scope = identity();
  const started = generation;
  const current = () =>
    shown.value &&
    scope === identity() &&
    started === generation &&
    canRead.value;
  busy.value = true;
  try {
    const result = await commands.execute(
      'work-order-command',
      command,
      ({ operation: kind, ...body }) => commandApi[kind](body),
    );
    if (!current() || !result) return;
    pending.value = undefined;
    order.value = result;
    if (command.operation === 'reopen') {
      note.value = '工单已重新打开，责任人可继续办理。';
    } else if (command.operation === 'extend') {
      newDeadline.value = undefined;
      deadlineBasis.value = '';
      note.value = '整改截止时间已更新。';
    } else if (command.operation === 'recheck') {
      const attempt = result.recheckAttempt;
      note.value = attempt
        ? `复检已提交，本次命令回执：第 ${attempt.attemptNo} 轮 · 实例 ${attempt.instanceId ?? '-'}。运行完成和可比性判定前不视为通过。`
        : '复检已提交，运行完成和可比性判定前不视为通过。';
    } else if (command.confirmAction === 'RETURN') {
      note.value = '已退回整改，原因已记录。';
    } else if (result.closeType) {
      note.value = CLOSE_LABELS[result.closeType] ?? result.closeType;
    } else {
      note.value = '提交已记录，请按最新状态继续复检或等待验收。';
    }
    form.reason = '';
    emit('saved');
  } catch {
    if (current())
      error.value =
        '请求未确认成功。可原样重试；若服务拒绝或状态已变更，请刷新核对，必要时关闭后重新办理。';
  } finally {
    if (current()) busy.value = false;
  }
}
watch(
  () => [
    identity(),
    canRead.value,
    permitted('process'),
    permitted('confirm'),
    permitted('reopen'),
  ],
  () => {
    shown.value = false;
    reset();
    void modalApi.close();
  },
  { flush: 'sync' },
);
onDeactivated(() => {
  shown.value = false;
  reset();
  void modalApi.close();
});
onBeforeUnmount(() => {
  shown.value = false;
  reset();
  requests.dispose();
});
</script>

<template>
  <Modal>
    <div class="mx-4" aria-label="工单处理">
      <div v-if="loading" class="flex justify-center py-8" role="status">
        <Spin aria-label="正在读取最新工单" />
      </div>
      <Alert
        v-if="error"
        class="mb-3"
        role="alert"
        type="warning"
        :title="error"
        show-icon
      />
      <Alert v-if="note" class="mb-3" type="info" :title="note" show-icon />
      <Button
        v-if="pending"
        class="mb-3"
        data-action="retry"
        :loading="busy"
        :disabled="busy || loading"
        @click="send(pending.operation)"
      >
        <template #icon><IconifyIcon icon="lucide:refresh-cw" /></template>
        原样重试未确认请求
      </Button>

      <template v-if="order">
        <Descriptions bordered size="small" :column="2">
          <DescriptionsItem label="工单编号">
            {{ order.orderCode || order.id }}
          </DescriptionsItem>
          <DescriptionsItem label="工单状态">
            <Tag
              class="m-0!"
              :color="STATUS_LABELS[order.orderStatus ?? '']?.[1]"
            >
              {{
                STATUS_LABELS[order.orderStatus ?? '']?.[0] ??
                order.orderStatus ??
                '状态未知'
              }}
            </Tag>
          </DescriptionsItem>
          <DescriptionsItem label="工单名称" :span="2">
            {{ order.orderName || '未命名工单' }}
          </DescriptionsItem>
          <DescriptionsItem label="整改截止时间">
            {{ order.deadline ? formatDateTime(order.deadline) : '-' }}
          </DescriptionsItem>
          <DescriptionsItem label="工单版本">
            {{ order.lockVersion }}
          </DescriptionsItem>
          <DescriptionsItem v-if="order.closeType" label="关闭结论" :span="2">
            {{ CLOSE_LABELS[order.closeType] ?? order.closeType }}
          </DescriptionsItem>
        </Descriptions>

        <Alert
          v-if="order.lastError"
          class="mt-3"
          type="warning"
          :title="order.lastError"
          show-icon
        />
        <Alert
          v-if="isEtlInline"
          class="mt-3"
          type="info"
          title="ETL 工单通过受控回放完成复检：回放会覆盖原目标批次并保留历史证据，治理服务核验原始全量身份、每个目标批次和真实质检实例后才允许验收。"
          show-icon
        />
        <Alert
          v-if="!hasBaseline && !isEtlInline"
          class="mt-3"
          type="info"
          title="本工单无检测基线，可提交说明或申请例外；这两类结论不代表质量通过。"
          show-icon
        />

        <template v-if="isEtlInline && order.etlReport">
          <div class="governance-modal-section">ETL 治理报告</div>
          <Descriptions bordered size="small" :column="2">
            <DescriptionsItem label="报告编号">
              {{ order.etlReport.reportId }}
            </DescriptionsItem>
            <DescriptionsItem label="执行编号">
              {{ order.etlReport.runId }}
            </DescriptionsItem>
            <DescriptionsItem label="节点">
              {{ order.etlReport.nodeId }}
            </DescriptionsItem>
            <DescriptionsItem label="批次">
              {{ order.etlReport.batchId }}
            </DescriptionsItem>
            <DescriptionsItem label="总行数">
              {{ order.etlReport.totalCount }}
            </DescriptionsItem>
            <DescriptionsItem label="合格 / 警告 / 不合格">
              {{ order.etlReport.passCount }} /
              {{ order.etlReport.warnCount }} /
              {{ order.etlReport.rejectCount }}
            </DescriptionsItem>
            <DescriptionsItem label="执行计划" :span="2">
              <span class="break-all">{{ order.etlReport.planHash }}</span>
            </DescriptionsItem>
            <DescriptionsItem
              v-if="order.etlReport.identityHash"
              label="原始全量身份摘要"
              :span="2"
            >
              <span class="break-all">{{ order.etlReport.identityHash }}</span>
            </DescriptionsItem>
          </Descriptions>
        </template>

        <template v-if="canSubmit">
          <div class="governance-modal-section">提交整改</div>
          <Form
            aria-label="提交整改"
            layout="horizontal"
            :label-col="GOVERNANCE_ANTD_FORM_LABEL_COL"
            :wrapper-col="GOVERNANCE_ANTD_FORM_WRAPPER_COL"
          >
            <div class="grid grid-cols-2 gap-x-4">
              <FormItem label="整改类型" required>
                <Select
                  v-model:value="form.type"
                  aria-label="整改类型"
                  class="w-full"
                  :options="typeOptions"
                  :disabled="busy || !!pending"
                />
              </FormItem>
              <FormItem label="证据引用">
                <Input
                  v-model:value="form.evidenceRef"
                  aria-label="证据引用"
                  placeholder="请输入证据引用"
                  :maxlength="512"
                  :disabled="busy || !!pending"
                />
              </FormItem>
            </div>
            <FormItem
              :label="form.type === 'EXCEPTION' ? '例外依据' : '整改内容'"
              required
            >
              <TextArea
                v-model:value="form.content"
                aria-label="整改内容"
                :placeholder="
                  form.type === 'EXCEPTION'
                    ? '请输入例外依据'
                    : '请输入整改或说明内容'
                "
                :rows="3"
                :maxlength="2000"
                :disabled="busy || !!pending"
              />
            </FormItem>
            <FormItem
              v-if="form.type === 'PLATFORM_REPAIR'"
              label="修复单编号"
              required
            >
              <Input
                v-model:value="form.repairOrderId"
                aria-label="修复单编号"
                placeholder="请输入已执行成功的修复工单编号"
                :maxlength="19"
                :disabled="busy || !!pending"
              />
            </FormItem>
            <div v-if="form.type === 'EXCEPTION'" class="grid grid-cols-2 gap-x-4">
              <FormItem label="例外范围" required>
                <TextArea
                  v-model:value="form.exceptionScope"
                  aria-label="例外范围"
                  placeholder="请输入例外范围"
                  :auto-size="{ minRows: 1, maxRows: 4 }"
                  :maxlength="512"
                  :disabled="busy || !!pending"
                />
              </FormItem>
              <FormItem label="例外到期时间" required>
                <DatePicker
                  v-model:value="expiry"
                  aria-label="例外到期时间"
                  show-time
                  class="w-full"
                  :disabled="busy || !!pending"
                />
              </FormItem>
            </div>
            <div class="flex justify-end">
              <Button
                data-action="submit"
                type="primary"
                :disabled="busy || !!pending"
                @click="send('submit')"
              >
                <template #icon><IconifyIcon icon="lucide:send" /></template>
                提交整改
              </Button>
            </div>
          </Form>
        </template>

        <template v-if="order.currentSubmission">
          <div class="governance-modal-section">当前整改提交</div>
          <Descriptions
            aria-label="当前整改提交"
            bordered
            size="small"
            :column="2"
          >
            <DescriptionsItem label="整改类型">
              {{
                SUBMISSION_LABELS[
                  order.currentSubmission
                    .submissionType as QualityWorkOrderApi.SubmissionType
                ] ??
                order.currentSubmission.submissionType ??
                '整改提交'
              }}
            </DescriptionsItem>
            <DescriptionsItem label="复检状态">
              <Tag
                class="m-0!"
                :color="
                  RECHECK_COLORS[order.currentSubmission.recheckStatus ?? '']
                "
              >
                {{
                  RECHECK_LABELS[order.currentSubmission.recheckStatus ?? ''] ??
                  order.currentSubmission.recheckStatus ??
                  '复检不适用'
                }}
              </Tag>
            </DescriptionsItem>
            <DescriptionsItem label="提交版本">
              {{
                order.currentSubmission.revision === undefined
                  ? '-'
                  : `第 ${order.currentSubmission.revision} 版`
              }}
            </DescriptionsItem>
            <DescriptionsItem label="提交时间">
              {{
                order.currentSubmission.submittedAt
                  ? formatDateTime(order.currentSubmission.submittedAt)
                  : '-'
              }}
            </DescriptionsItem>
            <DescriptionsItem label="整改内容" :span="2">
              <span class="whitespace-pre-wrap break-all">{{
                order.currentSubmission.content || '-'
              }}</span>
            </DescriptionsItem>
            <DescriptionsItem
              v-if="order.currentSubmission.evidenceRef"
              label="证据引用"
              :span="2"
            >
              <span class="break-all">{{
                order.currentSubmission.evidenceRef
              }}</span>
            </DescriptionsItem>
            <DescriptionsItem
              v-if="order.currentSubmission.repairOrderId"
              label="修复单编号"
              :span="2"
            >
              {{ order.currentSubmission.repairOrderId }}
            </DescriptionsItem>
            <template v-if="order.currentSubmission.exceptionScope">
              <DescriptionsItem label="例外范围">
                {{ order.currentSubmission.exceptionScope }}
              </DescriptionsItem>
              <DescriptionsItem label="例外到期时间">
                {{ formatDateTime(order.currentSubmission.exceptionExpireAt) }}
              </DescriptionsItem>
            </template>
          </Descriptions>
          <Alert
            v-if="
              order.currentSubmission.lastError &&
              order.currentSubmission.lastError !== order.lastError
            "
            class="mt-3"
            type="warning"
            :title="order.currentSubmission.lastError"
            show-icon
          />

          <div class="governance-modal-section">
            复检轮次
            <Button
              v-if="canRecheck"
              class="ml-auto"
              data-action="recheck"
              :disabled="busy || !!pending"
              @click="send('recheck')"
            >
              <template #icon><IconifyIcon icon="lucide:play" /></template>
              启动新一轮复检
            </Button>
          </div>
          <Table
            aria-label="当前提交的复检轮次"
            size="small"
            :columns="recheckColumns"
            :data-source="order.currentSubmission.rechecks ?? []"
            :pagination="false"
            :row-key="(record: object) => String(asRecheck(record).id)"
            :scroll="{ x: 'max-content' }"
          >
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'attemptNo'">
                第 {{ asRecheck(record).attemptNo }} 轮
              </template>
              <template v-else-if="column.key === 'instanceId'">
                {{ asRecheck(record).instanceId ?? '-' }}
              </template>
              <Tag
                v-else-if="column.key === 'status'"
                class="m-0!"
                :color="RECHECK_COLORS[asRecheck(record).status]"
              >
                {{
                  RECHECK_LABELS[asRecheck(record).status] ??
                  asRecheck(record).status
                }}
              </Tag>
              <template v-else-if="column.key === 'comparable'">
                {{
                  asRecheck(record).comparableFlag === 1
                    ? '可比'
                    : '尚不可比 / 未证明'
                }}
              </template>
              <template v-else-if="column.key === 'evidence'">
                {{ evidenceReasons(asRecheck(record).evidenceJson) }}
              </template>
              <template v-else-if="column.key === 'requestedAt'">
                {{ formatDateTime(asRecheck(record).requestedAt) || '-' }}
              </template>
              <template v-else-if="column.key === 'finishedAt'">
                {{
                  asRecheck(record).finishedAt
                    ? formatDateTime(asRecheck(record).finishedAt)
                    : '未结束'
                }}
              </template>
              <template v-else-if="column.key === 'lastError'">
                <span class="whitespace-pre-wrap text-destructive">{{
                  asRecheck(record).lastError || '-'
                }}</span>
              </template>
            </template>
          </Table>

          <template v-if="canEtlReplay">
            <div class="governance-modal-section">ETL 受控回放复检</div>
            <Form
              aria-label="ETL 受控回放复检"
              layout="horizontal"
              :label-col="GOVERNANCE_ANTD_FORM_LABEL_COL"
              :wrapper-col="GOVERNANCE_ANTD_FORM_WRAPPER_COL"
            >
              <FormItem label="回放配置" required>
                <Select
                  v-model:value="replayForm.snapshotMode"
                  aria-label="回放配置"
                  class="w-full"
                  :options="[
                    { value: 'ORIGINAL', label: '复用原运行冻结配置' },
                    {
                      value: 'LATEST_PUBLISHED',
                      label: '使用当前最新已发布配置',
                    },
                  ]"
                  :disabled="busy || replayPending"
                />
              </FormItem>
              <FormItem label="回放原因" required>
                <TextArea
                  v-model:value="replayForm.reason"
                  aria-label="回放原因"
                  placeholder="请输入回放原因"
                  :maxlength="1000"
                  :rows="2"
                  :disabled="busy || replayPending"
                />
              </FormItem>
              <FormItem label=" " :colon="false">
                <Checkbox
                  v-model:checked="replayForm.confirmed"
                  aria-label="确认替换原目标批次"
                  :disabled="busy || replayPending"
                >
                  我确认本次回放将受控替换原目标批次，并保留原批次审计证据。
                </Checkbox>
              </FormItem>
              <div class="flex justify-end">
                <Button
                  data-action="etl-replay"
                  type="primary"
                  :loading="busy"
                  :disabled="busy || (replayPending && !replayPayload)"
                  @click="startEtlReplay"
                >
                  <template #icon><IconifyIcon icon="lucide:play" /></template>
                  {{
                    replayPending
                      ? '原样重试未确认的回放请求'
                      : '启动 ETL 回放复检'
                  }}
                </Button>
              </div>
            </Form>
          </template>

          <template v-if="canConfirm">
            <div class="governance-modal-section">验收整改</div>
            <Form
              aria-label="验收整改"
              layout="horizontal"
              :label-col="GOVERNANCE_ANTD_FORM_LABEL_COL"
              :wrapper-col="GOVERNANCE_ANTD_FORM_WRAPPER_COL"
            >
              <FormItem label="验收意见">
                <TextArea
                  v-model:value="form.reason"
                  aria-label="验收意见"
                  placeholder="退回整改时必须填写原因"
                  :rows="2"
                  :maxlength="1024"
                  :disabled="busy || !!pending"
                />
              </FormItem>
              <div class="flex flex-wrap justify-end gap-2">
                <Button
                  data-action="return"
                  danger
                  :disabled="busy || !!pending"
                  @click="send('confirm', 'RETURN')"
                >
                  <template #icon>
                    <IconifyIcon icon="lucide:undo-2" />
                  </template>
                  退回整改
                </Button>
                <Button
                  v-if="conclusion"
                  data-action="accept"
                  type="primary"
                  :disabled="busy || !!pending"
                  @click="send('confirm', conclusion.action)"
                >
                  <template #icon>
                    <IconifyIcon icon="lucide:clipboard-check" />
                  </template>
                  {{ conclusion.label }}
                </Button>
              </div>
            </Form>
          </template>
          <Alert
            v-else-if="order.orderStatus === 'PENDING_CONFIRMATION'"
            class="mt-3"
            type="info"
            title="等待有验收权限的非提交人确认；指定验收人时仅该人员可办理。"
            show-icon
          />
        </template>

        <template v-if="allowed('REOPEN', 'reopen')">
          <div class="governance-modal-section">重开工单</div>
          <Form
            aria-label="重开工单"
            layout="horizontal"
            :label-col="GOVERNANCE_ANTD_FORM_LABEL_COL"
            :wrapper-col="GOVERNANCE_ANTD_FORM_WRAPPER_COL"
          >
            <FormItem label="重开原因">
              <TextArea
                v-model:value="form.reason"
                aria-label="重开原因"
                placeholder="请输入重开原因"
                :rows="2"
                :maxlength="1024"
                :disabled="busy || !!pending"
              />
            </FormItem>
            <div class="flex justify-end">
              <Button
                data-action="reopen"
                :disabled="busy || !!pending"
                @click="send('reopen')"
              >
                <template #icon>
                  <IconifyIcon icon="lucide:rotate-ccw" />
                </template>
                重新打开工单
              </Button>
            </div>
          </Form>
        </template>

        <template v-if="allowed('EXTEND', 'process')">
          <div class="governance-modal-section">整改延期</div>
          <Form
            aria-label="延长截止时间"
            layout="horizontal"
            :label-col="GOVERNANCE_ANTD_FORM_LABEL_COL"
            :wrapper-col="GOVERNANCE_ANTD_FORM_WRAPPER_COL"
          >
            <div class="grid grid-cols-2 gap-x-4">
              <FormItem label="新截止时间" required>
                <DatePicker
                  v-model:value="newDeadline"
                  aria-label="新的整改截止时间"
                  show-time
                  class="w-full"
                  :disabled="busy || !!pending"
                />
              </FormItem>
              <FormItem label="延期依据">
                <Input
                  v-model:value="deadlineBasis"
                  aria-label="延期依据"
                  placeholder="请输入延期依据"
                  :maxlength="256"
                  :disabled="busy || !!pending"
                />
              </FormItem>
            </div>
            <div class="flex justify-end">
              <Button
                data-action="extend"
                :disabled="busy || !!pending"
                @click="send('extend')"
              >
                <template #icon>
                  <IconifyIcon icon="lucide:calendar-clock" />
                </template>
                延长截止时间
              </Button>
            </div>
          </Form>
        </template>

        <div class="governance-modal-section">操作记录</div>
        <Table
          aria-label="操作记录"
          size="small"
          :columns="historyColumns"
          :data-source="order.history ?? []"
          :pagination="false"
          :row-key="(record: object) => String(asAction(record).id)"
        >
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'createTime'">
              {{ formatDateTime(asAction(record).createTime) || '-' }}
            </template>
            <template v-else-if="column.key === 'actionType'">
              {{
                ACTION_LABELS[asAction(record).actionType ?? ''] ??
                asAction(record).actionType ??
                '工单操作'
              }}
            </template>
            <template v-else-if="column.key === 'status'">
              <template
                v-if="asAction(record).fromStatus || asAction(record).toStatus"
              >
                {{ statusLabel(asAction(record).fromStatus) }}
                <IconifyIcon
                  class="mx-1 inline-block size-3.5 align-[-2px]"
                  icon="lucide:arrow-right"
                  aria-label="变为"
                />
                {{ statusLabel(asAction(record).toStatus) }}
              </template>
              <template v-else>-</template>
            </template>
            <template v-else-if="column.key === 'reason'">
              <span class="whitespace-pre-wrap break-all">{{
                asAction(record).reason || '-'
              }}</span>
            </template>
          </template>
        </Table>

        <WorkOrderNotifications
          v-if="shown && order.id"
          :work-order-id="order.id"
        />
      </template>
    </div>

    <template #prepend-footer>
      <Button
        class="mr-auto"
        :loading="loading"
        :disabled="busy || loading || !canRead"
        @click="load"
      >
        <template #icon><IconifyIcon icon="lucide:refresh-cw" /></template>
        刷新核对
      </Button>
    </template>
  </Modal>
</template>
