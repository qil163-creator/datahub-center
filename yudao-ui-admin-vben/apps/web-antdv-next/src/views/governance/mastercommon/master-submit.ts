import type { GovernanceMasterManageApi } from '#/api/governance/mastermanage';

const requests = new Map<string, string>();

/** 同一标签页刷新后仍可用同一请求号核对上一次提交。 */
export async function masterSubmitCommand(
  owner: string,
  data: Omit<GovernanceMasterManageApi.SubmitReq, 'requestId'>,
) {
  const request = await requestFor(JSON.stringify([owner, data]));
  return {
    data: { ...data, requestId: request.requestId },
    complete: request.complete,
  };
}

export async function masterImportCommand(owner: string, modelId: string, file: File) {
  const hash = await sha256(await file.arrayBuffer());
  return requestFor(JSON.stringify([owner, 'import', modelId, hash]));
}

async function sha256(bytes: ArrayBuffer) {
  const hash = await crypto.subtle.digest('SHA-256', bytes);
  return Array.from(new Uint8Array(hash), (b) => b.toString(16).padStart(2, '0')).join('');
}

async function requestFor(identity: string) {
  // 标签页仅保存摘要和请求号，业务字段及登录信息不落入浏览器存储。
  const key = 'governance:master:request:' + await sha256(new TextEncoder().encode(identity).buffer);
  let requestId = requests.get(key);
  try {
    requestId ??= sessionStorage.getItem(key) ?? undefined;
  } catch {
    // 浏览器限制存储时仍可在当前页面内重试。
  }
  requestId ??= crypto.randomUUID();
  requests.set(key, requestId);
  try {
    sessionStorage.setItem(key, requestId);
  } catch {
    // 存储空间不足时沿用内存中的请求号。
  }
  return {
    requestId,
    complete() {
      if (requests.get(key) === requestId) requests.delete(key);
      try {
        if (sessionStorage.getItem(key) === requestId) sessionStorage.removeItem(key);
      } catch {
        // 存储受限时只需释放内存记录。
      }
    },
  };
}
