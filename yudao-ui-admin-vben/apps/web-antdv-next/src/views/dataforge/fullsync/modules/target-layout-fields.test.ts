import type { App } from 'vue';

import { createApp, h, nextTick, reactive } from 'vue';

import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import TargetLayoutFields from './target-layout-fields.vue';

let app: App;
let host: HTMLDivElement;

beforeEach(() => {
  host = document.createElement('div');
  document.body.append(host);
});

afterEach(() => {
  app.unmount();
  host.remove();
});

function mount(kind: 'bucket' | 'partition', columns: string[]) {
  const fields = reactive({
    bucketColumn: undefined as string | undefined,
    bucketCount: undefined as number | undefined,
    columns,
    partitionColumn: undefined as string | undefined,
  });
  app = createApp({
    setup: () => () => h(TargetLayoutFields, {
      ...fields,
      kind,
      product: 'DORIS',
      'onUpdate:bucketColumn': (value) => { fields.bucketColumn = value; },
      'onUpdate:bucketCount': (value) => { fields.bucketCount = value; },
      'onUpdate:partitionColumn': (value) => { fields.partitionColumn = value; },
    }),
  });
  app.mount(host);
  return fields;
}

async function chooseColumn(name: string) {
  const input = host.querySelector<HTMLInputElement>('[role="combobox"]')!;
  input.focus();
  input.dispatchEvent(new KeyboardEvent('keydown', { bubbles: true, key: 'ArrowDown', keyCode: 40 }));
  const option = await vi.waitFor(() => {
    const items = document.querySelectorAll<HTMLElement>('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option');
    const item = [...items].find((element) => element.textContent?.trim() === name);
    expect(item).toBeDefined();
    return item!;
  });
  option.click();
  await nextTick();
}

async function clearColumn() {
  host.querySelector<HTMLElement>('.ant-select-clear')!.click();
  await nextTick();
}

it('按月分区只展示传入的来源字段，字段可更换或清除', async () => {
  const fields = mount('partition', ['CreatedAt']);
  expect(host.textContent).toContain('按月分区字段');
  expect(host.textContent).not.toContain('分桶数量');
  await chooseColumn('CreatedAt');
  expect(fields.partitionColumn).toBe('CreatedAt');
  await clearColumn();
  expect(fields.partitionColumn).toBeUndefined();
  fields.columns = ['日期'];
  await nextTick();
  await chooseColumn('日期');
  expect(document.querySelector('.ant-select-dropdown')?.textContent).not.toContain('CreatedAt');
  expect(fields.partitionColumn).toBe('日期');
});

it('选择分桶字段默认 8 桶，换列保留桶数，清空字段恢复随机分桶', async () => {
  const fields = mount('bucket', ['id', 'uid']);
  expect(host.textContent).toContain('随机分桶');
  expect(host.querySelector('[role="spinbutton"]')).toBeNull();
  await chooseColumn('id');
  expect(fields.bucketCount).toBe(8);
  const number = host.querySelector<HTMLInputElement>('[role="spinbutton"]')!;
  number.value = '16';
  number.dispatchEvent(new Event('input', { bubbles: true }));
  await vi.waitFor(() => expect(fields.bucketCount).toBe(16));
  await chooseColumn('uid');
  expect(fields.bucketColumn).toBe('uid');
  expect(fields.bucketCount).toBe(16);
  number.focus();
  number.value = '';
  number.dispatchEvent(new Event('input', { bubbles: true }));
  await nextTick();
  number.blur();
  await vi.waitFor(() => expect(fields.bucketCount).toBe(8));
  await clearColumn();
  expect(fields.bucketColumn).toBeUndefined();
  expect(fields.bucketCount).toBeUndefined();
  expect(host.querySelector('[role="spinbutton"]')).toBeNull();
});
