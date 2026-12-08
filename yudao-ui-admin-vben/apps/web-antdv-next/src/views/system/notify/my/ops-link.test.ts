import type { SystemNotifyMessageApi } from '#/api/system/notify/message';

import { describe, expect, it } from 'vitest';

import { notificationOpsPath } from './ops-link';

function message(path: string, templateCode = 'dataforge_run_event') {
  const row: Partial<SystemNotifyMessageApi.NotifyMessage> = { templateCode, templateParams: { opsPath: path } };
  return row as SystemNotifyMessageApi.NotifyMessage;
}

describe('运行告警链接', () => {
  it('保留 Long 编号并支持整库同步历史实例', () => {
    const instance = '/develop/operations/instance/DEVELOPMENT/PLATFORM/9007199254740993';
    const fullSync = '/develop/integrate/full-sync/detail/55?tab=instances&instanceId=6';
    expect(notificationOpsPath(message(instance))).toBe(instance);
    expect(notificationOpsPath(message(fullSync))).toBe(fullSync);
  });

  it('忽略通用模板与非预期路径', () => {
    expect(notificationOpsPath(message('//outside.example'))).toBeUndefined();
    expect(notificationOpsPath(message('/develop/operations/instance/ETL/PLATFORM/51?scope=task', 'custom'))).toBeUndefined();
    expect(notificationOpsPath(message('/develop/operations/instance/ETL/PLATFORM/51?scope=task&redirect=outside'))).toBeUndefined();
  });
});
