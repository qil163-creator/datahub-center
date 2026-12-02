/* eslint-disable vue/one-component-per-file -- 保留真实编辑器初始化，仅隔离选项和控件。 */
import type { App } from 'vue';

import { createApp, defineComponent, h, nextTick } from 'vue';

import { afterEach, describe, expect, it, vi } from 'vitest';

import * as api from '#/api/modeling/tablemodel';

import { logicFieldPayload, validateLogicFields } from '../editor-state';
import LogicEditor from './logic-editor.vue';

vi.mock('@vben/access', () => ({ useAccess: () => ({ hasAccessByCodes: () => true }) }));
vi.mock('@vben/hooks', () => ({ getDictOptions: () => [], useAntdDesignTokens: () => ({ tokens: { borderRadius: 6 } }) }));
vi.mock('@vben/stores', () => ({ useAccessStore: () => ({ accessToken: 'session', refreshToken: '', accessCodes: [] }) }));
vi.mock('@vueuse/core', async () => {
  const { ref } = await import('vue');
  return { useMediaQuery: () => ref(false) };
});
vi.mock('#/api/modeling/datadomain', () => ({
  getDataDomain: vi.fn(async (id: api.TableModelApi.Id) => ({
    id, code: 'orders', name: '订单',
  })),
}));
vi.mock('#/api/modeling/tablemodel', () => ({
  createTableModel: vi.fn(),
  getTableModel: vi.fn(),
  getTableModelPage: vi.fn(),
  getTableModelDesign: vi.fn(),
  modelSaveData: (value: unknown) => value,
  saveTableModelDraft: vi.fn(),
  updateTableModel: vi.fn(),
}));
vi.mock('../options', async () => {
  const { ref } = await import('vue');
  return {
    useLogicOptions: () => ({
      bizCategories: ref([{ id: '7', name: '订单' }]), bizCategoriesFailed: ref(false),
      domains: ref([]), dataDomains: ref([]), entities: ref([]), users: ref([]), documents: ref([]),
      standards: ref([]), codeTables: ref([]), classifications: ref([]), levels: ref([]), layers: ref([]),
      loading: ref(false), error: ref(''), load: vi.fn(async () => {}),
    }),
  };
});
vi.mock('../icons', () => ({ QdIcon: () => null }));
vi.mock('./field-grid.vue', () => ({
  default: defineComponent({
    props: { modelValue: { type: Array, required: true } },
    setup: (props, { slots }) => () => h('div', [
      h('pre', { 'data-test-fields': true }, JSON.stringify(props.modelValue)),
      slots.actions?.(),
    ]),
  }),
}));
const dialogs = vi.hoisted(() => ({
  importOpen: vi.fn(),
  sqlOpen: vi.fn(),
  emitImport: undefined as ((fields: unknown[]) => void) | undefined,
  emitSql: undefined as ((fields: unknown[], replace: boolean) => void) | undefined,
}));
vi.mock('./field-import-modal.vue', () => ({
  default: defineComponent({
    emits: ['import'],
    setup(_, { emit, expose }) {
      dialogs.emitImport = (fields) => emit('import', fields);
      expose({ open: dialogs.importOpen });
      return () => null;
    },
  }),
}));
vi.mock('./sql-parse-modal.vue', () => ({
  default: defineComponent({
    emits: ['import'],
    setup(_, { emit, expose }) {
      dialogs.emitSql = (fields, replace) => emit('import', fields, replace);
      expose({ open: dialogs.sqlOpen });
      return () => null;
    },
  }),
}));
vi.mock('antdv-next', () => {
  const plain = defineComponent({ setup: (_, { slots }) => () => h('div', slots.default?.()) });
  const select = defineComponent({
    props: { mode: String, placeholder: String, value: [Array, Number, String] },
    emits: ['update:value'],
    setup: (props, { emit }) => () => h('input', {
      placeholder: props.placeholder,
      value: Array.isArray(props.value) ? props.value.join(',') : props.value,
      onChange: (event: Event) => {
        const value = (event.target as HTMLInputElement).value;
        emit('update:value', props.mode === 'multiple' ? value.split(',') : value);
      },
    }),
  });
  return {
    Alert: plain, Button: plain, ConfigProvider: plain, Input: plain, Popover: plain, Radio: plain,
    RadioGroup: plain, Select: select, Spin: plain, TextArea: plain,
    message: { success: vi.fn(), warning: vi.fn() },
  };
});

let app: App | undefined;
let host: HTMLDivElement;
afterEach(() => {
  app?.unmount();
  app = undefined;
  host.remove();
});

