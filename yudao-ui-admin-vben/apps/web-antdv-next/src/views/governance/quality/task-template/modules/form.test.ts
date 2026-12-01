/* eslint-disable vue/one-component-per-file -- 保留真实表单逻辑，替换通用控件。 */
import type { App } from 'vue';

import { createApp, defineComponent, h, nextTick } from 'vue';

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  createTaskTemplate,
  getTaskTemplate,
  updateTaskTemplate,
} from '#/api/governance/quality/template';

import TaskTemplateForm from './form.vue';

const harness = vi.hoisted(() => ({
  close: () => {},
  confirm: async () => {},
  setState: vi.fn(),
  validate: vi.fn(async () => {}),
}));

vi.mock('@vben/stores', () => ({
  useAccessStore: () => ({ accessToken: 'editor', refreshToken: '' }),
}));
vi.mock('@vben/common-ui', () => ({
  useVbenModal: (options: {
    onConfirm: () => Promise<void>;
    onOpenChange: (open: boolean) => void;
  }) => {
    harness.confirm = options.onConfirm;
    harness.close = () => options.onOpenChange(false);
    const Modal = defineComponent({
      setup: (_, { slots }) => () => h('section', slots.default?.()),
    });
    return [Modal, {
      close: harness.close,
      lock: vi.fn(),
      open: vi.fn(),
      setState: harness.setState,
      unlock: vi.fn(),
    }];
  },
}));
vi.mock('#/api/dataforge/database', () => ({
  getDatabaseSimpleList: vi.fn(async () => []),
}));
vi.mock('#/api/governance/quality/ruleset', () => ({
  getRuleSetSimpleList: vi.fn(async () => []),
}));
vi.mock('#/api/governance/quality/rule', () => ({
  getQualityRuleSimpleList: vi.fn(async () => [
    { id: '9007199254740997', ruleName: '大编号规则' },
  ]),
}));
vi.mock('#/api/governance/quality/template', () => ({
  createTaskTemplate: vi.fn(),
  getTaskTemplate: vi.fn(),
  updateTaskTemplate: vi.fn(),
}));
vi.mock('antdv-next', () => {
  const Container = defineComponent({
    setup: (_, { slots }) => () => h('div', slots.default?.()),
  });
  return {
    Alert: Container,
    Form: defineComponent({
      setup: (_, { expose, slots }) => {
        expose({ validate: harness.validate });
        return () => h('div', slots.default?.());
      },
    }),
    FormItem: Container,
    Input: Container,
    InputNumber: Container,
    Select: defineComponent({
      setup: (_, { attrs }) => () => h('div', {
        'data-placeholder': attrs.placeholder,
        'data-selection': JSON.stringify(attrs.value),
        'data-options': JSON.stringify(attrs.options),
      }),
    }),
    TextArea: Container,
    message: { success: vi.fn() },
  };
});

let app: App;
let host: HTMLDivElement;

function mount() {
  app = createApp(TaskTemplateForm);
  return app.mount(host) as unknown as {
    open: (id?: string) => Promise<void>;
  };
}

beforeEach(() => {
  vi.clearAllMocks();
  host = document.createElement('div');
  document.body.append(host);
});
afterEach(() => {
  app.unmount();
  host.remove();
});

describe('质量任务模板弹窗', () => {
  it('忽略关窗前的迟到详情，并无损保存随后打开的模板与规则编号', async () => {
    const a = Promise.withResolvers<{ templateName: string }>();
    const b = Promise.withResolvers<Awaited<ReturnType<typeof getTaskTemplate>>>();
    vi.mocked(getTaskTemplate).mockReturnValueOnce(a.promise).mockReturnValueOnce(b.promise);
    const form = mount();
    const openingA = form.open('9007199254740993');
    await harness.confirm();
    expect(updateTaskTemplate).not.toHaveBeenCalled();
    harness.close();
    const openingB = form.open('9007199254740995');
    b.resolve({
      templateName: '模板 B',
      datasourceConnId: '9007199254740999',
      ruleSourceType: 'SPECIFY_RULE',
      ruleIds: '9007199254740997',
    });
    await openingB;
    a.resolve({ templateName: '模板 A' });
    await openingA;
    await nextTick();

    const select = host.querySelector<HTMLElement>('[data-placeholder="请选择规则（可多选）"]');
    expect(select?.dataset.selection).toBe('["9007199254740997"]');
    expect(select?.dataset.options).toContain('"value":"9007199254740997"');
    await harness.confirm();
    expect(updateTaskTemplate).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      id: '9007199254740995',
      templateName: '模板 B',
      datasourceConnId: '9007199254740999',
      ruleIds: '9007199254740997',
    }));
    expect(createTaskTemplate).not.toHaveBeenCalled();
  });

  it('校验期间切换模板会使旧提交失效', async () => {
    vi.mocked(getTaskTemplate).mockResolvedValueOnce({ templateName: '模板 A' })
      .mockResolvedValueOnce({ templateName: '模板 B' });
    const form = mount();
    await form.open('1');
    await nextTick();
    const validation = Promise.withResolvers<undefined>();
    harness.validate.mockReturnValueOnce(validation.promise);
    const save = harness.confirm();
    expect(harness.validate).toHaveBeenCalledOnce();
    await form.open('2');
    validation.resolve(undefined);
    await save;
    expect(updateTaskTemplate).not.toHaveBeenCalled();
    await nextTick();
    await harness.confirm();
    expect(updateTaskTemplate).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      id: '2',
      templateName: '模板 B',
    }));
  });
});
