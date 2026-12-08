<script lang="ts" setup>
import type { VxeTableGridOptions } from '#/adapter/vxe-table';
import type { QualityAuditLogApi } from '#/api/governance/quality/auditlog';
import type { QualityTaskInstanceApi } from '#/api/governance/quality/instance';

import { computed, onBeforeUnmount, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';

import { useAccess } from '@vben/access';
import { Page } from '@vben/common-ui';
import { IconifyIcon } from '@vben/icons';
import { useAccessStore } from '@vben/stores';
import { formatDateTime } from '@vben/utils';

import { Button, Descriptions, DescriptionsItem, Modal, Tag } from 'antdv-next';

import {
  ACTION_ICON,
  TableAction,
  useVbenVxeGrid,
} from '#/adapter/business-vxe-table';
import {
  getAuditLogPage,
  getMetricTrend,
} from '#/api/governance/quality/auditlog';
import {
  getTaskInstance,
  getTaskInstancePage,
} from '#/api/governance/quality/instance';
import { parseResourceId } from '#/utils/resource-id';

import MetricTrendChart from './modules/metric-trend-chart.vue';

defineOptions({ name: 'GovernanceQualityTaskInstance' });

const STATUS_OPTIONS = [
  { label: '排队中', value: 'QUEUED', color: 'default' },
  { label: '运行中', value: 'RUNNING', color: 'processing' },
  { label: '成功', value: 'SUCCESS', color: 'success' },
  { label: '失败', value: 'FAILED', color: 'error' },
  { label: '结果待确认', value: 'UNKNOWN', color: 'warning' },
];
const RUN_TYPE_OPTIONS = [
  { label: '手动', value: 'MANUAL' },
  { label: '调度', value: 'SCHEDULE' },
  { label: 'ETL 批次质检', value: 'ETL_TARGET_BATCH' },
  { label: '研发关联质检', value: 'DATAFORGE' },
];
/** 批次绑定只记录受理；检测结论以实例状态为准 */
const ETL_BATCH_STATE_LABELS: Record<string, string> = { QUEUED: '已受理' };

function statusOption(value?: string) {
  return STATUS_OPTIONS.find((item) => item.value === value);
}
function priorityLabel(priority?: string) {
  return new Map([['HIGH', '高'], ['MID', '中'], ['LOW', '低']]).get(priority ?? '') ?? '-';
}

function runTypeLabel(value?: string) {
  return (
    RUN_TYPE_OPTIONS.find((item) => item.value === value)?.label ?? value ?? '-'
  );
}
function displayOrDash(value?: null | number | string) {
  return value === null || value === undefined || value === '' ? '-' : value;
}
function yesNo(value?: boolean) {
  if (value === undefined || value === null) return '-';
  return value ? '是' : '否';
}

const { hasAccessByCodes } = useAccess();
/** 跳转入口按菜单按钮权限显示；ETL 运行记录接口仍做最终校验 */
const canQueryEtl = computed(() => hasAccessByCodes(['dataforge:etl:query']));
const accessStore = useAccessStore();
const route = useRoute();
const router = useRouter();

const detailVisible = ref(false);
const detail = ref<QualityTaskInstanceApi.Instance>();
const canQueryAuditLog = computed(() =>
  hasAccessByCodes(['governance:quality-audit-log:query']),
);
const ruleResults = ref<QualityAuditLogApi.AuditLog[]>([]);
const trendFor = ref<QualityAuditLogApi.AuditLog>();
const trendPoints = ref<QualityAuditLogApi.MetricTrendPoint[]>([]);
const rulePageSize = 100;
const rulePage = ref(1);
const ruleTotal = ref(0);
const rulesLoading = ref(false);
let trendSeq = 0;

/** 表行数波动检测的历史行数与预期区间 */
async function showTrend(item: QualityAuditLogApi.AuditLog) {
  if (item.id === undefined || item.id === null) return;
  const seq = ++trendSeq;
  trendFor.value = item;
  trendPoints.value = [];
  try {
    const points = await getMetricTrend(item.id);
    if (seq === trendSeq) trendPoints.value = points ?? [];
  } catch {
    // 请求层已统一提示错误
  }
}
let detailSeq = 0;

const RESULT_LABELS: Record<string, { color: string; label: string }> = {
  PASS: { color: 'success', label: '通过' },
  FAIL: { color: 'error', label: '未通过' },
  ERROR: { color: 'warning', label: '执行出错' },
  SKIPPED: { color: 'default', label: '跳过' },
  NOT_RUN: { color: 'default', label: '未执行' },
};

function closeDetail() {
  ++detailSeq;
  detailVisible.value = false;
  detail.value = undefined;
  ruleResults.value = [];
  rulePage.value = 1;
  ruleTotal.value = 0;
  rulesLoading.value = false;
  trendFor.value = undefined;
  trendPoints.value = [];
  ++trendSeq;
}

/** 规则级结果；表行数波动检测的 indexValue 为行数，errorDetail 为判定说明 */
async function loadRuleResults(
  instanceId: QualityTaskInstanceApi.Instance['id'],
  seq: number,
  pageNo = 1,
) {
  if (
    !canQueryAuditLog.value ||
    instanceId === undefined ||
    instanceId === null
  )
    return;
  rulesLoading.value = true;
  try {
    const page = await getAuditLogPage({
      instanceId,
      pageNo,
      pageSize: rulePageSize,
    });
    if (seq !== detailSeq) return;
    ruleResults.value = page.list ?? [];
    rulePage.value = pageNo;
    ruleTotal.value = page.total;
    trendFor.value = undefined;
    trendPoints.value = [];
    ++trendSeq;
  } catch {
    // 请求层已统一提示错误，保留上次成功加载的结果。
  } finally {
    if (seq === detailSeq) rulesLoading.value = false;
  }
}

async function openDetail(row: Pick<QualityTaskInstanceApi.Instance, 'id'>) {
  if (row.id === undefined || row.id === null) return;
  closeDetail();
  const seq = detailSeq;
  try {
    const result = await getTaskInstance(row.id);
    if (seq !== detailSeq) return;
    detail.value = result;
    ruleResults.value = [];
    detailVisible.value = true;
    void loadRuleResults(row.id, seq);
  } catch {
    // 请求层已统一提示错误，这里只丢弃本次结果
  }
}

function openEtlRecord(etlBatch?: null | QualityTaskInstanceApi.EtlBatch) {
  const recordId = parseResourceId(etlBatch?.recordId);
  if (!canQueryEtl.value || !recordId) return;
  closeDetail();
  void router.push({ name: 'DataforgeEtlRecord', query: { recordId } });
}

watch(
  () => route.query.instanceId,
  (value) => {
    const id = parseResourceId(value);
    if (id) void openDetail({ id });
  },
  { immediate: true },
);
onBeforeUnmount(() => {
  ++detailSeq;
});

const [Grid, gridApi] = useVbenVxeGrid({
  formOptions: {
    schema: [
      {
        fieldName: 'instanceName',
        label: '实例名称',
        component: 'Input',
        componentProps: { allowClear: true, placeholder: '请输入实例名称' },
      },
      {
        fieldName: 'runType',
        label: '运行类型',
        component: 'Select',
        componentProps: {
          allowClear: true,
          options: RUN_TYPE_OPTIONS,
          placeholder: '请选择运行类型',
        },
      },
      {
        fieldName: 'instanceStatus',
        label: '状态',
        component: 'Select',
        componentProps: {
          allowClear: true,
          options: STATUS_OPTIONS.map(({ label, value }) => ({ label, value })),
          placeholder: '请选择状态',
        },
      },
    ],
  },
  gridOptions: {
    scrollbarConfig: { height: 6 },
    showOverflow: false,
    columns: [
      { field: 'id', title: '编号', width: 70 },
      {
        field: 'instanceName',
        title: '实例名称',
        minWidth: 220,
        align: 'left',
      },
      { field: 'taskName', title: '任务名称', width: 150 },
      {
        field: 'runType',
        title: '运行类型',
        width: 110,
        formatter: ({ cellValue }) => runTypeLabel(cellValue),
      },
      {
        field: 'instanceStatus',
        title: '状态',
        width: 100,
        slots: { default: 'instanceStatus' },
      },
      {
        field: 'etlBatch',
        title: 'ETL 来源',
        minWidth: 190,
        slots: { default: 'etlSource' },
      },
      {
        field: 'startTime',
        title: '开始时间',
        width: 165,
        formatter: 'formatDateTime',
      },
      { field: 'durationMs', title: '耗时(ms)', width: 90 },
      { field: 'totalCount', title: '检测总数', width: 90 },
      { field: 'failCount', title: '失败数', width: 80 },
      { field: 'passRate', title: '通过率(%)', width: 90 },
      { field: 'score', title: '评分', width: 80 },
      {
        field: 'execUser',
        title: '执行用户',
        width: 100,
        formatter: ({ cellValue }) => cellValue || '-',
      },
      {
        title: '操作',
        width: 168,
        fixed: 'right',
        showOverflow: false,
        slots: { default: 'actions' },
      },
    ],
    height: 'auto',
    keepSource: true,
    proxyConfig: {
      ajax: {
        query: async ({ page }, formValues) => {
          return await getTaskInstancePage({
            pageNo: page.currentPage,
            pageSize: page.pageSize,
            ...formValues,
          });
        },
      },
    },
    rowConfig: { keyField: 'id', isHover: true },
    toolbarConfig: { refresh: true, search: true },
  } as VxeTableGridOptions<QualityTaskInstanceApi.Instance>,
});

watch(
  () => [accessStore.accessToken, accessStore.refreshToken],
  () => {
    closeDetail();
    gridApi.query();
  },
);
</script>

<template>
  <Page auto-content-height>
    <Grid class="subtle-grid-scrollbar" table-title="任务实例监控">
      <template #instanceStatus="{ row }">
        <Tag :color="statusOption(row.instanceStatus)?.color ?? 'default'">
          {{
            statusOption(row.instanceStatus)?.label ??
            displayOrDash(row.instanceStatus)
          }}
        </Tag>
      </template>
      <template #etlSource="{ row }">
        <span v-if="row.etlBatch">
          运行 #{{ row.etlBatch.recordId }} · 批次 #{{
            row.etlBatch.targetBatchId
          }}
        </span>
        <span v-else class="text-muted-foreground">-</span>
      </template>
      <template #actions="{ row }">
        <TableAction
          :actions="[
            {
              label: '详情',
              type: 'link',
              icon: ACTION_ICON.VIEW,
              onClick: openDetail.bind(null, row),
            },
            {
              label: 'ETL 运行',
              icon: 'lucide:workflow',
              type: 'link',
              auth: ['dataforge:etl:query'],
              ifShow: !!row.etlBatch,
              onClick: () => openEtlRecord(row.etlBatch),
            },
          ]"
        />
      </template>
    </Grid>

    <Modal
      v-model:open="detailVisible"
      :footer="null"
      :width="960"
      title="实例详情"
      @cancel="closeDetail"
    >
      <Descriptions :column="2" bordered size="small">
        <DescriptionsItem :span="2" label="实例名称">
          {{ detail?.instanceName }}
        </DescriptionsItem>
        <DescriptionsItem label="任务名称">
          {{ detail?.taskName ?? '-' }}
        </DescriptionsItem>
        <DescriptionsItem label="运行类型">
          {{ runTypeLabel(detail?.runType) }}
        </DescriptionsItem>
        <DescriptionsItem label="状态">
          {{
            statusOption(detail?.instanceStatus)?.label ??
            displayOrDash(detail?.instanceStatus)
          }}
        </DescriptionsItem>
        <DescriptionsItem label="运行次数">
          {{ detail?.runCount ?? '-' }}
        </DescriptionsItem>
        <DescriptionsItem label="Worker 分组">
          {{ detail?.workerGroup ?? '-' }}
        </DescriptionsItem>
        <DescriptionsItem label="任务优先级">
          {{ priorityLabel(detail?.priority) }}
        </DescriptionsItem>
        <DescriptionsItem label="执行尝试次数">
          {{ detail?.attemptCount ?? '-' }}
        </DescriptionsItem>
        <DescriptionsItem label="最早可执行时间">
          {{ formatDateTime(detail?.dueAt) || '-' }}
        </DescriptionsItem>
        <DescriptionsItem label="首次执行时间">
          {{ formatDateTime(detail?.firstStartTime ?? detail?.startTime) || '-' }}
        </DescriptionsItem>
        <DescriptionsItem label="本次开始时间">
          {{ formatDateTime(detail?.startTime) || '-' }}
        </DescriptionsItem>
        <DescriptionsItem label="结束时间">
          {{ formatDateTime(detail?.endTime) || '-' }}
        </DescriptionsItem>
        <DescriptionsItem label="运行耗时">
          {{ detail?.durationMs ?? '-' }} ms
        </DescriptionsItem>
        <DescriptionsItem label="检测总数">
          {{ displayOrDash(detail?.totalCount) }}
        </DescriptionsItem>
        <DescriptionsItem label="失败数">
          {{ displayOrDash(detail?.failCount) }}
        </DescriptionsItem>
        <DescriptionsItem label="通过率">
          {{
            detail?.passRate === null || detail?.passRate === undefined
              ? '-'
              : `${detail.passRate}%`
          }}
        </DescriptionsItem>
        <DescriptionsItem label="质量评分">
          {{ displayOrDash(detail?.score) }}
        </DescriptionsItem>
        <DescriptionsItem label="执行用户">
          {{ detail?.execUser ?? '-' }}
        </DescriptionsItem>
        <DescriptionsItem label="主机">
          {{ detail?.host ?? '-' }}
        </DescriptionsItem>
        <DescriptionsItem v-if="detail?.errorFlag" :span="2" label="错误标识">
          {{ detail?.errorFlag }}
        </DescriptionsItem>
      </Descriptions>
      <template v-if="detail?.etlBatch">
        <div class="mb-2 mt-4 flex items-center justify-between">
          <strong>ETL 来源</strong>
          <Button
            v-if="canQueryEtl"
            size="small"
            type="link"
            @click="openEtlRecord(detail?.etlBatch)"
          >
            <template #icon><IconifyIcon icon="lucide:workflow" /></template>
            查看 ETL 运行
          </Button>
        </div>
        <p class="text-muted-foreground mb-2 text-xs">
          检测范围限定为该次 ETL
          目标批次中准入的合格行及允许的警告行，不扫描整张目标表；检测结论以上方实例状态为准。
        </p>
        <Descriptions :column="2" bordered size="small">
          <DescriptionsItem label="运行编号">
            {{ detail.etlBatch.recordId }}
          </DescriptionsItem>
          <DescriptionsItem label="目标批次">
            {{ detail.etlBatch.targetBatchId }}
          </DescriptionsItem>
          <DescriptionsItem label="目标节点">
            {{ displayOrDash(detail.etlBatch.sinkNodeId) }}
          </DescriptionsItem>
          <DescriptionsItem label="质量节点 / 批次">
            {{ displayOrDash(detail.etlBatch.qualityNodeId) }} /
            {{ displayOrDash(detail.etlBatch.qualityBatchId) }}
          </DescriptionsItem>
          <DescriptionsItem label="内联报告">
            {{ displayOrDash(detail.etlBatch.inlineReportId) }}
          </DescriptionsItem>
          <DescriptionsItem label="受理状态">
            {{
              ETL_BATCH_STATE_LABELS[detail.etlBatch.state ?? ''] ??
              displayOrDash(detail.etlBatch.state)
            }}
          </DescriptionsItem>
          <DescriptionsItem label="落库行数">
            {{ displayOrDash(detail.etlBatch.rowCount) }}
          </DescriptionsItem>
          <DescriptionsItem label="准入行数">
            {{ displayOrDash(detail.etlBatch.admittedRowCount) }}
          </DescriptionsItem>
          <DescriptionsItem label="允许警告行准入">
            {{ yesNo(detail.etlBatch.allowWarnings) }}
          </DescriptionsItem>
          <DescriptionsItem label="来源运行标识">
            {{ displayOrDash(detail.etlBatch.runId) }}
          </DescriptionsItem>
          <DescriptionsItem
            v-if="detail.etlBatch.replayOfBatchId"
            :span="2"
            label="回放来源"
          >
            批次 #{{ detail.etlBatch.replayOfBatchId }} · 运行 #{{
              displayOrDash(detail.etlBatch.replayOfRecordId)
            }}
            · 整改提交 #{{
              displayOrDash(detail.etlBatch.workOrderSubmissionId)
            }}
          </DescriptionsItem>
        </Descriptions>
      </template>
      <template v-if="ruleResults.length > 0">
        <h4 class="mb-2 mt-4 font-medium">规则检测结果</h4>
        <table class="w-full border-collapse text-xs">
          <thead>
            <tr class="text-left">
              <th class="border p-1">规则</th>
              <th class="border p-1">检查对象</th>
              <th class="border p-1">结果</th>
              <th class="border p-1">指标值</th>
              <th class="border p-1">说明</th>
              <th class="border p-1">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in ruleResults" :key="String(item.id)">
              <td class="border p-1">{{ displayOrDash(item.ruleName) }}</td>
              <td class="border p-1">
                {{ displayOrDash(item.tableName) }} /
                {{ displayOrDash(item.checkField) }}
              </td>
              <td class="border p-1">
                <Tag :color="RESULT_LABELS[item.resultType ?? '']?.color">
                  {{
                    RESULT_LABELS[item.resultType ?? '']?.label ??
                    displayOrDash(item.resultType)
                  }}
                </Tag>
              </td>
              <td class="border p-1">
                {{
                  item.metricKey === 'ROW_COUNT'
                    ? `${item.indexValue} 行`
                    : displayOrDash(item.indexValue)
                }}
              </td>
              <td class="border p-1">{{ displayOrDash(item.errorDetail) }}</td>
              <td class="border p-1">
                <Button
                  v-if="item.metricKey"
                  size="small"
                  type="link"
                  @click="showTrend(item)"
                >
                  趋势
                </Button>
              </td>
            </tr>
          </tbody>
        </table>
        <div
          v-if="ruleTotal > rulePageSize"
          class="my-2 flex items-center justify-end gap-2"
        >
          <Button
            size="small"
            :disabled="rulesLoading || rulePage <= 1"
            @click="loadRuleResults(detail?.id, detailSeq, rulePage - 1)"
          >
            上一页
          </Button>
          <span>第 {{ rulePage }} / {{ Math.ceil(ruleTotal / rulePageSize) }} 页</span>
          <Button
            size="small"
            :disabled="rulesLoading || rulePage * rulePageSize >= ruleTotal"
            @click="loadRuleResults(detail?.id, detailSeq, rulePage + 1)"
          >
            下一页
          </Button>
        </div>
        <template v-if="trendFor">
          <h4 class="mb-2 mt-4 font-medium">
            {{ displayOrDash(trendFor.ruleName) }} · 行数趋势
          </h4>
          <MetricTrendChart
            v-if="trendPoints.length > 0"
            :key="String(trendFor.id)"
            :points="trendPoints"
          />
          <p v-else class="text-muted-foreground text-xs">暂无趋势数据</p>
        </template>
      </template>
    </Modal>
  </Page>
</template>
