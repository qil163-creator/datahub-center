import { requestClient } from '#/api/request';

/** 获取当前工作项需要由提交人选人的审批节点。 */
export function getFillApprovalNodes(workItemId: number | string, emptyReport = false) {
  return requestClient.get<Array<{ id: string; name: string }>>(
    `/dataforge/fill-work-item/${workItemId}/approval-nodes`,
    { params: { emptyReport } },
  );
}
