import type { VbenFormFieldSchema } from '#/adapter/form';

import { describe, expect, it, vi } from 'vitest';

import { useFormSchema } from './data';

vi.mock('#/adapter/form', async () => {
  const { z } = await import('@vben/common-ui');
  return { z };
});

describe('编码规则表单与保存接口约束', () => {
  it('新增可选模型，编辑时所属模型固定', () => {
    let editing = false;
    const schema = useFormSchema(
      () => [],
      () => [],
      () => editing,
    ) as VbenFormFieldSchema[];
    const props = schema.find((field) => field.fieldName === 'modelId')
      ?.componentProps as () => { disabled: boolean };
    expect(props().disabled).toBe(false);
    editing = true;
    expect(props().disabled).toBe(true);
  });

  it('只接受字母开头且长度最多为一百的规则编码', () => {
    const schema = useFormSchema(
      () => [],
      () => [],
      () => false,
    ) as VbenFormFieldSchema[];
    const validator = schema.find((field) => field.fieldName === 'code')
      ?.rules as { safeParse: (value: string) => { success: boolean } };
    expect(validator.safeParse('R_01').success).toBe(true);
    expect(validator.safeParse('A'.repeat(100)).success).toBe(true);
    expect(validator.safeParse('A'.repeat(101)).success).toBe(false);
    expect(validator.safeParse('1A').success).toBe(false);
    expect(validator.safeParse('A-01').success).toBe(false);
  });
});
