import type { FullSyncAppendColumn } from '#/api/dataforge/fullsync';

import { createApp, h, nextTick, ref } from 'vue';

import { expect, it, vi } from 'vitest';

import { validateAppendColumns } from './append-columns';
import AppendColumns from './append-columns.vue';

vi.mock('@vben/icons', () => ({ IconifyIcon: () => null }));

const column = (type: string, value: string): FullSyncAppendColumn => ({ name: 'batch_id', type, value });

it('校验字段数量、标识符和不区分大小写的重名', () => {
  expect(validateAppendColumns()).toBe('');
  const fields = Array.from({ length: 100 }, (_, index) => ({ ...column('STRING', ''), name: `c_${index}` }));
  expect(validateAppendColumns(fields)).toBe('');
  expect(validateAppendColumns([...fields, column('STRING', '')])).toContain('100');
  for (const name of ['', '1a', 'a-b', 'a'.repeat(64)]) {
    expect(validateAppendColumns([{ ...column('STRING', ''), name }])).toContain('名称');
  }
  expect(validateAppendColumns([column('STRING', ''), { ...column('BOOLEAN', 'true'), name: 'BATCH_ID' }])).toContain('重复');
});

it('固定默认值遵守 UTF-8 字节上限、有符号 32 位整数范围及布尔值格式', () => {
  const mixedQuotes = [column('STRING', `"O'Brien"`)];
  expect(validateAppendColumns(mixedQuotes, 'DORIS')).toContain('单引号和双引号');
  expect(validateAppendColumns([column('STRING', "O'Brien")], 'DORIS')).toBe('');
  expect(validateAppendColumns(mixedQuotes, 'STARROCKS')).toBe('');
  expect(validateAppendColumns(mixedQuotes, 'CLICKHOUSE')).toBe('');
  for (const [type, value] of [
    ['STRING', ''], ['STRING', "业'务"], ['STRING', '数'.repeat(85)],
    ['INTEGER', '-2147483648'], ['INTEGER', '2147483647'], ['INTEGER', '0'],
    ['BOOLEAN', 'true'], ['BOOLEAN', 'false'],
  ]) expect(validateAppendColumns([column(type!, value!)])).toBe('');
  for (const [type, value] of [
    ['STRING', '数'.repeat(86)], ['STRING', 'a\nb'], ['STRING', 'a\\b'], ['STRING', String.fromCharCode(127)],
    ['INTEGER', '01'], ['INTEGER', '1e3'], ['INTEGER', '2147483648'], ['INTEGER', '-2147483649'],
    ['BOOLEAN', 'TRUE'], ['BOOLEAN', '1'], ['SQL', 'NOW()'],
  ]) expect(validateAppendColumns([column(type!, value!)])).not.toBe('');
});

it('新增和删除只更新当前列，编辑时保持焦点，只读模式显示已保存的默认值', async () => {
  const host = document.body.appendChild(document.createElement('div'));
  const columns = ref<FullSyncAppendColumn[]>([column('INTEGER', '15')]);
  const readonly = ref(false);
  const app = createApp({
    setup: () => () => h(AppendColumns, {
      columns: columns.value, readonly: readonly.value,
      'onUpdate:columns': (value) => { columns.value = value; },
    }),
  });
  try {
    app.mount(host);
    host.querySelector<HTMLButtonElement>('.fsm-append-actions .ant-btn-default')!.click();
    await nextTick();
    expect(columns.value).toHaveLength(2);
    const name = host.querySelector<HTMLInputElement>('[aria-label="第 2 个追加字段的名称"]')!;
    name.focus();
    name.value = 'origin';
    name.dispatchEvent(new Event('input', { bubbles: true }));
    await nextTick();
    expect(document.activeElement).toBe(name);
    expect(columns.value[1]?.name).toBe('origin');
    host.querySelector<HTMLButtonElement>('[aria-label="删除第 2 个追加字段"]')!.click();
    await nextTick();
    expect(columns.value).toEqual([column('INTEGER', '15')]);
    readonly.value = true;
    await nextTick();
    expect(host.querySelector('input,button')).toBeNull();
    expect(host.textContent).toContain('15');
  } finally {
    app.unmount();
    host.remove();
  }
});

it('空字段区不占表格空间，收起后保留配置并在新增时恢复编辑', async () => {
  const host = document.body.appendChild(document.createElement('div'));
  const columns = ref<FullSyncAppendColumn[]>([]);
  const app = createApp(() => h(AppendColumns, {
    columns: columns.value,
    'onUpdate:columns': (value) => { columns.value = value; },
  }));
  try {
    app.mount(host);
    expect(host.querySelector('table')).toBeNull();
    const add = host.querySelector<HTMLButtonElement>('.fsm-append-actions button')!;
    add.click();
    await nextTick();
    const toggle = host.querySelector<HTMLButtonElement>('[aria-expanded]')!;
    expect(toggle.getAttribute('aria-expanded')).toBe('true');
    toggle.click();
    await nextTick();
    expect(toggle.getAttribute('aria-expanded')).toBe('false');
    expect(columns.value).toHaveLength(1);
    add.click();
    await nextTick();
    expect(toggle.getAttribute('aria-expanded')).toBe('true');
    expect(columns.value).toHaveLength(2);
    expect(document.activeElement?.getAttribute('aria-label')).toBe('第 2 个追加字段的名称');
    columns.value = [];
    await nextTick();
    expect(host.querySelector('table')).toBeNull();
  } finally {
    app.unmount();
    host.remove();
  }
});

it('按目标产品校验字段描述、字符串字节长度和精确小数', () => {
  const smallString = { ...column('STRING', '中文'), length: 6, description: '来源标签' };
  expect(validateAppendColumns([smallString], 'DORIS')).toBe('');
  expect(validateAppendColumns([{ ...smallString, length: 5 }], 'STARROCKS')).toContain('5 个 UTF-8 字节');
  expect(validateAppendColumns([smallString], 'CLICKHOUSE')).toContain('长度');
  expect(validateAppendColumns([{ ...smallString, description: 'a\nb' }], 'DORIS')).toContain('描述');
  const decimal = { ...column('DECIMAL', '0.12'), length: 2, scale: 2 };
  expect(validateAppendColumns([decimal], 'CLICKHOUSE')).toBe('');
  for (const value of ['1.12', '0.123', '1e-2', '0.11+1']) {
    expect(validateAppendColumns([{ ...decimal, value }])).toContain('DECIMAL(2,2)');
  }
});
