<script lang="ts" setup>
import type {
  DomainOperation,
  FillFieldSchema,
  FillFormula,
  FillLayout,
  FillRowData,
} from './types';

import type { DataforgeFillApi } from '#/api/dataforge/fill';

import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue';
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute, useRouter } from 'vue-router';

import { useAccess } from '@vben/access';
import { Page } from '@vben/common-ui';
import { IconifyIcon } from '@vben/icons';
import { useAccessStore, useUserStore } from '@vben/stores';
import { downloadFileFromBlobPart, formatDateTime } from '@vben/utils';

import {
  Alert,
  Button,
  Descriptions,
  DescriptionsItem,
  Drawer,
  Dropdown,
  Empty,
  Form,
  FormItem,
  Input,
  Menu,
  MenuItem,
  message,
  Modal,
  Radio,
  RadioGroup,
  Select,
  Space,
  Table,
  Tag,
} from 'antdv-next';

import {
  applyDraftOperations,
  confirmWorkItemExcelImport,
  downloadFillAttachment,
  downloadWorkItemExcelTemplate,
  exportWorkItemExcel,
  getDraftOperations,
  getDraftSnapshot,
  getReuseSources,
  getSubmissionsByWorkItem,
  previewWorkItemExcelImport,
  retryApprovalStart,
  reuseHistoryData,
  submitWorkItem,
  transferWorkItem,
  uploadFillAttachment,
  withdrawSubmission,
} from '#/api/dataforge/fill';
import { getSimpleUserList } from '#/api/system/user';

import { APPROVAL_STATUS_TEXT, WORK_ITEM_STATUS_TEXT } from '../shared';
import ChildrenPanel from './children-panel.vue';
import { FillCollabClient } from './collab-client';
import { DraftSaveQueue } from './draft-save-queue';
import { describeImportResult, duplicateTargets, toMapping } from './import-mapping';
import { buildImportIssueReport } from './import-report';
import {
  mapDraftRows,
  mapFieldSchema,
  mapFormulaSchema,
  mapLayout,
} from './schema-mapper';
import { selectFillApprovers } from './select-approver';
import SheetEditor from './SheetEditor.vue';

defineOptions({ name: 'DataforgeFillWorkbench' });

/** Univer 依赖 Intl.Segmenter，低版本内核（信创终端）需先加载 polyfill */
const polyfillReady = ref(false);
(async () => {
  if (!('Segmenter' in Intl)) {
    await import('@formatjs/intl-segmenter/polyfill.js');
  }
  polyfillReady.value = true;
})();

const route = useRoute();
const router = useRouter();
const workbenchPath = route.path;
const accessStore = useAccessStore();
const { hasAccessByCodes } = useAccess();
const userStore = useUserStore();
const myUserId = computed(() =>
  String(
    (userStore.userInfo as any)?.id ??
      (userStore.userInfo as any)?.userId ??
      '',
  ),
);

/** 仅接受十进制工作项 ID；无合法 ID 时回「我的填报」 */
const workItemId = computed(() => {
  if (route.path !== workbenchPath) return undefined;
  const raw = route.query.workItemId;
  const value = Array.isArray(raw) ? raw[0] : raw;
  return value && /^[1-9]\d*$/.test(String(value)) ? String(value) : undefined;
});

// ---------------------------------------------------------------- 编辑器数据集
const fields = shallowRef<FillFieldSchema[]>([]);
const formulas = shallowRef<FillFormula[]>([]);
const layout = shallowRef<FillLayout>({});
const rows = shallowRef<FillRowData[]>([]);
/** 下级汇总生成的行数（只读，修改须退回下级） */
const rollupRowCount = ref(0);
const childrenOpen = ref(false);
const childrenPanelRef = ref<InstanceType<typeof ChildrenPanel>>();
const editable = ref(false);
const departmentView = computed(() => route.query.view === 'department');
const departmentReader = computed(() => departmentView.value && !hasAccessByCodes(['dataforge:fill-work-item:my']));
const readonly = computed(() => departmentView.value || !editable.value);
const reloadSeq = ref(0);
const editorRef = ref<InstanceType<typeof SheetEditor>>();

const datasetKey = computed(
  () => `real-${workItemId.value ?? 'none'}-${readonly.value}-${reloadSeq.value}`,
);

