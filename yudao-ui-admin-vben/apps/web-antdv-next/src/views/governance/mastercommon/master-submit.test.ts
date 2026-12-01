import { expect, it, vi } from 'vitest';

import { masterImportCommand, masterSubmitCommand } from './master-submit';

it('超时后的相同变更复用请求号，成功后新的变更生成新请求号', async () => {
  const data = {
    modelId: '9007199254740995',
    operation: 'CREATE' as const,
    rows: [{ id: '9007199254740997', amount: '123456789012345678.123456' }],
  };
  const original = await masterSubmitCommand('tenant-a', data);
  const retry = await masterSubmitCommand('tenant-a', { ...data });
  expect(retry.data.requestId).toBe(original.data.requestId);
  expect(retry.data.rows[0]).toEqual(data.rows[0]);
  original.complete();
  const next = await masterSubmitCommand('tenant-a', data);
  expect(next.data.requestId).not.toBe(original.data.requestId);
  next.complete();
});

it('租户、用户和变更内容隔离请求号', async () => {
  const data = {
    modelId: '1',
    operation: 'UPDATE' as const,
    rows: [{ id: '2', name: '甲' }],
  };
  const original = await masterSubmitCommand('tenant-a/user-a', data);
  const tenant = await masterSubmitCommand('tenant-b/user-a', data);
  const user = await masterSubmitCommand('tenant-a/user-b', data);
  const changed = await masterSubmitCommand('tenant-a/user-a', {
    ...data,
    rows: [{ id: '2', name: '乙' }],
  });
  expect(
    new Set(
      [original, tenant, user, changed].map(
        (command) => command.data.requestId,
      ),
    ).size,
  ).toBe(4);
  for (const command of [original, tenant, user, changed]) command.complete();
});


it('批量导入重试按文件内容、会话和模型复用请求号', async () => {
  const file = new File(['第一批'], 'A.xlsx');
  const original = await masterImportCommand('owner', '100', file);
  const renamed = await masterImportCommand('owner', '100', new File(['第一批'], 'B.xlsx'));
  expect(renamed.requestId).toBe(original.requestId);
  for (const command of [
    await masterImportCommand('owner', '100', new File(['第二批'], 'A.xlsx')),
    await masterImportCommand('owner', '101', file),
    await masterImportCommand('other', '100', file),
  ]) {
    expect(command.requestId).not.toBe(original.requestId);
    command.complete();
  }
  original.complete();
  const next = await masterImportCommand('owner', '100', file);
  expect(next.requestId).not.toBe(original.requestId);
  next.complete();
});

it('刷新后沿用未确认的请求号，迟到的回执不会删除下一次提交', async () => {
  const data = { modelId: '17', operation: 'CREATE' as const, rows: [{ name: '四店' }] };
  const first = await masterSubmitCommand('test-session', data);
  vi.resetModules();
  const { masterSubmitCommand: afterReload } = await import('./master-submit');
  const retry = await afterReload('test-session', data);
  expect(retry.data.requestId).toBe(first.data.requestId);
  retry.complete();
  const next = await afterReload('test-session', data);
  first.complete();
  expect(next.data.requestId).not.toBe(first.data.requestId);
  expect((await afterReload('test-session', data)).data.requestId).toBe(next.data.requestId);
  next.complete();
});
