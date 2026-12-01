import type { App } from 'vue';

import { createApp } from 'vue';

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import Form from './form.vue';

interface ModalEvents {
  onConfirm: () => Promise<void>;
  onOpenChange: (open: boolean) => Promise<void>;
}

interface SchemaUpdate {
  componentProps: Record<string, unknown>;
  fieldName: string;
}

const harness = vi.hoisted(() => ({
  events: undefined as ModalEvents | undefined,
  modal: { close: vi.fn(), getData: vi.fn(), lock: vi.fn(), unlock: vi.fn() },
  form: {
    getValues: vi.fn(),
    reset: vi.fn(),
    setValues: vi.fn(),
    updateSchema: vi.fn<(updates: SchemaUpdate[]) => Promise<void>>(),
    validate: vi.fn(),
  },
  odsTarget: vi.fn(), databases: vi.fn(), detail: vi.fn(), columns: vi.fn(),
  create: vi.fn(), update: vi.fn(),
}));

vi.mock('@vben/common-ui', async (importOriginal) => ({
  ...await importOriginal<typeof import('@vben/common-ui')>(),
  useVbenModal: (events: ModalEvents) => {
    harness.events = events;
    return [() => null, harness.modal];
  },
}));
vi.mock('antdv-next', () => ({ message: { success: vi.fn() } }));
vi.mock('#/locales', () => ({ $t: (key: string) => key }));
vi.mock('#/views/dataforge/common/form-layout', () => ({
  DATAFORGE_FORM_MODAL_CLASS: '',
  useDataforgeForm: () => [() => null, harness.form],
}));
vi.mock('#/api/dataforge/database', () => ({ getDatabaseSimpleList: harness.databases }));
vi.mock('#/api/dataforge/filltable', () => ({
  createFillTable: harness.create,
  getFillOdsTarget: harness.odsTarget,
  getFillTable: harness.detail,
  getFillTableColumnList: harness.columns,
  updateFillTable: harness.update,
}));

let app: App;
const originalId = '9007199254740993';
const odsId = '9007199254740995';

function fieldProps(field: string) {
  return harness.form.updateSchema.mock.calls
    .flatMap(([updates]) => updates)
    .findLast((update) => update.fieldName === field)?.componentProps;
}

beforeEach(() => {
  vi.resetAllMocks();
  harness.odsTarget.mockResolvedValue({ id: odsId, name: '平台 ODS' });
  harness.columns.mockResolvedValue([]);
  harness.form.validate.mockResolvedValue({ valid: true });
  app = createApp(Form);
  app.mount(document.createElement('div'));
});

afterEach(() => app.unmount());

describe('填报表目标库与物理表名', () => {
  it('新建使用固定 ODS 源和前缀，创建请求提交后缀及无损库编号', async () => {
    await harness.events!.onOpenChange(true);
    expect(fieldProps('tableEngName')).toMatchObject({ maxlength: 59, prefix: 'ods_' });
    expect(fieldProps('databaseId')).toMatchObject({
      disabled: true, options: [{ label: '平台 ODS', value: odsId }],
    });
    expect(harness.form.setValues).toHaveBeenCalledWith({ databaseId: odsId });
    expect(harness.databases).not.toHaveBeenCalled();
    harness.form.getValues.mockResolvedValue({ databaseId: odsId, tableEngName: 'students' });
    await harness.events!.onConfirm();
    expect(harness.create).toHaveBeenCalledWith(expect.objectContaining({ databaseId: odsId, tableEngName: 'students' }));
  });

  it.each([
    { name: 'ods_students', locked: true },
    { name: 'students_info', locked: false },
  ])('编辑 $name 展示原库名称，保留原表名及编号', async ({ name, locked }) => {
    const detail = { databaseId: originalId, databaseName: '原数据库', id: 3, tableEngName: name };
    harness.modal.getData.mockReturnValue({ id: detail.id });
    harness.detail.mockResolvedValue(detail);
    harness.databases.mockResolvedValue([{ id: odsId, name: '平台 ODS' }]);

    await harness.events!.onOpenChange(true);
    expect(fieldProps('databaseId')).toMatchObject({
      disabled: locked, options: expect.arrayContaining([{ label: '原数据库', value: originalId }]),
    });
    expect(fieldProps('tableEngName')).toMatchObject({ prefix: '' });
    expect(harness.form.setValues).toHaveBeenCalledWith(expect.objectContaining(detail));
    expect(harness.odsTarget).not.toHaveBeenCalled();

    harness.form.getValues.mockResolvedValue(detail);
    await harness.events!.onConfirm();
    expect(harness.update).toHaveBeenCalledWith(expect.objectContaining(detail));
  });
});
