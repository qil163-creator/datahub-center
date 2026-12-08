import { describe, expect, it } from 'vitest';

import { cronSummary } from './cron-summary';

describe('常见 Quartz 周期中文说明', () => {
  it.each([
    ['* * * * * ?', '每秒执行'],
    ['0/1 * * ? * *', '每秒执行'],
    ['*/15 * * * * ?', '每 15 秒执行'],
    ['0/7 * * * * ?', '每分钟从第 0 秒起，每 7 秒执行'],
    ['0/2 5 * * * ?', '每小时的第 5 分钟内，每 2 秒执行'],
    ['* 0 * * * ?', '每小时的第 0 分钟内，每秒执行'],
    ['0 * * * * ?', '每分钟执行'],
    ['0 0/15 * * * ?', '每 15 分钟执行'],
    ['0 */7 * * * ?', '每小时从第 0 分钟起，每 7 分钟执行'],
    ['0 0 * * * ?', '每小时执行'],
    ['0 5 2 * * ?', '每天 02:05 执行'],
    ['0 59 23 * * ? *', '每天 23:59 执行'],
  ])('%s', (expression, expected) => {
    expect(cronSummary(expression)).toBe(expected);
  });

  it.each([
    '0 * * 1 * ?',
    '0 1 2 * 6 ?',
    '0 * * ? * 2-6',
    '0 * * L * ?',
    '0/5 15 * * * ? 2027',
    '0 0 8 * * ? * extra',
    '10/5 * * * * ?',
    '0 */60 * * * ?',
    '*/0 * * * * ?',
    '0 60 25 * * ?',
    '0 12 * * *',
  ])('保留原表达式 %s', (expression) => {
    expect(cronSummary(expression)).toBe(expression);
  });

  it.each([undefined, null, '', '  '])('空周期 %s', (expression) => {
    expect(cronSummary(expression)).toBe('未配置调度周期');
  });
});