describe('逻辑表编辑器默认主键', () => {
  it.each(['dimension', 'fact'] as const)('%s 新建默认 NUMBER 主键明确初始化总精度和小数位数', async (kind) => {
    host = document.createElement('div');
    document.body.append(host);
    app = createApp(LogicEditor, { kind });
    app.mount(host);
    for (let index = 0; index < 6; index++) {
      await Promise.resolve();
      await nextTick();
    }
    const rows = JSON.parse(host.querySelector('[data-test-fields]')!.textContent!);
    expect(rows).toHaveLength(1);
    expect(rows[0]).toMatchObject({ dataType: 'NUMBER', dataPrecision: 19, dataScale: 0, pkFlag: true });
    rows[0].fieldName = 'station_id';
    rows[0].cnName = '测站ID';
    expect(validateLogicFields(rows)).toBe('');
    expect(logicFieldPayload(rows)[0]).toMatchObject({ dataPrecision: 19, dataScale: 0, nullableFlag: false });
  });
});

async function flushEditor() {
  for (let index = 0; index < 6; index++) {
    await Promise.resolve();
    await nextTick();
  }
}

async function mountEditor(kind: 'application' | 'dimension' | 'fact', modelId?: string) {
  host = document.createElement('div');
  document.body.append(host);
  app = createApp(LogicEditor, { kind, modelId });
  app.mount(host);
  await flushEditor();
}

function click(text: string) {
  const button = [...host.querySelectorAll('button')].find((item) => item.textContent?.trim() === text);
  expect(button).toBeDefined();
  button!.click();
}

function currentFields() {
  return JSON.parse(host.querySelector('[data-test-fields]')!.textContent!) as { fieldName?: string; pkFlag?: boolean }[];
}

describe('维度逻辑表发布配置', () => {
  it('通过正常编辑步骤填写旧草稿的业务键与历史策略并保存', async () => {
    vi.mocked(api.getTableModel).mockResolvedValueOnce({
      id: '131', revision: 2, layoutRevision: 0, status: 'DRAFT',
      bizCategoryId: '7', tableType: 'DIMENSION', dataDomainId: '41',
      subjectDomainId: '134', layerId: '4', entityId: '77', contactUserId: '1',
      code: 'orders', name: '订单维度',
    });
    vi.mocked(api.getTableModelDesign).mockResolvedValueOnce({
      modelId: '131', revision: 2, status: 'DRAFT', typeConfig: null,
      fields: [{ fieldName: 'order_id', cnName: '订单号', dataType: 'BIGINT', pkFlag: true }],
    });
    vi.mocked(api.getTableModelPage).mockResolvedValueOnce({ list: [], total: 0 });
    await mountEditor('dimension', '131');
    click('下一步');
    await flushEditor();
    for (const [placeholder, value] of [
      ['来源业务唯一标识，复合键按顺序选择', 'order_id'],
      ['固定值 / 覆盖最新值 / 保留历史版本', 'OVERWRITE'],
    ] as const) {
      const input = host.querySelector<HTMLInputElement>(`input[placeholder="${placeholder}"]`)!;
      expect(input).toBeTruthy();
      input.value = value;
      input.dispatchEvent(new Event('change'));
    }
    await flushEditor();
    click('保存并返回');
    await flushEditor();
    expect(api.saveTableModelDraft).toHaveBeenCalledWith(expect.objectContaining({
      bizCategoryId: '7', modelId: '131', expectedRevision: 2,
      typeConfig: { dimension: { businessKeyFields: ['order_id'], historyStrategy: 'OVERWRITE' } },
    }));
  });
});

describe('逻辑表编辑器字段引入', () => {
  it('维度与事实表从逻辑表引入和 SQL 解析打开对应弹窗，引入字段追加且跳过重名', async () => {
    dialogs.importOpen.mockReset();
    dialogs.sqlOpen.mockReset();
    await mountEditor('fact');
    click('从逻辑表引入');
    expect(dialogs.importOpen).toHaveBeenCalledWith('logic');
    click('SQL解析');
    expect(dialogs.sqlOpen).toHaveBeenCalledOnce();
    expect(host.textContent).not.toContain('从派生指标引用');

    dialogs.emitImport!([{ fieldName: 'amount' }, { fieldName: 'AMOUNT' }]);
    await nextTick();
    expect(currentFields().map((row) => row.fieldName)).toEqual([undefined, 'amount']);

    dialogs.emitSql!([{ fieldName: 'region' }], true);
    await nextTick();
    const replaced = currentFields();
    expect(replaced).toHaveLength(2);
    expect(replaced[0]?.pkFlag).toBe(true);
    expect(replaced[1]?.fieldName).toBe('region');
  });

  it('应用表提供从派生指标引用和从代码表引入', async () => {
    dialogs.importOpen.mockReset();
    await mountEditor('application');
    click('从派生指标引用');
    expect(dialogs.importOpen).toHaveBeenLastCalledWith('indicator');
    click('从代码表引入');
    expect(dialogs.importOpen).toHaveBeenLastCalledWith('codeTable');
    expect(host.textContent).not.toContain('从逻辑表引入');
  });
});
