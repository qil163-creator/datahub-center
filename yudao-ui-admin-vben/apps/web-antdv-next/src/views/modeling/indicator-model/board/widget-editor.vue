<script lang="ts" setup>
import type { IndicatorModelApi } from '#/api/modeling/indicator-model';

import { computed, ref, watch } from 'vue';

import { useAccessStore } from '@vben/stores';
import { cloneDeep } from '@vben/utils';

import {
  Button,
  Input,
  InputNumber,
  Modal,
  DateRangePicker as RangePicker,
  Select,
} from 'antdv-next';

import {
  getActiveIndicatorOptions,
  getIndicatorQueryMeta,
} from '#/api/modeling/indicator-model';
import { useObjectRequest } from '#/hooks/use-object-request';

import { options as labeledOptions, PERIOD_LABELS } from '../data';
import {
  compatibleQuerySelection,
  QUERY_MAX_DIMENSIONS,
  QUERY_MAX_INDICATORS,
} from '../query/state';
import { CHART_TYPE_OPTIONS, widgetError } from './board';

/** 看板组件编辑：标题、展示方式与指标查询（指标、维度、粒度、时间范围、行数）。 */
defineOptions({ name: 'IndicatorBoardWidgetEditor' });

const props = defineProps<{ widget?: IndicatorModelApi.BoardWidget }>();
const emit = defineEmits<{ save: [widget: IndicatorModelApi.BoardWidget] }>();
const open = defineModel<boolean>('open', { default: false });
const draft = ref<IndicatorModelApi.BoardWidget>(blank());
const range = ref<[string, string]>();
const error = ref<string>();
const options = ref<IndicatorModelApi.Option[]>([]);
const meta = ref<IndicatorModelApi.QueryMeta>();
const metaLoading = ref(false);
const metaError = ref('');
const access = useAccessStore();
const scope = computed(() =>
  JSON.stringify([
    open.value,
    access.accessToken,
    access.refreshToken,
    access.accessCodes,
  ]),
);
const selectionScope = computed(() =>
  JSON.stringify([
    scope.value,
    props.widget?.key,
    draft.value.query.indicatorIds.map(String),
  ]),
);
const metaGuard = useObjectRequest(() => selectionScope.value, () => {
  meta.value = undefined;
  metaLoading.value = false;
  metaError.value = '';
});
const optionsGuard = useObjectRequest(() => scope.value, () => {
  options.value = [];
});
const grainOptions = computed(() => {
  const periods = meta.value?.derivedPeriods ?? [];
  return labeledOptions(PERIOD_LABELS).filter(
    (item) =>
      periods.length === 0 ||
      (periods.length === 1 && item.value === periods[0]),
  );
});
const timeSupported = computed(() => meta.value?.timeSupported ?? false);
const cannotSave = computed(() => !meta.value || metaLoading.value);
const indicatorOptions = computed(() =>
  options.value.map((item) => ({
    label: `${item.name}（${item.code}）`,
    value: String(item.id),
  })),
);
const dimensionOptions = computed(() =>
  (meta.value?.dimensions ?? []).map((item) => ({
    label: item.cnName ? `${item.cnName}（${item.fieldName}）` : item.fieldName,
    value: item.fieldUid,
  })),
);

function blank(): IndicatorModelApi.BoardWidget {
  return {
    key: '',
    title: '',
    chartType: 'TABLE',
    query: { indicatorIds: [], dimensions: [], limit: 200 },
  };
}

async function loadMeta() {
  const current = metaGuard.begin();
  const ids = [...draft.value.query.indicatorIds];
  error.value = undefined;
  if (!open.value || ids.length === 0) return;
  metaLoading.value = true;
  metaError.value = '';
  try {
    const value = await getIndicatorQueryMeta(ids);
    if (!current()) return;
    const selection = compatibleQuerySelection(draft.value.query, value);
    draft.value.query.dimensions = selection.dimensions;
    if (draft.value.query.filters) draft.value.query.filters = selection.filters;
    draft.value.query.timeGrain = selection.timeGrain;
    if (!value.timeSupported) range.value = undefined;
    meta.value = value;
  } catch {
    if (current()) {
      metaError.value = '无法加载所选指标的查询配置，请重试或更换指标。';
    }
  } finally {
    if (current()) metaLoading.value = false;
  }
}

