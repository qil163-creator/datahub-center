<script setup lang="ts">
import type { FullSyncConfig } from '#/api/dataforge/fullsync';

import { computed } from 'vue';

import {
  Button,
  InputNumber,
  Radio,
  RadioGroup,
  Select,
} from 'antdv-next';

import { FULL_SYNC_ENGINE } from '#/api/dataforge/fullsync';
import { CronTab } from '#/components/cron-tab';

import { switchExecutionMethod } from '../selection';

const props = defineProps<{
  /** 手动和周期任务可用的 Worker 分组。 */
  batchWorkerGroups: string[];
  config: FullSyncConfig;
  /** 当前配置无法发布周期任务的原因。 */
  periodicUnavailable: string;
  /** 当前配置无法发布实时任务的原因。 */
  realtimeUnavailable: string;
  /** 实时同步可用的 Worker 分组。 */
  realtimeWorkerGroups: string[];
  targetProduct?: string;
}>();
const emit = defineEmits<{ 'update:config': [config: FullSyncConfig] }>();
const realtime = computed(() => props.config.executionMethod === 'REALTIME');
const workerGroups = computed(() => realtime.value ? props.realtimeWorkerGroups : props.batchWorkerGroups);
const workerOptions = computed(() => workerGroups.value.map((group) => ({ label: group, value: group })));
let previousCron = '';
function patch<K extends keyof FullSyncConfig>(
  key: K,
  value: FullSyncConfig[K],
) {
  emit('update:config', { ...props.config, [key]: value });
}
function setExecutionMethod(value: unknown) {
  if (value !== 'MANUAL' && value !== 'CRON' && value !== 'REALTIME') return;
  if (value === props.config.executionMethod) return;
  if (props.config.executionMethod === 'CRON') previousCron = props.config.cron ?? '';
  const config = switchExecutionMethod(
    props.config,
    value,
    value === 'REALTIME' ? props.realtimeWorkerGroups : props.batchWorkerGroups,
  );
  if (value === 'CRON' && !config.cron) config.cron = previousCron;
  emit('update:config', config);
}
function setStartupMode(value: unknown) {
  if (value === 'INITIAL' || value === 'LATEST') patch('cdcStartupMode', value);
}
function setSyncDelete(value: unknown) {
  if (typeof value === 'boolean') patch('cdcSyncDelete', value);
}
const priorities = [
  { label: '最高', value: 'HIGHEST' },
  { label: '高', value: 'HIGH' },
  { label: '中', value: 'MEDIUM' },
  { label: '低', value: 'LOW' },
  { label: '最低', value: 'LOWEST' },
];
const strategies = [
  { label: '串行等待', value: 'SERIAL_WAIT' },
  { label: '串行抛弃', value: 'SERIAL_DISCARD' },
  { label: '串行优先', value: 'SERIAL_PRIORITY' },
];
function setStrategy(value: unknown) {
  if (
    typeof value === 'string' &&
    strategies.some((item) => item.value === value)
  )
    patch('executionStrategy', value);
}
function setPriority(value: unknown) {
  if (
    typeof value === 'string' &&
    priorities.some((item) => item.value === value)
  )
    patch('taskPriority', value as FullSyncConfig['taskPriority']);
}
function setWorkerGroup(value: unknown) {
  if (typeof value === 'string' && workerGroups.value.includes(value)) {
    patch('workerGroup', value);
  }
}
const executionMethods = computed(() => [
  {
    value: 'MANUAL',
    label: '手动执行',
    description: '手动启动一次全量同步，向目标表追加数据。',
  },
  {
    value: 'CRON',
    label: '周期执行（Cron）',
    description: props.periodicUnavailable || '源表和目标表须有相同的非空主键，按主键插入或更新。',
  },
  {
    value: 'REALTIME',
    label: '实时同步（CDC）',
    description: props.realtimeUnavailable || '两端须有相同的非空主键。再次启动会从断点继续，表结构变更和清空表操作不会同步。',
  },
]);
const policies = computed(() => [
  {
    key: 'error',
    label: '错误处理策略',
    help: '建表、连接或写入发生错误时',
    options: [
      { label: '错误继续执行', value: 'CONTINUE', description: realtime.value
        ? '实时同步使用单个常驻作业，仅可在草稿中保存此策略。'
        : '一张表失败后继续处理其余表，并记录失败结果。' },
      { label: '停止任务', value: 'STOP', description: '记录错误并结束本次执行。已配置重试时，按重试规则处理。' },
    ],
  },
  {
    key: 'dirty',
    label: '脏数据处理策略',
    help: '字段值违反目标表约束时',
    options: [
      { label: '忽略', value: 'IGNORE', description: !realtime.value && props.targetProduct === 'DORIS'
        ? '跳过 Doris 写入时拒绝的记录，继续写入其余数据。'
        : '仅手动或周期写入 Doris 时可跳过被拒绝的记录。当前配置可保存为草稿。' },
      { label: '停止任务', value: 'STOP', description: '目标库报告数据写入错误时，停止执行并记录错误。' },
      { label: '继续执行', value: 'CONTINUE', description: '记录异常行后继续写入。当前引擎仅支持将此策略保存到草稿。' },
    ],
  },
] as const);
function policyValue(key: 'dirty' | 'error') {
  if (key === 'dirty') return props.config.dirtyDataStrategy ?? 'STOP';
  return props.config.errorContinue ? 'CONTINUE' : 'STOP';
}
/** 第一次选择错误继续时给出的并发表数：各表并行执行，不设上限会同时启动全部表。 */
const DEFAULT_PARALLEL_TABLES = 5;
function changePolicy(key: 'dirty' | 'error', value: unknown) {
  if (key === 'error') {
    if (value === 'STOP') patch('errorContinue', false);
    if (value === 'CONTINUE') {
      emit('update:config', {
        ...props.config,
        errorContinue: true,
        maxParallelTables: props.config.maxParallelTables ?? DEFAULT_PARALLEL_TABLES,
      });
    }
  } else if (value === 'STOP' || value === 'IGNORE' || value === 'CONTINUE') {
    patch('dirtyDataStrategy', value);
  }
}
const retryFields = [
  { key: 'retryTimes', label: '失败重试次数', unit: '次', max: 1000 },
  { key: 'retryInterval', label: '失败重试间隔', unit: '分', max: 10_080 },
] as const;
</script>

