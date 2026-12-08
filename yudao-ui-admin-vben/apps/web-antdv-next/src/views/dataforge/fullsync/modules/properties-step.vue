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

import { CronTab } from '#/components/cron-tab';

import { switchExecutionMethod } from '../selection';

const props = defineProps<{
  /** 手动和周期任务可用的 Worker 分组。 */
  batchWorkerGroups: string[];
  config: FullSyncConfig;
  /** 不能选择周期执行的原因，可以选择时为空。 */
  periodicUnavailable: string;
  /** 不能选择实时同步的原因，可以选择时为空。 */
  realtimeUnavailable: string;
  /** 实时同步可用的 Worker 分组。 */
  realtimeWorkerGroups: string[];
}>();
const emit = defineEmits<{ 'update:config': [config: FullSyncConfig] }>();
const realtime = computed(() => props.config.executionMethod === 'REALTIME');
const workerGroups = computed(() => realtime.value ? props.realtimeWorkerGroups : props.batchWorkerGroups);
const workerOptions = computed(() => workerGroups.value.map((group) => ({ label: group, value: group })));
function patch<K extends keyof FullSyncConfig>(
  key: K,
  value: FullSyncConfig[K],
) {
  emit('update:config', { ...props.config, [key]: value });
}
function setExecutionMethod(value: unknown) {
  if (value !== 'MANUAL' && value !== 'CRON' && value !== 'REALTIME') return;
  if (value === props.config.executionMethod) return;
  if (value === 'CRON' && props.periodicUnavailable) return;
  if (value === 'REALTIME' && props.realtimeUnavailable) return;
  emit('update:config', switchExecutionMethod(
    props.config,
    value,
    value === 'REALTIME' ? props.realtimeWorkerGroups : props.batchWorkerGroups,
  ));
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
const numericFields = computed(() => [
  {
    key: 'retryTimes' as const,
    label: '失败重试次数',
    unit: '次',
    hint: realtime.value ? '同步出错后，从最近断点自动重试的最大次数' : '定义任务失败后的最大自动重试次数',
    max: 1000,
    visible: props.config.executionMethod !== 'MANUAL',
  },
  {
    key: 'retryInterval' as const,
    label: '失败重试间隔',
    unit: '分',
    hint: '定义相邻两次失败重试的间隔分钟数',
    max: 10_080,
    visible: props.config.executionMethod !== 'MANUAL',
  },
  {
    key: 'delayTime' as const,
    label: '延迟执行时间',
    unit: '分',
    hint: '定义调度触发后的延迟执行分钟数',
    max: 10_080,
    visible: !realtime.value,
  },
].filter((field) => field.visible));
</script>

<template>
  <section class="fws-properties">
    <h2 class="fws-section-title">调度周期</h2>
    <p class="fws-section-description">
      设置任务的运行方式：手动执行一次，按 Cron 表达式周期执行，或持续同步来源库的数据变更。
    </p>
    <p class="fws-section-description">
      手动任务使用追加写入，仅允许发起一次。周期任务和实时同步要求两端使用相同的非空主键，运行时按主键插入或更新，保留目标表独有的数据。
    </p>
    <p v-if="periodicUnavailable" class="fws-section-description">{{ periodicUnavailable }}</p>
    <div class="fws-schedule-row" :class="{ 'fws-schedule-row-compact': realtime }">
      <label class="fws-required">执行方式</label>
      <RadioGroup
        :value="config.executionMethod"
        @update:value="setExecutionMethod"
      >
        <Radio value="MANUAL">手动执行</Radio>
        <Radio value="CRON" :disabled="!!periodicUnavailable">Cron表单式</Radio>
        <span :title="realtimeUnavailable || undefined">
          <Radio value="REALTIME" :disabled="!!realtimeUnavailable">实时同步（CDC）</Radio>
        </span>
      </RadioGroup>
      <template v-if="config.executionMethod === 'CRON'">
        <label class="fws-required fws-cron-label">调度周期</label>
        <CronTab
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
      </template>
    </div>
    <template v-if="realtime">
      <div class="fws-schedule-row fws-schedule-row-compact">
        <label class="fws-required">启动方式</label>
        <RadioGroup
          aria-label="启动方式"
          :value="config.cdcStartupMode ?? 'INITIAL'"
          @update:value="setStartupMode"
        >
          <Radio value="INITIAL">先同步现有数据，再持续同步变更</Radio>
          <Radio value="LATEST">只同步启动之后的变更</Radio>
        </RadioGroup>
      </div>
      <div class="fws-schedule-row fws-schedule-row-compact">
        <label class="fws-required">删除处理</label>
        <RadioGroup
          aria-label="删除处理"
          :value="config.cdcSyncDelete ?? true"
          @update:value="setSyncDelete"
        >
          <Radio :value="true">来源删除数据时，同步删除目标数据</Radio>
          <Radio :value="false">来源删除数据时，保留目标数据</Radio>
        </RadioGroup>
      </div>
      <p class="fws-section-description fws-realtime-note">
        发布后在任务列表启动和停止。停止后再次启动，会从上次同步到的位置继续。来源表的结构变更和清空表操作不会同步到目标表。
      </p>
    </template>

    <h2 class="fws-section-title">异常处理策略</h2>
    <p class="fws-section-description">
      用于控制任务在执行异常或数据异常发生时的处理方式。
    </p>
    <p v-if="realtime" class="fws-section-description">
      出现连接或写入错误时，按下方的失败重试设置从最近的断点自动重试。重试用尽后同步中断，可在任务列表恢复运行。
    </p>
    <p v-else class="fws-section-description">
      出现连接、写入或脏数据错误时停止同步。请在同步实例中核对每张表的执行结果。
    </p>

    <h2 class="fws-section-title">执行参数配置</h2>
    <div class="fws-resource-grid">
      <div v-if="!realtime" class="fws-field">
        <label class="fws-required">执行策略</label>
        <div>
          <Select
            :value="config.executionStrategy"
            :options="strategies"
            placeholder="请选择执行策略"
            @update:value="setStrategy"
          />
          <p class="fws-field-hint">定义任务节点的执行组织方式</p>
        </div>
      </div>
      <div class="fws-field">
        <label>任务优先级</label>
        <div>
          <Select
            :value="config.taskPriority"
            :options="priorities"
            placeholder="请选择任务优先级"
            @update:value="setPriority"
          />
          <p class="fws-field-hint">定义任务调度的优先级顺序</p>
        </div>
      </div>
      <div class="fws-field">
        <label>Worker分组</label>
        <div>
          <Select
            :value="config.workerGroup"
            :options="workerOptions"
            :disabled="!workerOptions.length"
            placeholder="请选择Worker分组"
            @update:value="setWorkerGroup"
          />
          <p class="fws-field-hint">
            {{ realtime ? '使用管理员为实时同步配置的 Worker 分组' : '使用管理员为 SeaTunnel 配置的 Worker 分组' }}
          </p>
        </div>
      </div>
      <div v-for="field in numericFields" :key="field.key" class="fws-field">
        <label>{{ field.label }}</label>
        <div>
          <div class="fws-unit-input">
            <InputNumber
              :value="config[field.key]"
              :min="0"
              :max="field.max"
              :precision="0"
              :placeholder="`请输入${field.label}`"
              @update:value="patch(field.key, $event ?? 0)"
            /><span>{{ field.unit }}</span>
          </div>
          <p class="fws-field-hint">{{ field.hint }}</p>
        </div>
      </div>
    </div>
  </section>
</template>