function save() {
  if (metaLoading.value || !meta.value) return;
  const [start, end] = range.value ?? [];
  const widget: IndicatorModelApi.BoardWidget = {
    ...draft.value,
    title: draft.value.title.trim(),
    query: {
      ...draft.value.query,
      timeRange: start && end ? { start, end } : undefined,
    },
  };
  const { derivedPeriods, timeSupported } = meta.value;
  if (derivedPeriods.length > 1) {
    error.value = '所选派生指标的统计周期不一致，请调整指标。';
  } else if (!timeSupported && derivedPeriods.length > 0) {
    error.value = '所选派生指标缺少可用的统计时间字段，请调整指标。';
  } else if (
    !timeSupported &&
    (widget.chartType === 'LINE' || widget.chartType === 'BAR')
  ) {
    error.value = '所选指标不支持时间查询，请更换指标或展示方式。';
  } else {
    error.value = widgetError(widget);
  }
  if (error.value) return;
  emit('save', widget);
  open.value = false;
}

watch(
  () => [open.value, props.widget] as const,
  ([visible, initialWidget]) => {
    if (!visible) return;
    const widget = initialWidget ? cloneDeep(initialWidget) : blank();
    widget.query.indicatorIds = widget.query.indicatorIds.map(String);
    widget.query.dimensions ??= [];
    const timeRange = widget.query.timeRange;
    range.value = timeRange ? [timeRange.start, timeRange.end] : undefined;
    draft.value = widget;
    error.value = undefined;
  },
  { immediate: true },
);
watch(selectionScope, loadMeta, { immediate: true });
watch(
  scope,
  async () => {
    if (!open.value) return;
    const current = optionsGuard.begin();
    try {
      const list = await getActiveIndicatorOptions();
      if (current()) options.value = list ?? [];
    } catch {
      if (current()) options.value = [];
    }
  },
  { immediate: true },
);
</script>

<template>
  <Modal
    v-model:open="open"
    :title="widget ? '编辑组件' : '添加组件'"
    :confirm-loading="metaLoading"
    :ok-button-props="{ disabled: cannotSave }"
    width="640px"
    @ok="save"
  >
    <div class="flex flex-col gap-3">
      <Input
        v-model:value="draft.title"
        :maxlength="60"
        placeholder="组件标题"
      />
      <Select
        v-model:value="draft.chartType"
        :options="[...CHART_TYPE_OPTIONS]"
      />
      <Select
        v-model:value="draft.query.indicatorIds"
        :max-count="QUERY_MAX_INDICATORS"
        :options="indicatorOptions"
        mode="multiple"
        option-filter-prop="label"
        placeholder="选择指标（1-10 个）"
      />
      <Select
        v-model:value="draft.query.dimensions"
        :disabled="cannotSave"
        :max-count="QUERY_MAX_DIMENSIONS"
        :options="dimensionOptions"
        mode="multiple"
        placeholder="维度（可选，最多 5 个）"
      />
      <div class="flex flex-wrap items-center gap-2">
        <Select
          v-model:value="draft.query.timeGrain"
          :disabled="!timeSupported || grainOptions.length === 0"
          :options="grainOptions"
          allow-clear
          class="w-28"
          placeholder="时间粒度"
        />
        <RangePicker
          v-model:value="range"
          :disabled="!timeSupported"
          value-format="YYYY-MM-DD"
        />
        <InputNumber
          v-model:value="draft.query.limit"
          :max="1000"
          :min="1"
          :precision="0"
          placeholder="行数"
        />
      </div>
      <div v-if="metaError" class="flex items-center gap-2 text-xs">
        <span class="text-destructive">{{ metaError }}</span>
        <Button size="small" type="link" @click="loadMeta">重试</Button>
      </div>
      <div v-if="error" class="text-destructive text-xs">{{ error }}</div>
    </div>
  </Modal>
</template>
