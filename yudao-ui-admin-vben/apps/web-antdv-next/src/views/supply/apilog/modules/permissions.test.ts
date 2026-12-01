import type { App, PropType } from 'vue';

import type { WriteOperation } from '#/api/supply/operation';

import { createApp, defineComponent, h, nextTick, reactive } from 'vue';

import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import {
  getWriteOperations,
  resolveWriteOperation,
} from '#/api/supply/operation';

import WriteOperationPage from './write-operation.vue';

const query = 'supply:data-api:operation-query';
const resolve = 'supply:data-api:operation-resolve';
const access = reactive({
  accessCodes: [query],
  accessToken: 'test',
  refreshToken: '',
});

vi.mock('@vben/access', () => ({
  useAccess: () => ({
    hasAccessByCodes: (codes: string[]) =>
      codes.some((code) => access.accessCodes.includes(code)),
  }),
}));
vi.mock('@vben/stores', () => ({ useAccessStore: () => access }));
vi.mock('@vben/icons', () => ({ IconifyIcon: () => null }));
vi.mock('#/api/supply/operation', () => ({
  getWriteOperations: vi.fn(),
  resolveWriteOperation: vi.fn(),
}));
vi.mock('#/components/table-viewport/index.vue', () => ({
  default: defineComponent({
    props: {
      dataSource: { type: Array as PropType<WriteOperation[]>, required: true },
    },
    setup:
      (props, { slots }) =>
      () =>
        h(
          'div',
          props.dataSource.flatMap(
            (record) =>
              slots.bodyCell?.({ column: { key: 'action' }, record }) ?? [],
          ),
        ),
  }),
}));

const row: WriteOperation = {
  id: '9007199254740993',
  apiId: 32,
  appId: 27,
  releaseId: 33,
  operationKey: 'test-key',
  state: 'UNKNOWN',
};
let app: App;
let host: HTMLDivElement;

function button(label: string) {
  return [...document.querySelectorAll('button')].find(
    (item) =>
      item.textContent?.replaceAll(/\s/g, '') === label.replaceAll(/\s/g, ''),
  );
}

beforeEach(() => {
  vi.resetAllMocks();
  access.accessCodes = [query];
  vi.mocked(getWriteOperations).mockResolvedValue([row]);
  vi.mocked(resolveWriteOperation).mockResolvedValue(row);
  host = document.createElement('div');
  document.body.append(host);
  app = createApp(WriteOperationPage);
  app.mount(host);
});
afterEach(() => {
  app.unmount();
  host.remove();
});

it('只读核查人员可看未知操作详情，不能登记结论', async () => {
  await vi.waitFor(() => expect(button('详情')).toBeDefined());
  button('详情')!.click();
  await vi.waitFor(() =>
    expect(document.body.textContent).toContain('等待有核查权限的人员登记结论'),
  );
  expect(document.querySelector('textarea')).toBeNull();
  expect(button('记录核查结论')).toBeUndefined();
  expect(resolveWriteOperation).not.toHaveBeenCalled();
});

it('打开核查表单后撤权会阻止迟到的确认，恢复核查权后可正常提交', async () => {
  access.accessCodes = [query, resolve];
  await vi.waitFor(() => expect(button('详情 / 核查')).toBeDefined());
  button('详情 / 核查')!.click();
  await vi.waitFor(() =>
    expect(document.querySelectorAll('textarea')).toHaveLength(2),
  );
  for (const [i, field] of [
    ...document.querySelectorAll('textarea'),
  ].entries()) {
    field.value = i === 0 ? '核对状态' : '核查工单';
    field.dispatchEvent(new Event('input', { bubbles: true }));
  }
  await nextTick();
  const confirm = button('记录核查结论')!;
  access.accessCodes = [query];
  confirm.click();
  await nextTick();
  expect(resolveWriteOperation).not.toHaveBeenCalled();
  expect(button('记录核查结论')).toBeUndefined();

  access.accessCodes = [query, resolve];
  await nextTick();
  button('记录核查结论')!.click();
  expect(resolveWriteOperation).toHaveBeenCalledExactlyOnceWith({
    id: row.id,
    decision: 'CONFIRMED_SUCCEEDED',
    reason: '核对状态',
    evidence: '核查工单',
  });
});
