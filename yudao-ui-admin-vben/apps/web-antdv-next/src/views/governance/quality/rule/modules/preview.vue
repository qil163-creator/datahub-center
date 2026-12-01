<script lang="ts" setup>
import type { QualityRuleApi } from '#/api/governance/quality/rule';

import { reactive, ref } from 'vue';

import { IconifyIcon } from '@vben/icons';

import {
  Button,
  Form,
  FormItem,
  Input,
  message,
  Modal,
  Select,
} from 'antdv-next';

import { previewQualityRuleSql } from '#/api/governance/quality/rule';

const visible = ref(false);
const loading = ref(false);
const rule = ref<QualityRuleApi.Rule>();
const result = ref<QualityRuleApi.PreviewResp>();

const formData = reactive({
  column: '',
  columns: '',
  configJson: '{}',
  productType: 'MYSQL',
  tableName: '',
  whereClause: '',
});

let previewRequest = 0;

function open(row: QualityRuleApi.Rule) {
  previewRequest++;
  loading.value = false;
  rule.value = row;
  result.value = undefined;
  formData.tableName = '';
  try {
    const params = JSON.parse(row.paramSchema?.trim() || '{}');
    if (!params || typeof params !== 'object' || Array.isArray(params)) {
      throw new Error();
    }
    const { column, columns, where, ...config } = params;
    formData.column = typeof column === 'string' ? column : '';
    formData.columns = Array.isArray(columns) ? columns.join(', ') : '';
    formData.whereClause = typeof where === 'string' ? where : '';
    formData.configJson = JSON.stringify(config);
  } catch {
    visible.value = false;
    message.warning('规则参数需要是 JSON 对象，请先修改规则');
    return;
  }
  visible.value = true;
}

async function handlePreview() {
  if (!formData.tableName.trim()) {
    message.warning('请输入表名');
    return;
  }
  if (
    rule.value?.checkLevel === 'FIELD' &&
    !formData.column.trim() &&
    !formData.columns.trim()
  ) {
    message.warning('请输入检查字段');
    return;
  }
  const request = ++previewRequest;
  loading.value = true;
  result.value = undefined;
  try {
    const response = await previewQualityRuleSql({
      strategyKey: rule.value?.strategyKey,
      productType: formData.productType,
      tableName: formData.tableName.trim(),
      column: formData.column.trim() || undefined,
      columns: formData.columns.trim() || undefined,
      whereClause: formData.whereClause.trim() || undefined,
      configJson: formData.configJson,
    });
    if (request === previewRequest) result.value = response;
  } finally {
    if (request === previewRequest) loading.value = false;
  }
}

defineExpose({ open });
</script>

<template>
  <Modal
    v-model:open="visible"
    :footer="null"
    :title="`SQL 预览 - ${rule?.ruleName ?? ''}`"
    :width="960"
    destroy-on-hidden
  >
    <Form layout="vertical">
      <FormItem label="数据库类型">
        <Select
          v-model:value="formData.productType"
          :options="
            ['MYSQL', 'POSTGRESQL', 'ORACLE', 'SQLSERVER', 'DORIS'].map(
              (value) => ({ label: value, value }),
            )
          "
          class="w-36"
        />
      </FormItem>
      <FormItem label="表名">
        <Input
          v-model:value="formData.tableName"
          class="w-48"
          placeholder="请输入检测表名"
        />
      </FormItem>
      <FormItem label="单字段规则的检查字段">
        <Input v-model:value="formData.column" placeholder="例如 contact_code" />
      </FormItem>
      <FormItem label="多字段规则的检查字段">
        <Input
          v-model:value="formData.columns"
          placeholder="多个字段用英文逗号分隔"
        />
      </FormItem>
      <FormItem label="过滤条件">
        <Input v-model:value="formData.whereClause" placeholder="可选" />
      </FormItem>
      <FormItem>
        <Button :loading="loading" type="primary" @click="handlePreview">
          <template #icon><IconifyIcon icon="lucide:code" /></template>
          生成预览
        </Button>
      </FormItem>
    </Form>
    <template v-if="result">
      <div class="mt-3">
        <div class="mb-1 font-semibold">统计 SQL（总数 + 错误数）</div>
        <pre
          class="max-h-32 overflow-auto whitespace-pre-wrap rounded bg-[hsl(var(--accent))] p-2 text-xs"
          >{{ result.countSql }}</pre>
      </div>
      <div class="mt-3">
        <div class="mb-1 font-semibold">错误明细 SQL</div>
        <pre
          class="max-h-32 overflow-auto whitespace-pre-wrap rounded bg-[hsl(var(--accent))] p-2 text-xs"
          >{{ result.errorDataSql }}</pre>
      </div>
    </template>
  </Modal>
</template>
