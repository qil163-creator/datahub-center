import type { SystemNotifyMessageApi } from '#/api/system/notify/message';

export function notificationOpsPath(row?: SystemNotifyMessageApi.NotifyMessage) {
  if (row?.templateCode !== 'dataforge_run_event' || typeof row.templateParams !== 'object' || !row.templateParams) {
    return undefined;
  }
  const path = row.templateParams.opsPath;
  if (typeof path !== 'string') return undefined;
  const platform = /^\/develop\/operations\/instance\/(?:DATA_ACCESS|DEVELOPMENT|ETL|FULL_SYNC|INTEGRATION|JOB)\/(?:MANAGED|PLATFORM)\/[1-9]\d{0,18}(?:\?scope=task)?$/;
  const fullSync = /^\/develop\/integrate\/full-sync\/detail\/[1-9]\d{0,18}\?tab=instances&instanceId=[1-9]\d{0,9}$/;
  return platform.test(path) || fullSync.test(path) ? path : undefined;
}
