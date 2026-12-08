import type { FullSyncAppendColumn } from '#/api/dataforge/fullsync';

export const appendColumnTypes = [
  { label: 'STRING', value: 'STRING' },
  { label: 'INTEGER', value: 'INTEGER' },
  { label: 'BOOLEAN', value: 'BOOLEAN' },
];

export function validateAppendColumns(columns: readonly FullSyncAppendColumn[] = [], product?: string): string {
  if (columns.length > 100) return '最多可追加 100 个字段';
  const names = new Set<string>();
  for (const [index, column] of columns.entries()) {
    const label = `第 ${index + 1} 个追加字段`;
    if (!/^[A-Za-z_][A-Za-z0-9_]{0,62}$/.test(column.name ?? '')) {
      return `${label}名称须以英文字母或下划线开头，可含字母、数字和下划线，最多 63 个字符`;
    }
    const name = column.name.toLowerCase();
    if (names.has(name)) return `追加字段 ${column.name} 名称重复`;
    names.add(name);
    const { type, value } = column;
    if (typeof value !== 'string') return `请填写追加字段 ${column.name} 的默认值`;
    switch (type) {
      case 'STRING': {
        if (new TextEncoder().encode(value).length > 255) return `追加字段 ${column.name} 的默认值不能超过 255 个 UTF-8 字节`;
        if (product === 'DORIS' && value.includes("'") && value.includes('"')) {
          return `Doris 追加字段 ${column.name} 的默认值不能同时包含英文单引号和双引号`;
        }
        if ([...value].some((character) => character === '\\' || character.charCodeAt(0) < 32 || character.charCodeAt(0) === 127)) {
          return `追加字段 ${column.name} 的默认值不能包含反斜杠或控制字符`;
        }
        break;
      }
      case 'INTEGER': {
        if (!/^(?:0|-?[1-9]\d*)$/.test(value) || Number(value) < -2_147_483_648 || Number(value) > 2_147_483_647) {
          return `追加字段 ${column.name} 的默认值须为 -2147483648 到 2147483647 的十进制整数`;
        }
        break;
      }
      case 'BOOLEAN': {
        if (value !== 'true' && value !== 'false') return `追加字段 ${column.name} 的默认值须为 true 或 false`;
        break;
      }
      default: {
        return `请选择追加字段 ${column.name} 的数据类型`;
      }
    }
  }
  return '';
}
