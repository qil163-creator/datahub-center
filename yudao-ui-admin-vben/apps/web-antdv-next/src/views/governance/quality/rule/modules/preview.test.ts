/* eslint-disable vue/one-component-per-file -- 使用轻量表单控件替身验证真实弹窗请求。 */
import { createApp, defineComponent, h, nextTick } from 'vue';

import { expect, it, vi } from 'vitest';

import { previewQualityRuleSql } from '#/api/governance/quality/rule';

import Preview from './preview.vue';

vi.mock('#/api/governance/quality/rule', () => ({
  previewQualityRuleSql: vi.fn().mockResolvedValue({}),
}));
vi.mock('@vben/icons', () => ({ IconifyIcon: () => null }));
vi.mock('antdv-next', () => {
  const container = defineComponent({
    setup: (_, { slots }) => () => h('div', slots.default?.()),
  });
  return {
    Button: 'button',
    Form: container,
    FormItem: container,
    Input: defineComponent({
      props: { value: { type: String, default: '' } },
      emits: ['update:value'],
      setup: (props, { emit }) => () =>
        h('input', {
          value: props.value,
          onInput: (event: Event) =>
            emit('update:value', (event.target as HTMLInputElement).value),
        }),
    }),
    Modal: container,
    Select: () => null,
    message: { warning: vi.fn() },
  };
});

it('带入已有字段及过滤条件，允许首次给内置规则填写预览字段', async () => {
  const host = document.createElement('div');
  const app = createApp(Preview);
  const modal = app.mount(host) as InstanceType<typeof Preview>;
  try {
    modal.open({
      strategyKey: 'COMPOSITE_UNIQUENESS_VALIDATION',
      paramSchema: JSON.stringify({
        columns: ['id', 'dept'],
        where: 'active = 1',
        pkColumn: 'id',
      }),
    });
    await nextTick();
    const input = (selector: string, value: string) => {
      const field = host.querySelector<HTMLInputElement>(selector)!;
      field.value = value;
      field.dispatchEvent(new Event('input'));
    };
    input('input[placeholder="请输入检测表名"]', 'orders');
    host.querySelector('button')!.click();
    expect(previewQualityRuleSql).toHaveBeenLastCalledWith({
      column: undefined,
      columns: 'id, dept',
      configJson: '{"pkColumn":"id"}',
      productType: 'MYSQL',
      strategyKey: 'COMPOSITE_UNIQUENESS_VALIDATION',
      tableName: 'orders',
      whereClause: 'active = 1',
    });

    modal.open({
      checkLevel: 'FIELD',
      paramSchema: '{}',
      strategyKey: 'NOT_NULL_VALIDATION',
    });
    await nextTick();
    input('input[placeholder="请输入检测表名"]', 'orders');
    host.querySelector('button')!.click();
    expect(previewQualityRuleSql).toHaveBeenCalledTimes(1);
    input('input[placeholder="例如 contact_code"]', 'contact_code');
    host.querySelector('button')!.click();
    expect(previewQualityRuleSql).toHaveBeenLastCalledWith({
      column: 'contact_code',
      columns: undefined,
      configJson: '{}',
      productType: 'MYSQL',
      strategyKey: 'NOT_NULL_VALIDATION',
      tableName: 'orders',
      whereClause: undefined,
    });
  } finally {
    app.unmount();
  }
});