// ---------------------------------------------------------------- 真实模式：快照 + 操作同步
const snapshotMeta = ref<{
  deadlineTime?: string;
  orgName?: string;
  overdue?: number;
  periodKey?: string;
  status?: number;
  taskName?: string;
}>({});
const serverVersion = ref(0);
const wsOpen = ref(false);
const memberUserIds = ref<number[]>([]);
// 用户编号到昵称的缓存，锁冲突和在线成员提示显示姓名而不是数字编号。
const userNames = ref<Record<string, string>>({});
let userNamesLoading: null | Promise<void> = null;
function loadUserNames() {
  userNamesLoading ??= getSimpleUserList()
    .then((users) => {
      userNames.value = Object.fromEntries(
        (users as any[]).map((user) => [String(user.id), String(user.nickname ?? user.id)]),
      );
    })
    .catch(() => {
      userNamesLoading = null;
    });
  return userNamesLoading;
}
function userLabel(userId?: null | number | string) {
  if (userId === undefined || userId === null || userId === '') return '其他用户';
  return userNames.value[String(userId)] ?? `用户${userId}`;
}
const pendingCount = ref(0);
const clientSessionId = `sess-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;

let collabClient: FillCollabClient | null = null;
let opSeq = 0;
const myClientOpIds = new Set<string>();
let queue: DraftSaveQueue | undefined;
const saveFailed = ref(false);
let snapshotRequest = 0;
let flushTimer: null | ReturnType<typeof setTimeout> = null;
let pulling: Promise<void> | undefined;

async function loadSnapshot() {
  const id = workItemId.value;
  if (!id) return;
  const viewDepartment = departmentView.value;
  const request = ++snapshotRequest;
  const snapshot = await getDraftSnapshot(id, viewDepartment);
  if (request !== snapshotRequest || id !== workItemId.value || viewDepartment !== departmentView.value
      || pendingCount.value > 0 || snapshot.serverVersion < serverVersion.value) return;
  snapshotMeta.value = {
    deadlineTime: snapshot.deadlineTime,
    orgName: snapshot.orgName,
    overdue: snapshot.overdue,
    periodKey: snapshot.periodKey,
    status: snapshot.status,
    taskName: snapshot.taskName,
  };
  serverVersion.value = snapshot.serverVersion;
  fields.value = mapFieldSchema(snapshot.fieldSchema, snapshot.refOptions);
  formulas.value = mapFormulaSchema(snapshot.formulaSchema);
  layout.value = mapLayout(snapshot.layoutSnapshot);
  rows.value = mapDraftRows(snapshot.rows);
  rollupRowCount.value = snapshot.rows.filter((row) => row.sourceKind !== undefined && row.sourceKind !== null).length;
  editable.value = snapshot.editable === true;
  reloadSeq.value += 1;
  return snapshot.status;
}

/** 刷新前先同步本端未保存的修改，避免重新加载快照时静默丢弃。 */
async function refreshSnapshot() {
  await flushNow();
  await loadSnapshot();
}

/** 增量拉取远端操作并应用（广播只是提示，一致性靠这里） */
async function pullRemoteOperations() {
  const active = queue;
  if (!active) return;
  if (pulling) return pulling;
  const request = (async () => {
    for (let round = 0; round < 20; round++) {
      const ops = await getDraftOperations(
        active.workItemId,
        serverVersion.value,
        200,
      );
      if (queue !== active) return;
      for (const op of ops) {
        serverVersion.value = Math.max(serverVersion.value, op.serverVersion);
        if (myClientOpIds.has(op.clientOpId)) {
          continue;
        }
        const adapter = editorRef.value?.getAdapter();
        if (!adapter) continue;
        if (op.opType === 'SET_CELL' && op.rowId && op.fieldCode) {
          adapter.applyRemoteOperation({
            fieldCode: op.fieldCode,
            rowId: op.rowId,
            type: 'setCell',
            value: op.newValue,
          });
        } else if (
          (op.opType === 'ADD_ROW' || op.opType === 'PREFILL') &&
          op.rowId
        ) {
          adapter.applyRemoteOperation({
            data: (op.newValue ?? {}) as Record<string, unknown>,
            rowId: op.rowId,
            type: 'addRow',
          });
        } else if (op.opType === 'REMOVE_ROW' && op.rowId) {
          adapter.applyRemoteOperation({ rowId: op.rowId, type: 'removeRow' });
        }
      }
      if (ops.length < 200) break;
    }
  })();
  pulling = request;
  try {
    await request;
  } finally {
    if (pulling === request) pulling = undefined;
  }
}

function enqueueOperation(op: DomainOperation) {
  if (!queue || queue.workItemId !== workItemId.value) return;
  opSeq += 1;
  const clientOpId = `${clientSessionId}-${opSeq.toString(36)}`;
  myClientOpIds.add(clientOpId);
  if (op.type === 'setCell') {
    queue.enqueue({
      clientOpId,
      fieldCode: op.fieldCode,
      opType: 'SET_CELL',
      rowId: op.rowId,
      value: op.value,
    });
  } else if (op.type === 'addRow') {
    queue.enqueue({
      afterRowId: op.afterRowId,
      clientOpId,
      opType: 'ADD_ROW',
      rowId: op.rowId,
    });
  } else {
    queue.enqueue({ clientOpId, opType: 'REMOVE_ROW', rowId: op.rowId });
  }
  if (!saveFailed.value) scheduleFlush();
}

function cancelFlushTimer() {
  if (flushTimer) clearTimeout(flushTimer);
  flushTimer = null;
}

function scheduleFlush() {
  if (flushTimer) return;
  flushTimer = setTimeout(() => {
    flushTimer = null;
    void flushNow().catch(() => undefined);
  }, 400);
}

function checkCurrentQueue(active: DraftSaveQueue) {
  if (active !== queue || active.workItemId !== workItemId.value) throw new Error('工作项已切换');
}

async function writeBatch(active: DraftSaveQueue, batch: DataforgeFillApi.OperationApplyReq['operations']) {
  checkCurrentQueue(active);
  const client = collabClient;
  for (const op of batch) {
    if (op.opType !== 'SET_CELL' || !op.rowId || !client || !wsOpen.value) continue;
    const result = await client.acquireLockAndWait(op.rowId, op.fieldCode);
    if (!result.granted) {
      throw new Error(result.holderUserId
        ? `单元格正被 ${userLabel(result.holderUserId)} 编辑，请稍后重试保存`
        : '未能获得单元格编辑锁，请重试保存');
    }
  }
  for (let attempt = 0; ; attempt++) {
    checkCurrentQueue(active);
    try {
      const resp = await applyDraftOperations(active.workItemId, {
        clientSessionId,
        expectedVersion: serverVersion.value,
        operations: batch,
      });
      if (queue === active) serverVersion.value = Math.max(serverVersion.value, resp.serverVersion);
      return;
    } catch (error) {
      if (attempt > 0 || queue !== active) throw error;
      await pullRemoteOperations();
    }
  }
}

async function flushNow() {
  cancelFlushTimer();
  const active = queue;
  if (!active) return;
  try {
    await active.flush();
    checkCurrentQueue(active);
    saveFailed.value = false;
  } catch (error) {
    if (queue === active) {
      if (!saveFailed.value) {
        const reason = error instanceof Error ? error.message : undefined;
        message.error(reason ? `修改尚未保存：${reason}` : '修改尚未保存，请重试保存');
      }
      saveFailed.value = true;
    }
    throw error;
  }
}

async function saveBeforeNavigate() {
  if (submitting.value || emptyReportSaving.value || importConfirming.value
      || reuseSaving.value || transferSaving.value || attachmentUploading.value) return false;
  const active = queue;
  if (!pendingCount.value) return true;
  try {
    await flushNow();
    return true;
  } catch {
    if (queue !== active) return true;
    return new Promise<boolean>((resolve) => Modal.confirm({
      title: '修改尚未保存',
      content: '留在当前工作项可以重试保存，放弃修改将丢失未保存的内容。',
      okText: '放弃修改并离开',
      cancelText: '留在此页',
      maskClosable: false,
      keyboard: false,
      closable: false,
      onOk: () => resolve(true),
      onCancel: () => resolve(false),
    }));
  }
}

onBeforeRouteLeave(saveBeforeNavigate);
onBeforeRouteUpdate((to, from) => {
  if (to.query.workItemId !== from.query.workItemId || to.query.view !== from.query.view) {
    return saveBeforeNavigate();
  }
});

// ---------------------------------------------------------------- 提交与审批
const submitting = ref(false);
const issues = ref<DataforgeFillApi.ValidationIssue[]>([]);
// 严重级别 1 为错误（阻断提交），2 为警告（可提交）
const isWarning = (issue: DataforgeFillApi.ValidationIssue) => issue.severity === 2;
const errorCount = computed(() => issues.value.filter((issue) => !isWarning(issue)).length);
const warningCount = computed(() => issues.value.filter((issue) => isWarning(issue)).length);
const issuesOpen = ref(false);
const submissionsOpen = ref(false);
const submissions = ref<DataforgeFillApi.Submission[]>([]);

async function handleSubmit() {
  const active = queue;
  if (!active || submitting.value || emptyReportSaving.value) return;
  submitting.value = true;
  try {
    await flushNow();
    checkCurrentQueue(active);
    const adapter = editorRef.value?.getAdapter();
    if (!adapter) throw new Error('工作台尚未准备好，请稍后重试');
    const confirmedVersion = serverVersion.value;
    const rowCount = adapter.getRows().length;
    const isEmpty = rowCount === 0;
    const confirmed = await new Promise<boolean>((resolve) => {
      Modal.confirm({
        content: isEmpty
          ? '当前没有数据行，将以"零上报"方式提交（表示本期无数据）。'
          : `共 ${rowCount} 行数据。提交后数据将冻结并进入审批，审批期间不可编辑。`,
        cancelText: '取消',
        okText: '确认提交',
        onCancel: () => resolve(false),
        onOk: () => resolve(true),
        title: isEmpty ? '零上报确认' : '提交审批确认',
      });
    });
    if (!confirmed) return;
    checkCurrentQueue(active);
    const startUserSelectAssignees = await selectFillApprovers(active.workItemId, isEmpty);
    if (!startUserSelectAssignees) return;
    await flushNow();
    checkCurrentQueue(active);
    const resp = await submitWorkItem(active.workItemId, {
      expectedVersion: confirmedVersion,
      startUserSelectAssignees,
      submissionType: isEmpty ? 2 : 1,
    });
    checkCurrentQueue(active);
    serverVersion.value = Math.max(serverVersion.value, resp.serverVersion ?? serverVersion.value);
    issues.value = resp.issues ?? [];
    if (resp.success) {
      editable.value = false;
      const state = await loadSnapshot().catch(() => undefined);
      const status = state == null ? undefined : WORK_ITEM_STATUS_TEXT[state]?.text;
      message.success(`提交成功（第 ${resp.attemptNo} 次）${status ? `，${status}` : ''}${warningCount.value ? `，另有 ${warningCount.value} 条警告` : ''}`);
    } else {
      issuesOpen.value = true;
      message.error(
        warningCount.value > 0
          ? `校验未通过：${errorCount.value} 个错误，另有 ${warningCount.value} 条警告`
          : `校验未通过，共 ${errorCount.value} 个问题`,
      );
    }
  } catch (error: any) {
    message.error(error?.message ?? '提交失败');
  } finally {
    submitting.value = false;
  }
}

function focusIssue(issue: DataforgeFillApi.ValidationIssue) {
  if (issue.rowId) {
    editorRef.value?.getAdapter()?.focusCell(issue.rowId, issue.fieldCode);
  }
}
const issueColumns = [
  { title: '级别', key: 'severity', width: 72 },
  { title: '规则', dataIndex: 'ruleCode', key: 'ruleCode', width: 140 },
  { title: '位置', key: 'position', width: 150 },
  { title: '问题', dataIndex: 'message', key: 'message' },
];
const issueRows = computed(() =>
  issues.value.map((issue, index) => ({ ...issue, key: index })),
);
const asIssue = (record: unknown) => record as DataforgeFillApi.ValidationIssue;
const issueRow = (record: unknown) => ({
  class: 'cursor-pointer',
  onClick: () => focusIssue(asIssue(record)),
});

// ---------------------------------------------------------------- 零上报
const emptyReportOpen = ref(false);
const emptyReportSaving = ref(false);
const emptyReportReason = ref('');
const emptyReportRowCount = ref(0);
let emptyReportVersion = 0;

async function openEmptyReport() {
  await flushNow();
  const adapter = editorRef.value?.getAdapter();
  if (!adapter) return;
  emptyReportRowCount.value = adapter.getRows().length;
  emptyReportVersion = serverVersion.value;
  emptyReportReason.value = '';
  emptyReportOpen.value = true;
}

async function handleEmptyReport() {
  const active = queue;
  if (!active || emptyReportSaving.value || submitting.value) return;
  if (!emptyReportReason.value.trim()) {
    message.warning('请填写零上报说明（如：本期无新增项目）');
    return;
  }
  emptyReportSaving.value = true;
  try {
    await flushNow();
    checkCurrentQueue(active);
    if (emptyReportVersion !== serverVersion.value) {
      emptyReportOpen.value = false;
      message.warning('草稿已变化，请核对数据后重新确认零上报');
      return;
    }
    const startUserSelectAssignees = await selectFillApprovers(active.workItemId, true);
    if (!startUserSelectAssignees) return;
    checkCurrentQueue(active);
    const resp = await submitWorkItem(active.workItemId, {
      startUserSelectAssignees,
      clearDraftRows: emptyReportRowCount.value > 0,
      emptyReason: emptyReportReason.value.trim(),
      expectedVersion: emptyReportVersion,
      submissionType: 2,
    });
    checkCurrentQueue(active);
    serverVersion.value = Math.max(serverVersion.value, resp.serverVersion ?? serverVersion.value);
    if (resp.success) {
      editable.value = false;
      message.success('零上报已提交');
      emptyReportOpen.value = false;
      issues.value = [];
      await loadSnapshot().catch(() => message.warning('请刷新查看提交状态'));
    } else {
      issues.value = resp.issues ?? [];
      issuesOpen.value = true;
    }
  } catch (error: any) {
    message.error(error?.message ?? '零上报提交失败');
  } finally {
    emptyReportSaving.value = false;
  }
}

async function openSubmissions() {
  const active = queue;
  if (!active) return;
  submissionsOpen.value = true;
  const result = await getSubmissionsByWorkItem(active.workItemId);
  if (queue === active) submissions.value = result;
}

async function handleRetryApprovalStart(submission: DataforgeFillApi.Submission) {
  const active = queue;
  await retryApprovalStart(submission.id);
  if (active !== queue) return;
  message.success('已安排在下一轮投递时重试');
  await openSubmissions();
}

function handleWithdraw(submission: DataforgeFillApi.Submission) {
  Modal.confirm({
    content: submission.approvalStatus === 0
      ? '确认撤回等待启动审批的提交并重新编辑？'
      : '确认撤回本次审批并重新编辑？',
    onOk: async () => {
      await withdrawSubmission(submission.id, '提交人撤回');
      message.success('已撤回，实例进入整改中');
      await Promise.all([openSubmissions(), loadSnapshot()]);
    },
    title: '撤回提交确认',
  });
}

function canWithdraw(submission: DataforgeFillApi.Submission) {
  return (
    (submission.approvalStatus === 0 || submission.approvalStatus === 1) &&
    String(submission.submitterUserId) === myUserId.value
  );
}

// ---------------------------------------------------------------- Excel 导入导出
const fileInputRef = ref<HTMLInputElement>();

// ---------------------------------------------------------------- 附件与图片字段
const selectedCell = ref<{ fieldCode: string; rowId: string }>();
const attachmentInputRef = ref<HTMLInputElement>();
const attachmentUploading = ref(false);
const attachmentListOpen = ref(false);
/** 当前选中的附件/图片字段（未选中此类单元格时为空） */
const selectedAttachmentField = computed(() => {
  const code = selectedCell.value?.fieldCode;
  const field = fields.value.find((item) => item.fieldCode === code);
  return field?.refKind === 'ATTACHMENT' || field?.refKind === 'IMAGE'
    ? field
    : undefined;
});
const selectedAttachments = computed(() => {
  const field = selectedAttachmentField.value;
  const cell = selectedCell.value;
  if (!field || !cell) return [];
  // 依赖 serverVersion 以在写入后刷新列表
  void serverVersion.value;
  const ids = (editorRef.value?.getAdapter()?.getCellValue(cell.rowId, field.fieldCode) ?? '')
    .split(',')
    .map((id) => id.trim())
    .filter(Boolean);
  const labels = new Map((field.refOptions ?? []).map((option) => [option.value, option.label]));
  return ids.map((id) => ({ id, name: labels.get(id) ?? `附件 ${id}` }));
});

function pickAttachment() {
  if (!selectedAttachmentField.value || readonly.value) return;
  attachmentInputRef.value?.click();
}

async function onAttachmentFileChange(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = '';
  const field = selectedAttachmentField.value;
  const cell = selectedCell.value;
  const adapter = editorRef.value?.getAdapter();
  if (!file || !field || !cell || !adapter || !workItemId.value || attachmentUploading.value) return;
  attachmentUploading.value = true;
  try {
    const uploaded = await uploadFillAttachment({
      fieldCode: field.fieldCode,
      file,
      workItemId: workItemId.value,
    });
    const id = String(uploaded.id);
    field.refOptions = [...(field.refOptions ?? []), { label: uploaded.name, value: id }];
    const existing = adapter.getCellValue(cell.rowId, field.fieldCode);
    adapter.setCellValue(
      cell.rowId,
      field.fieldCode,
      existing ? `${existing},${id}` : id,
      [{ label: uploaded.name, value: id }],
    );
    message.success(`已上传：${uploaded.name}`);
  } finally {
    attachmentUploading.value = false;
  }
}

const attachmentColumns = [
  { title: '附件名称', dataIndex: 'name', key: 'name', ellipsis: true },
  { title: '操作', key: 'actions', width: 130 },
];
const asAttachment = (record: unknown) => record as { id: string; name: string };

function removeAttachment(id: string) {
  const field = selectedAttachmentField.value;
  const cell = selectedCell.value;
  const adapter = editorRef.value?.getAdapter();
  if (!field || !cell || !adapter || readonly.value) return;
  const remaining = adapter
    .getCellValue(cell.rowId, field.fieldCode)
    .split(',')
    .map((item) => item.trim())
    .filter((item) => item && item !== id);
  adapter.setCellValue(cell.rowId, field.fieldCode, remaining.join(','));
}

async function downloadAttachment(item: { id: string; name: string }) {
  const blob = await downloadFillAttachment(item.id);
  downloadFileFromBlobPart({ fileName: item.name, source: blob });
}
const importOpen = ref(false);
const importing = ref(false);
const importConfirming = ref(false);
const importMode = ref(1);
const importPreview = ref<DataforgeFillApi.ExcelImportPreview>();
/** 当前导入的文件：调整列映射后用它重新预检 */
const importFile = shallowRef<File>();
/** 手工列映射：Excel 表头 → 字段码（空字符串表示忽略） */
const importMapping = ref<Record<string, string>>({});
const importRemapping = ref(false);
/** 唯一标识字段与重复处理方式（仅追加模式） */
const duplicateKeys = ref<string[]>([]);
const duplicateMode = ref<'OVERWRITE' | 'SKIP'>('SKIP');
let previewSeq = 0;
const importFieldOptions = computed(() => [
  { label: '（忽略此列）', value: '' },
  ...(importPreview.value?.fields ?? []).map((field) => ({
    label: field.name,
    value: field.fieldCode,
  })),
]);
const duplicateKeyOptions = computed(() =>
  (importPreview.value?.fields ?? []).map((field) => ({
    label: field.name,
    value: field.fieldCode,
  })),
);
const mappingConflicts = computed(() => {
  const names = new Map(
    (importPreview.value?.fields ?? []).map((field) => [field.fieldCode, field.name]),
  );
  return duplicateTargets(importMapping.value).map((code) => names.get(code) ?? code);
});

const mappingColumns = [
  { title: 'Excel 表头', dataIndex: 'header', key: 'header', ellipsis: true },
  { title: '对应模板列', key: 'field', width: '50%' },
];
const importIssueColumns = [
  { title: '规则', key: 'ruleCode', width: 160 },
  { title: '问题', dataIndex: 'message', key: 'message' },
];
const importIssueRows = computed(() =>
  (importPreview.value?.issues ?? [])
    .slice(0, 100)
    .map((issue, index) => ({ ...issue, key: index })),
);

function downloadImportIssueReport() {
  if (!importPreview.value) return;
  const names = Object.fromEntries(fields.value.map((f) => [f.fieldCode, f.name]));
  downloadFileFromBlobPart({
    fileName: `${snapshotMeta.value.taskName || '填报'}-导入错误报告.csv`,
    source: new Blob([buildImportIssueReport(importPreview.value.issues, names)], {
      type: 'text/csv;charset=utf-8',
    }),
  });
}

async function handleExcelMenu(event: { key: string }) {
  if (!workItemId.value) return;
  if (event.key === 'template') {
    const blob = await downloadWorkItemExcelTemplate(workItemId.value);
    downloadFileFromBlobPart({
      fileName: `${snapshotMeta.value.taskName || '填报'}-模板.xlsx`,
      source: blob,
    });
  } else if (event.key === 'export') {
    const blob = await exportWorkItemExcel(workItemId.value);
    downloadFileFromBlobPart({
      fileName: `${snapshotMeta.value.taskName || '填报'}-数据.xlsx`,
      source: blob,
    });
  } else if (event.key === 'import') {
    fileInputRef.value?.click();
  }
}

async function onImportFileChange(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = '';
  if (!file || !workItemId.value) return;
  importing.value = true;
  const seq = ++previewSeq;
  try {
    const preview = await previewWorkItemExcelImport(workItemId.value, file);
    if (seq !== previewSeq) return;
    importFile.value = file;
    importPreview.value = preview;
    importMapping.value = toMapping(preview.headers);
    importMode.value = 1;
    duplicateKeys.value = [];
    duplicateMode.value = 'SKIP';
    importOpen.value = true;
  } finally {
    importing.value = false;
  }
}

/** 调整列映射后重新预检；只采用最后一次请求的结果 */
async function onMappingChange(header: string, fieldCode: string) {
  importMapping.value = { ...importMapping.value, [header]: fieldCode };
  if (!workItemId.value || !importFile.value || mappingConflicts.value.length > 0) return;
  importRemapping.value = true;
  const seq = ++previewSeq;
  try {
    const preview = await previewWorkItemExcelImport(
      workItemId.value,
      importFile.value,
      importMapping.value,
    );
    if (seq !== previewSeq) return;
    importPreview.value = preview;
    const valid = new Set((preview.fields ?? []).map((field) => field.fieldCode));
    duplicateKeys.value = duplicateKeys.value.filter((code) => valid.has(code));
  } finally {
    if (seq === previewSeq) importRemapping.value = false;
  }
}

async function handleImportConfirm() {
  const active = queue;
  if (!active || !importPreview.value) return;
  importConfirming.value = true;
  try {
    // 先冲刷本端未同步操作，避免导入与本地编辑的版本冲突
    await flushNow();
    checkCurrentQueue(active);
    const useKeys = importMode.value === 1 && duplicateKeys.value.length > 0;
    const resp = await confirmWorkItemExcelImport(active.workItemId, {
      duplicateKeys: useKeys ? duplicateKeys.value : undefined,
      duplicateMode: useKeys ? duplicateMode.value : undefined,
      expectedVersion: serverVersion.value,
      mode: importMode.value,
      rows: importPreview.value.rows,
    });
    message.success(describeImportResult(resp, importMode.value === 2));
    importOpen.value = false;
    importPreview.value = undefined;
    importFile.value = undefined;
    await loadSnapshot();
  } finally {
    importConfirming.value = false;
  }
}

// ---------------------------------------------------------------- 复用历史数据
const reuseOpen = ref(false);
const reuseLoading = ref(false);
const reuseSaving = ref(false);
const reuseSources = ref<DataforgeFillApi.ReuseSource[]>([]);
const reuseSubmissionId = ref<number | string>();
const reuseMode = ref(1);
const reuseOptions = computed(() =>
  reuseSources.value.map((source) => ({
    label: `${source.periodKey}（${source.rowCount} 行，${formatDateTime(source.submitTime) || '-'} 提交）`,
    value: String(source.submissionId),
  })),
);

async function openReuse() {
  if (!workItemId.value) return;
  reuseOpen.value = true;
  reuseLoading.value = true;
  reuseMode.value = 1;
  reuseSubmissionId.value = undefined;
  try {
    reuseSources.value = await getReuseSources(workItemId.value);
    reuseSubmissionId.value = reuseSources.value[0]
      ? String(reuseSources.value[0].submissionId)
      : undefined;
  } finally {
    reuseLoading.value = false;
  }
}

async function handleReuse() {
  const active = queue;
  if (!active || !reuseSubmissionId.value) {
    message.warning('请选择要复用的期次');
    return;
  }
  reuseSaving.value = true;
  try {
    await flushNow();
    checkCurrentQueue(active);
    const resp = await reuseHistoryData(active.workItemId, {
      expectedVersion: serverVersion.value,
      mode: reuseMode.value,
      submissionId: reuseSubmissionId.value,
    });
    message.success(`已带入历史数据（当前共 ${resp.draftRowCount} 行）`);
    reuseOpen.value = false;
    await loadSnapshot();
  } finally {
    reuseSaving.value = false;
  }
}

// ---------------------------------------------------------------- 填报职责转派
const transferOpen = ref(false);
const transferSaving = ref(false);
const transferTargetId = ref<number>();
const transferReason = ref('');
const transferUserOptions = ref<{ label: string; value: number }[]>([]);

async function openTransfer() {
  transferTargetId.value = undefined;
  transferReason.value = '';
  transferOpen.value = true;
  if (transferUserOptions.value.length === 0) {
    const users = await getSimpleUserList();
    transferUserOptions.value = (users as any[])
      .filter((user) => String(user.id) !== myUserId.value)
      .map((user) => ({ label: user.nickname, value: user.id }));
  }
}

async function handleTransfer() {
  const active = queue;
  if (!active) return;
  if (!transferTargetId.value) {
    message.warning('请选择转派目标人员');
    return;
  }
  transferSaving.value = true;
  try {
    // 转派后本人失去编辑权限，先把未同步的修改提交到服务端。
    await flushNow();
    checkCurrentQueue(active);
    await transferWorkItem({
      reason: transferReason.value || undefined,
      targetUserId: transferTargetId.value,
      workItemId: active.workItemId,
    });
    message.success('转派成功，您已失去本实例的填报权限');
    transferOpen.value = false;
    await loadSnapshot();
  } finally {
    transferSaving.value = false;
  }
}

const LOCK_RENEW_MS = 15_000;
const heldLock = ref<{ fieldCode?: string; rowId: string }>();
let lockRenewTimer: null | ReturnType<typeof setInterval> = null;

function stopLockRenew() {
  if (lockRenewTimer) {
    clearInterval(lockRenewTimer);
    lockRenewTimer = null;
  }
}

function startLockRenew() {
  stopLockRenew();
  lockRenewTimer = setInterval(() => {
    if (heldLock.value && !readonly.value) {
      collabClient?.renewLock(heldLock.value.rowId, heldLock.value.fieldCode);
    }
  }, LOCK_RENEW_MS);
}

function releaseHeldLock() {
  if (heldLock.value) {
    collabClient?.releaseLock(heldLock.value.rowId, heldLock.value.fieldCode);
    heldLock.value = undefined;
  }
  stopLockRenew();
}

function handleSelection(cell?: { fieldCode: string; rowId: string }) {
  selectedCell.value = cell;
  if (readonly.value || !workItemId.value) {
    return;
  }
  const same =
    heldLock.value?.rowId === cell?.rowId &&
    heldLock.value?.fieldCode === cell?.fieldCode;
  if (same) {
    return;
  }
  releaseHeldLock();
  if (!cell) {
    return;
  }
  heldLock.value = cell;
  collabClient?.acquireLock(cell.rowId, cell.fieldCode);
  startLockRenew();
}

function setupCollabClient() {
  if (!workItemId.value) return;
  collabClient = new FillCollabClient({
    callbacks: {
      onError: (msg) => message.warning(msg),
      onLockChanged: (payload) => {
        if (String(payload.holderUserId ?? '') === myUserId.value) {
          return;
        }
        editorRef.value
          ?.getAdapter()
          ?.setForeignLock(
            payload.rowId ?? '',
            payload.fieldCode,
            payload.holderUserId,
          );
      },
      onLockResult: (payload) => {
        if (payload.granted) {
          return;
        }
        editorRef.value
          ?.getAdapter()
          ?.setForeignLock(
            payload.rowId ?? '',
            payload.fieldCode,
            payload.holderUserId,
          );
        if (
          heldLock.value &&
          heldLock.value.rowId === payload.rowId &&
          heldLock.value.fieldCode === payload.fieldCode
        ) {
          heldLock.value = undefined;
          stopLockRenew();
        }
        void loadUserNames().then(() =>
          message.warning(
            payload.holderUserId
              ? `单元格正被 ${userLabel(payload.holderUserId)} 编辑`
              : '未能获得单元格编辑锁',
          ),
        );
      },
      onOperationApplied: (payload) => {
        if (payload.serverVersion > serverVersion.value) {
          void pullRemoteOperations();
        }
      },
      onPresenceChanged: ({ joined, userId }) => {
        const set = new Set(memberUserIds.value);
        if (joined) {
          set.add(userId);
        } else {
          set.delete(userId);
        }
        memberUserIds.value = [...set];
      },
      onPresenceSnapshot: (payload) => {
        memberUserIds.value = payload.memberUserIds ?? [];
        void loadUserNames();
        if (payload.serverVersion > serverVersion.value) {
          void pullRemoteOperations();
        }
      },
      onChildrenChanged: () => {
        void childrenPanelRef.value?.reload();
      },
      onWorkItemStatusChanged: () => {
        void refreshSnapshot().catch(() => undefined);
      },
      onStatusChange: (open) => {
        wsOpen.value = open;
        if (open) {
          void pullRemoteOperations();
          if (heldLock.value && !readonly.value) {
            collabClient?.acquireLock(
              heldLock.value.rowId,
              heldLock.value.fieldCode,
            );
          }
        }
      },
    },
    refreshToken: accessStore.refreshToken as string,
    workItemId: workItemId.value,
  });
  collabClient.connect();
}

const LOG_LIMIT = 200;
const opsLog = shallowRef<string[]>([]);
const logOpen = ref(false);

watch(
  [workItemId, departmentView],
  async ([id]) => {
    cancelFlushTimer();
    queue = undefined;
    pulling = undefined;
    snapshotRequest++;
    fields.value = [];
    rows.value = [];
    snapshotMeta.value = {};
    myClientOpIds.clear();
    pendingCount.value = 0;
    saveFailed.value = false;
    serverVersion.value = 0;
    memberUserIds.value = [];
    wsOpen.value = false;
    emptyReportOpen.value = false;
    issues.value = [];
    submissionsOpen.value = false;
    submissions.value = [];
    issuesOpen.value = false;
    importOpen.value = false;
    importPreview.value = undefined;
    importFile.value = undefined;
    previewSeq++;
    selectedCell.value = undefined;
    childrenOpen.value = false;
    logOpen.value = false;
    opsLog.value = [];
    reuseOpen.value = false;
    transferOpen.value = false;
    editable.value = false;
    releaseHeldLock();
    collabClient?.close();
    collabClient = null;
    if (!id) {
      if (route.path !== workbenchPath) return;
      message.warning('请从「我的填报」进入工作台');
      const hasMyRoute = router
        .getRoutes()
        .some((item) => item.name === 'DataforgeFillMy');
      void router.replace(
        hasMyRoute
          ? { name: 'DataforgeFillMy' }
          : { path: '/dataforge/fill/my' },
      );
      return;
    }
    const active: DraftSaveQueue = new DraftSaveQueue(id, writeBatch, (count) => {
      if (queue === active) pendingCount.value = count;
    });
    queue = active;
    await loadSnapshot();
    if (queue === active && !departmentReader.value) setupCollabClient();
  },
  { immediate: true },
);

onBeforeUnmount(() => {
  cancelFlushTimer();
  queue = undefined;
  snapshotRequest++;
  releaseHeldLock();
  collabClient?.close();
  collabClient = null;
});


function describeOperation(op: DomainOperation): string {
  switch (op.type) {
    case 'addRow': {
      return `addRow    rowId=${op.rowId}${op.afterRowId ? ` after=${op.afterRowId}` : ''}`;
    }
    case 'removeRow': {
      return `removeRow rowId=${op.rowId}`;
    }
    case 'setCell': {
      return `setCell   rowId=${op.rowId} field=${op.fieldCode} value=${JSON.stringify(op.value)}`;
    }
  }
}

function handleOperation(op: DomainOperation) {
  if (readonly.value) return;
  const time = new Date().toLocaleTimeString('zh-CN', { hour12: false });
  opsLog.value = [
    `[${time}] ${describeOperation(op)}`,
    ...opsLog.value.slice(0, LOG_LIMIT - 1),
  ];
  enqueueOperation(op);
}
</script>

<template>
  <Page auto-content-height>
    <div class="flex h-full flex-col gap-2">
      <div class="bg-card flex items-center justify-between rounded-md px-3 py-2">
        <Space wrap>
          <span class="font-medium">{{ snapshotMeta.taskName ?? '在线填报工作台' }}</span>
          <Tag color="blue">{{ snapshotMeta.orgName }}</Tag>
          <Tag>{{ snapshotMeta.periodKey }}</Tag>
          <Tag
            :color="
              snapshotMeta.overdue === 1
                ? 'error'
                : WORK_ITEM_STATUS_TEXT[snapshotMeta.status ?? 0]?.color
            "
          >
            {{ WORK_ITEM_STATUS_TEXT[snapshotMeta.status ?? 0]?.text ?? snapshotMeta.status
            }}{{ snapshotMeta.overdue === 1 ? '（已逾期）' : '' }}
          </Tag>
          <Tag v-if="readonly" color="warning">只读</Tag>
        </Space>

        <Space wrap>
            <Tag v-if="!departmentReader" :color="wsOpen ? 'success' : 'error'">
              {{ wsOpen ? '协同已连接' : '协同未连接' }}
            </Tag>
            <Tag v-if="!departmentReader" :title="memberUserIds.map((id) => userLabel(id)).join('、')">在线 {{ memberUserIds.length }} 人</Tag>
            <Tag>版本 {{ serverVersion }}</Tag>
            <Tag v-if="!departmentReader" :color="pendingCount > 0 ? 'warning' : 'default'">
              未同步 {{ pendingCount }}
            </Tag>
            <Button v-if="saveFailed" @click="flushNow().catch(() => undefined)">重试保存</Button>
            <Button @click="refreshSnapshot"><template #icon><IconifyIcon icon="lucide:refresh-cw" /></template>刷新</Button>
            <Dropdown v-if="!departmentReader">
              <Button :loading="importing"><template #icon><IconifyIcon icon="lucide:file-spreadsheet" /></template>Excel</Button>
              <template #popupRender>
                <Menu @click="handleExcelMenu">
                  <MenuItem key="template"><template #icon><IconifyIcon icon="lucide:download" /></template>下载模板</MenuItem>
                  <MenuItem v-if="!readonly" key="import"><template #icon><IconifyIcon icon="lucide:upload" /></template>导入数据</MenuItem>
                  <MenuItem key="export"><template #icon><IconifyIcon icon="lucide:download" /></template>导出数据</MenuItem>
                </Menu>
              </template>
            </Dropdown>
            <Button v-if="!readonly" @click="openReuse"><template #icon><IconifyIcon icon="lucide:copy-plus" /></template>复用历史数据</Button>
            <Button v-if="!departmentReader" @click="childrenOpen = true"><template #icon><IconifyIcon icon="lucide:network" /></template>下级单位</Button>
            <Tag v-if="rollupRowCount > 0" color="purple" title="由下级汇总生成，修改须退回下级">含下级汇总 {{ rollupRowCount }} 行（只读）</Tag>
            <template v-if="selectedAttachmentField">
              <Button
                v-if="!readonly"
                :loading="attachmentUploading"
                @click="pickAttachment"
              >
                <template #icon><IconifyIcon icon="lucide:paperclip" /></template>
                上传{{ selectedAttachmentField.refKind === 'IMAGE' ? '图片' : '附件' }}
              </Button>
              <Button @click="attachmentListOpen = true">
                <template #icon><IconifyIcon icon="lucide:files" /></template>
                附件列表 {{ selectedAttachments.length }}
              </Button>
            </template>
            <Button v-if="!readonly" @click="openTransfer"><template #icon><IconifyIcon icon="lucide:user-round-pen" /></template>转派</Button>
            <Button v-if="issues.length > 0" :danger="errorCount > 0" @click="issuesOpen = true">
<template #icon><IconifyIcon icon="lucide:list-checks" /></template>
              {{ errorCount > 0 ? '校验问题' : '校验提示' }} {{ issues.length }}
            </Button>
            <Button v-if="!departmentReader" @click="openSubmissions"><template #icon><IconifyIcon icon="lucide:history" /></template>提交历史</Button>
            <Button v-if="!readonly" @click="openEmptyReport"><template #icon><IconifyIcon icon="lucide:file-check" /></template>零上报</Button>
            <Button
              v-if="!readonly"
              :loading="submitting"
              type="primary"
              @click="handleSubmit"
            >
<template #icon><IconifyIcon icon="lucide:send" /></template>
              提交审批
            </Button>
            <input
              ref="attachmentInputRef"
              :accept="selectedAttachmentField?.refKind === 'IMAGE' ? 'image/png,image/jpeg,image/gif,image/webp' : undefined"
              class="hidden"
              type="file"
              @change="onAttachmentFileChange"
            />
            <input
              ref="fileInputRef"
              accept=".xlsx"
              class="hidden"
              type="file"
              @change="onImportFileChange"
            />
          <Button @click="logOpen = true"><template #icon><IconifyIcon icon="lucide:scroll-text" /></template>操作日志</Button>
        </Space>
      </div>

      <div class="bg-card min-h-0 flex-1 overflow-hidden rounded-md" :inert="submitting || emptyReportSaving">
        <SheetEditor
          v-if="polyfillReady && fields.length > 0"
          ref="editorRef"
          :key="datasetKey"
          :fields="fields"
          :formulas="formulas"
          :layout="layout"
          :readonly="readonly"
          :rows="rows"
          @operation="handleOperation"
          @selection="handleSelection"
        />
      </div>
    </div>

    <Drawer
      v-model:open="attachmentListOpen"
      :title="`附件列表：${selectedAttachmentField?.name ?? ''}`"
      :size="480"
    >
      <Table
        :columns="attachmentColumns"
        :data-source="selectedAttachments"
        :locale="{ emptyText: '当前单元格还没有附件' }"
        :pagination="false"
        row-key="id"
        size="small"
      >
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'actions'">
            <Button
              size="small"
              type="link"
              @click="downloadAttachment(asAttachment(record))"
            >
              下载
            </Button>
            <Button
              v-if="!readonly"
              danger
              size="small"
              type="link"
              @click="removeAttachment(asAttachment(record).id)"
            >
              移除
            </Button>
          </template>
        </template>
      </Table>
    </Drawer>

    <Drawer v-model:open="logOpen" :size="560" title="领域操作日志（最近 200 条）">
      <div class="flex flex-col gap-1 font-mono text-xs">
        <div v-for="(line, index) in opsLog" :key="index" class="border-b pb-1">
          {{ line }}
        </div>
        <div v-if="opsLog.length === 0" class="text-muted-foreground">暂无操作</div>
      </div>
    </Drawer>

    <Drawer v-model:open="issuesOpen" :size="640" title="提交校验问题">
      <Table
        :columns="issueColumns"
        :custom-row="issueRow"
        :data-source="issueRows"
        :locale="{ emptyText: '暂无问题' }"
        :pagination="false"
        size="small"
      >
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'severity'">
            <Tag :color="isWarning(asIssue(record)) ? 'warning' : 'error'">
              {{ isWarning(asIssue(record)) ? '警告' : '错误' }}
            </Tag>
          </template>
          <template v-else-if="column.key === 'position'">
            <span v-if="record.displayRowNo">第 {{ record.displayRowNo }} 行</span>
            <span v-if="record.fieldCode" class="ml-1 font-mono">
              {{ record.fieldCode }}
            </span>
          </template>
        </template>
      </Table>
    </Drawer>

    <Drawer v-model:open="submissionsOpen" :size="640" title="提交历史">
      <Descriptions
        v-for="submission in submissions"
        :key="submission.id"
        bordered
        class="mb-4"
        size="small"
        :column="2"
      >
        <template #title>
          <Space>
            <span>第 {{ submission.attemptNo }} 次提交</span>
            <Tag :color="APPROVAL_STATUS_TEXT[submission.approvalStatus]?.color">
              {{ APPROVAL_STATUS_TEXT[submission.approvalStatus]?.text }}
            </Tag>
            <Tag v-if="submission.submissionType === 2" color="warning">零上报</Tag>
          </Space>
        </template>
        <template #extra>
          <Button
            v-if="canWithdraw(submission)"
            danger
            size="small"
            @click="handleWithdraw(submission)"
          >
            <template #icon><IconifyIcon icon="lucide:undo-2" /></template>
            撤回
          </Button>
        </template>
        <DescriptionsItem label="提交行数">
          {{ submission.rowCount }}
        </DescriptionsItem>
        <DescriptionsItem label="提交人">
          {{ submission.submitterUserId }}
        </DescriptionsItem>
        <DescriptionsItem label="提交时间" :span="2">
          {{ formatDateTime(submission.submitTime) }}
        </DescriptionsItem>
        <DescriptionsItem
          v-if="submission.approvalStatus === 0"
          label="审批启动"
          :span="2"
        >
          <template v-if="submission.startDeliveryStatus === 3">
            <div>{{ submission.startFailureReason }}</div>
            <span v-if="submission.startNextRetryTime">
              下次重试 {{ formatDateTime(submission.startNextRetryTime) }}
            </span>
            <Button
              v-if="String(submission.submitterUserId) === myUserId"
              type="link"
              size="small"
              @click="handleRetryApprovalStart(submission)"
            >
              重试启动审批
            </Button>
          </template>
          <span v-else-if="submission.startDeliveryStatus === 1">正在启动审批</span>
          <span v-else>等待投递审批请求</span>
        </DescriptionsItem>
        <DescriptionsItem
          v-if="submission.emptyReason"
          label="零上报说明"
          :span="2"
        >
          {{ submission.emptyReason }}
        </DescriptionsItem>
        <DescriptionsItem
          v-if="submission.approvalReason"
          label="审批意见"
          :span="2"
        >
          {{ submission.approvalReason }}
        </DescriptionsItem>
      </Descriptions>
      <Empty v-if="submissions.length === 0" description="暂无提交记录" />
    </Drawer>

    <Modal
      v-model:open="importOpen"
      :confirm-loading="importConfirming"
      :ok-button-props="{
        disabled:
          (importPreview?.errorCount ?? 0) > 0 ||
          mappingConflicts.length > 0 ||
          importRemapping,
      }"
      :width="760"
      ok-text="确认导入"
      title="Excel 导入预检"
      @ok="handleImportConfirm"
    >
      <div v-if="importPreview" class="py-2">
        <Space class="mb-3">
          <Tag color="processing">共 {{ importPreview.totalCount }} 行</Tag>
          <Tag :color="importPreview.errorCount > 0 ? 'error' : 'success'">
            {{ importPreview.errorCount > 0 ? `${importPreview.errorCount} 个错误` : '校验通过' }}
          </Tag>
          <Tag>匹配 {{ importPreview.matchedColumns.length }} 列</Tag>
        </Space>
        <Alert
          v-if="importPreview.errorCount > 0"
          class="mb-3"
          type="error"
          show-icon
          message="存在校验错误时不允许导入，请修正 Excel 后重新上传。"
        />
        <template v-if="(importPreview.headers ?? []).length > 0">
          <Table
            class="mb-3"
            :columns="mappingColumns"
            :data-source="importPreview.headers"
            :pagination="false"
            :scroll="{ y: 224 }"
            row-key="header"
            size="small"
          >
            <template #bodyCell="{ column, record }">
              <Select
                v-if="column.key === 'field'"
                :disabled="importRemapping"
                :options="importFieldOptions"
                :value="importMapping[record.header] ?? ''"
                class="w-full"
                @change="(value: unknown) => onMappingChange(record.header, String(value ?? ''))"
              />
            </template>
          </Table>
          <Alert
            v-if="mappingConflicts.length > 0"
            class="mb-3"
            type="error"
            show-icon
            :message="`${mappingConflicts.join('、')} 被多个表头同时映射，请只保留一个。`"
          />
        </template>
        <Alert
          v-else-if="importPreview.ignoredHeaders.length > 0"
          class="mb-3"
          type="warning"
          show-icon
          :message="`以下表头未匹配模板输入列，已忽略：${importPreview.ignoredHeaders.join('、')}`"
        />
        <Form
          layout="horizontal"
        :label-col="{ style: { width: '100px' } }"
        :wrapper-col="{ style: { flex: '1 1 0' } }"
        >
          <FormItem label="导入方式">
            <RadioGroup v-model:value="importMode">
              <Radio :value="1">追加到现有草稿</Radio>
              <Radio :value="2">替换全部草稿行</Radio>
            </RadioGroup>
          </FormItem>
          <template v-if="importMode === 1">
            <FormItem label="唯一标识">
              <Select
                v-model:value="duplicateKeys"
                :max-count="5"
                :options="duplicateKeyOptions"
                allow-clear
                mode="multiple"
                placeholder="不选则全部追加；选择后按这些列判断重复"
              />
            </FormItem>
            <FormItem v-if="duplicateKeys.length > 0" label="重复处理">
              <RadioGroup v-model:value="duplicateMode">
                <Radio value="SKIP">重复时跳过（保留现有数据）</Radio>
                <Radio value="OVERWRITE">重复时覆盖（以 Excel 为准）</Radio>
              </RadioGroup>
            </FormItem>
          </template>
        </Form>
        <Alert
          v-if="importMode === 2"
          class="mb-3"
          type="warning"
          show-icon
          message="替换将删除当前全部草稿行（操作日志保留，可追溯）；其他在线填报人会实时收到变更。"
        />
        <template v-if="importPreview.issues.length > 0">
          <Table
            :columns="importIssueColumns"
            :data-source="importIssueRows"
            :pagination="false"
            :scroll="{ y: 256 }"
            size="small"
          >
            <template #bodyCell="{ column, record }">
              <Tag
                v-if="column.key === 'ruleCode'"
                :color="record.severity === 2 ? 'warning' : 'error'"
              >
                {{ record.ruleCode }}
              </Tag>
            </template>
            <template v-if="importPreview.issues.length > 100" #footer>
              仅显示前 100 条，共 {{ importPreview.issues.length }} 条
            </template>
          </Table>
          <Button class="mt-3" @click="downloadImportIssueReport">
            下载完整错误报告（CSV）
          </Button>
        </template>
      </div>
    </Modal>

    <ChildrenPanel
      v-if="workItemId"
      ref="childrenPanelRef"
      v-model:open="childrenOpen"
      :deadline-time="snapshotMeta.deadlineTime"
      :editable="!readonly"
      :flush="flushNow"
      :get-version="() => serverVersion"
      :work-item-id="workItemId"
      @changed="loadSnapshot"
    />

    <Modal
      v-model:open="reuseOpen"
      :confirm-loading="reuseSaving"
      :ok-button-props="{ disabled: !reuseSubmissionId }"
      :width="560"
      ok-text="带入"
      title="复用历史数据"
      @ok="handleReuse"
    >
      <Form
        class="pt-2"
        layout="horizontal"
        :label-col="{ style: { width: '100px' } }"
        :wrapper-col="{ style: { flex: '1 1 0' } }"
      >
        <FormItem label="历史期次" required>
          <Select
            v-model:value="reuseSubmissionId"
            :loading="reuseLoading"
            :not-found-content="reuseLoading ? '加载中…' : '没有可复用的历史期次'"
            :options="reuseOptions"
            placeholder="选择审批通过的历史期次（最近 24 期）"
          />
        </FormItem>
        <FormItem label="带入方式">
          <RadioGroup v-model:value="reuseMode">
            <Radio :value="1">追加到现有草稿</Radio>
            <Radio :value="2">替换全部草稿行</Radio>
          </RadioGroup>
        </FormItem>
      </Form>
      <Alert
        v-if="reuseMode === 2"
        type="warning"
        show-icon
        message="替换将删除当前全部草稿行（操作日志保留，可追溯）；其他在线填报人会实时收到变更。"
      />
    </Modal>

    <Modal
      v-model:open="emptyReportOpen"
      :confirm-loading="emptyReportSaving"
      :ok-text="emptyReportRowCount ? '确认清空并零上报' : '确认零上报'"
      :width="560"
      title="零上报（本期无数据）"
      @ok="handleEmptyReport"
    >
      <Alert
        v-if="emptyReportRowCount > 0"
        class="mt-2"
        type="warning"
        show-icon
        :message="`确认零上报后将清空当前草稿的 ${emptyReportRowCount} 行数据。提交失败时将保留草稿。`"
      />
      <Form
        class="pt-4"
        layout="horizontal"
        :label-col="{ style: { width: '100px' } }"
        :wrapper-col="{ style: { flex: '1 1 0' } }"
      >
        <FormItem label="零上报说明" required>
          <Input
            v-model:value="emptyReportReason"
            :maxlength="200"
            placeholder="如：本期无新增项目 / 本季度无涉改事项"
          />
        </FormItem>
      </Form>
    </Modal>

    <Modal
      v-model:open="transferOpen"
      :confirm-loading="transferSaving"
      :width="560"
      title="填报职责转派"
      @ok="handleTransfer"
    >
      <Alert
        class="mt-2"
        type="warning"
        show-icon
        message="转派后您将失去本实例的编辑与提交权限，历史记录完整保留。"
      />
      <Form
        class="pt-4"
        layout="horizontal"
        :label-col="{ style: { width: '100px' } }"
        :wrapper-col="{ style: { flex: '1 1 0' } }"
      >
        <FormItem label="转派给" required>
          <Select
            v-model:value="transferTargetId"
            :options="transferUserOptions"
            option-filter-prop="label"
            placeholder="选择同组织内的接收人"
            show-search
          />
        </FormItem>
        <FormItem label="转派原因">
          <Input
            v-model:value="transferReason"
            placeholder="如：工作调整、休假交接"
          />
        </FormItem>
      </Form>
    </Modal>
  </Page>
</template>