<template>
  <section class="fws-properties">
    <h2 class="fws-section-title">调度周期</h2>
    <p class="fws-section-description">选择手动执行、按 Cron 表达式调度或持续同步数据变更。</p>
    <div class="fws-basic-grid fws-schedule-grid">
      <div class="fws-field" :class="{ 'fws-full-field': config.executionMethod !== 'CRON' }">
        <span id="fws-method-label" class="fws-field-label fws-required">执行方式</span>
        <RadioGroup
          aria-labelledby="fws-method-label"
          :value="config.executionMethod"
          @update:value="setExecutionMethod"
        >
          <span v-for="method in executionMethods" :key="method.value" :title="method.description">
            <Radio :value="method.value" :aria-description="method.description">
              {{ method.label }}
            </Radio>
          </span>
        </RadioGroup>
      </div>
      <div v-if="config.executionMethod === 'CRON'" class="fws-field">
        <label for="fws-cron" class="fws-required">调度周期</label>
        <CronTab
          id="fws-cron"
          :model-value="config.cron || ''"
          class="fws-cron-input"
          modal-class="fws-cron-modal"
          :modal-width="912"
          placeholder="请配置调度周期"
          @update:model-value="patch('cron', $event)"
        >
          <template #trigger="{ open }">
            <Button type="primary" @click="open">配置</Button>
          </template>
        </CronTab>
      </div>
      <template v-if="realtime">
        <div class="fws-field fws-full-field">
          <span id="fws-startup-label" class="fws-field-label fws-required">启动方式</span>
          <RadioGroup
            aria-labelledby="fws-startup-label"
            :value="config.cdcStartupMode ?? 'INITIAL'"
            @update:value="setStartupMode"
          >
            <Radio value="INITIAL">先同步现有数据，再持续同步变更</Radio>
            <Radio value="LATEST">只同步启动之后的变更</Radio>
          </RadioGroup>
        </div>
        <div class="fws-field fws-full-field">
          <span id="fws-delete-label" class="fws-field-label fws-required">删除处理</span>
          <RadioGroup
            aria-labelledby="fws-delete-label"
            :value="config.cdcSyncDelete ?? true"
            @update:value="setSyncDelete"
          >
            <Radio :value="true">来源删除数据时，同步删除目标数据</Radio>
            <Radio :value="false">来源删除数据时，保留目标数据</Radio>
          </RadioGroup>
        </div>
      </template>
    </div>

    <h2 class="fws-section-title">异常处理策略</h2>
    <p class="fws-section-description">设置任务遇到执行错误或数据异常时的处理方式。</p>
    <div class="fws-policy-list">
      <div v-for="policy in policies" :key="policy.key" class="fws-policy-row">
        <div class="fws-policy-caption">
          <span :id="`fws-policy-${policy.key}`" class="fws-required">{{ policy.label }}</span>
          <p>{{ policy.help }}</p>
        </div>
        <RadioGroup
          class="fws-policy-options"
          :aria-labelledby="`fws-policy-${policy.key}`"
          :value="policyValue(policy.key)"
          @update:value="(value) => changePolicy(policy.key, value)"
        >
          <Radio
            v-for="option in policy.options"
            :key="option.value"
            class="fws-policy-option"
            :value="option.value"
          >
            <span class="fws-policy-name">{{ option.label }}</span>
            <span class="fws-policy-description">{{ option.description }}</span>
          </Radio>
        </RadioGroup>
      </div>
    </div>

    <h2 class="fws-section-title">执行参数配置</h2>
    <p class="fws-section-description">配置任务的优先级、Worker 分组和 SeaTunnel 写入参数。</p>
    <div class="fws-basic-grid fws-execution-grid">
      <div class="fws-field">
        <label for="fws-priority">任务优先级</label>
        <Select
          id="fws-priority"
          :value="config.taskPriority"
          :options="priorities"
          placeholder="请选择任务优先级"
          @update:value="setPriority"
        />
      </div>
      <div class="fws-field">
        <label for="fws-worker">Worker分组</label>
        <Select
          id="fws-worker"
          :value="config.workerGroup"
          :options="workerOptions"
          :disabled="!workerOptions.length"
          placeholder="请选择Worker分组"
          @update:value="setWorkerGroup"
        />
      </div>
      <template v-if="config.executionMethod !== 'MANUAL'">
        <div v-for="field in retryFields" :key="field.key" class="fws-field">
          <label :for="`fws-${field.key}`">{{ field.label }}</label>
          <div class="fws-unit-input">
            <InputNumber
              :id="`fws-${field.key}`"
              :value="config[field.key]"
              :min="0"
              :max="field.max"
              :precision="0"
              :placeholder="`请输入${field.label}`"
              @update:value="patch(field.key, $event ?? 0)"
            />
            <span>{{ field.unit }}</span>
          </div>
        </div>
      </template>
      <div v-if="!realtime" class="fws-field">
        <label for="fws-delay">延迟执行时间</label>
        <div class="fws-unit-input">
          <InputNumber
            id="fws-delay"
            :value="config.delayTime"
            :min="0"
            :max="10_080"
            :precision="0"
            placeholder="请输入延迟执行时间"
            @update:value="patch('delayTime', $event ?? 0)"
          />
          <span>分</span>
        </div>
      </div>
      <div class="fws-field">
        <span id="fws-engine-label" class="fws-field-label">执行引擎</span>
        <RadioGroup aria-labelledby="fws-engine-label" :value="FULL_SYNC_ENGINE">
          <Radio :value="FULL_SYNC_ENGINE">SeaTunnel</Radio>
        </RadioGroup>
      </div>
      <div v-if="!realtime" class="fws-field">
        <label for="fws-strategy" class="fws-required">执行策略</label>
        <Select
          id="fws-strategy"
          :value="config.executionStrategy"
          :options="strategies"
          placeholder="请选择执行策略"
          @update:value="setStrategy"
        />
      </div>
      <div v-if="!realtime && config.errorContinue" class="fws-field">
        <label for="fws-parallel">每台 Worker 并发表数</label>
        <div class="fws-unit-input">
          <InputNumber
            id="fws-parallel"
            :value="config.maxParallelTables"
            :min="1"
            :max="100"
            :precision="0"
            placeholder="不限制"
            @update:value="patch('maxParallelTables', typeof $event === 'number' ? $event : undefined)"
          />
          <span>张</span>
        </div>
      </div>
      <div class="fws-field">
        <label for="fws-batch-size">每批写入行数</label>
        <div class="fws-unit-input">
          <InputNumber
            id="fws-batch-size"
            :value="config.batchSize ?? 1000"
            :min="1"
            :max="10000"
            :precision="0"
            @update:value="patch('batchSize', $event ?? 1000)"
          />
          <span>行</span>
        </div>
      </div>
    </div>
  </section>
</template>

<style src="./properties.css"></style>
