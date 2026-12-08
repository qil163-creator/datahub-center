import type { FullSyncAppendColumn } from '#/api/dataforge/fullsync';

export const appendColumnTypes = [
  { label: 'STRING', value: 'STRING' },
  { label: 'INTEGER', value: 'INTEGER' },
  { label: 'DECIMAL', value: 'DECIMAL' },
  { label: 'BOOLEAN', value: 'BOOLEAN' },
];

export function validateCreateComment(value: string): string {
  if (new TextEncoder().encode(value).length > 1000) return '不能超过 1000 个 UTF-8 字节';
  if ([...value].some((c) => c === '\\' || c.charCodeAt(0) < 32 || c.charCodeAt(0) === 127)) {
    return '不能包含反斜杠或控制字符';
  }
  return '';
}

type AppendField = '名称' | '小数位' | '属性长度' | '描述' | '数据类型' | '默认值';
export function findAppendColumnIssue(columns: readonly FullSyncAppendColumn[] = [], product?: string) {
  const issue = (index: number, field: AppendField, message: string) => ({
    label: `第 ${index + 1} 个追加字段的${field}`, message,
  });
  if (columns.length > 100) return issue(100, '名称', '最多可追加 100 个字段');
  const names = new Set<string>();
  for (const [index, column] of columns.entries()) {
    const label = `第 ${index + 1} 个追加字段`;
    if (!/^[A-Za-z_][A-Za-z0-9_]{0,62}$/.test(column.name ?? '')) {
      return issue(index, '名称', `${label}名称须以英文字母或下划线开头，可含字母、数字和下划线，最多 63 个字符`);
    }
    const name = column.name.toLowerCase();
    if (names.has(name)) return issue(index, '名称', `追加字段 ${column.name} 名称重复`);
    names.add(name);
    const { type, value } = column;
    const descriptionError = validateCreateComment(column.description ?? '');
    if (descriptionError) return issue(index, '描述', `${label}的描述${descriptionError}`);
    if (typeof value !== 'string') return issue(index, '默认值', `请填写追加字段 ${column.name} 的默认值`);
    if (value.length > 2000) return issue(index, '默认值', `${label}的默认值不能超过 2000 个字符`);
    if (type !== 'DECIMAL' && (column.scale != null || (type !== 'STRING' && column.length != null))) {
      return issue(index, '数据类型', `${label}的数据类型不支持该长度或小数位`);
    }
    switch (type) {
      case 'STRING': {
        const limit = column.length ?? 255;
        if (!Number.isInteger(limit) || limit < 1 || limit > 65533 || (product === 'CLICKHOUSE' && column.length != null)) {
          return issue(index, '属性长度', `${label}的字符串长度无效`);
        }
        if (new TextEncoder().encode(value).length > limit) return issue(index, '默认值', `追加字段 ${column.name} 的默认值不能超过 ${limit} 个 UTF-8 字节`);
        if (product === 'DORIS' && value.includes("'") && value.includes('"')) {
          return issue(index, '默认值', `Doris 追加字段 ${column.name} 的默认值不能同时包含英文单引号和双引号`);
        }
        if ([...value].some((character) => character === '\\' || character.charCodeAt(0) < 32 || character.charCodeAt(0) === 127)) {
          return issue(index, '默认值', `追加字段 ${column.name} 的默认值不能包含反斜杠或控制字符`);
        }
        break;
      }
      case 'DECIMAL': {
        const precision = column.length ?? 18;
        const scale = column.scale ?? 2;
        if (!Number.isInteger(precision) || precision < 1 || precision > 38 ||
            !Number.isInteger(scale) || scale < 0 || scale > precision) return issue(index, !Number.isInteger(precision) || precision < 1 || precision > 38 ? '属性长度' : '小数位', `${label}的精度应为 1 至 38，小数位须在 0 与精度之间`);
        const parts = /^-?(0|[1-9]\d*)(?:\.(\d+))?$/.exec(value);
        if (!parts || (parts[1] === '0' ? 0 : parts[1]!.length) > precision - scale ||
            (parts[2]?.length ?? 0) > scale) return issue(index, '默认值', `${label}的默认值超出 DECIMAL(${precision},${scale}) 的范围`);
        break;
      }
      case 'INTEGER': {
        if (!/^(?:0|-?[1-9]\d*)$/.test(value) || Number(value) < -2_147_483_648 || Number(value) > 2_147_483_647) {
          return issue(index, '默认值', `追加字段 ${column.name} 的默认值须为 -2147483648 到 2147483647 的十进制整数`);
        }
        break;
      }
      case 'BOOLEAN': {
        if (value !== 'true' && value !== 'false') return issue(index, '默认值', `追加字段 ${column.name} 的默认值须为 true 或 false`);
        break;
      }
      default: {
        return issue(index, '数据类型', `请选择追加字段 ${column.name} 的数据类型`);
      }
    }
  }
  return undefined;
}
export function validateAppendColumns(columns?: readonly FullSyncAppendColumn[], product?: string): string {
  return findAppendColumnIssue(columns, product)?.message ?? '';
}
