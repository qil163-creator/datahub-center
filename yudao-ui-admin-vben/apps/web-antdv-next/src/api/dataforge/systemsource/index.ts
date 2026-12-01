import type { PageParam, PageResult } from '@vben/request';

import { requestClient } from '#/api/request';

/** 兼容旧版排序字段 */
function normalizeSystemSource(
  item: FoundationSystemSourceApi.SystemSource & { sort_order?: number },
): FoundationSystemSourceApi.SystemSource {
  return {
    ...item,
    sortOrder: item.sortOrder ?? item.sort_order,
  };
}

export namespace FoundationSystemSourceApi {
  export type Id = number | string;

  /** 来源系统信息 */
  export interface SystemSource {
    id: Id; // 主键
    name?: string; // 系统名称
    icon: string; // 系统图标
    url: string; // 系统地址
    type?: string; // 系统类型
    ownerUserId?: Id; // 负责人ID
    ownerUserName?: string; // 负责人名称
    ownerMobile?: string; // 负责人联系方式
    description: string; // 说明
    sortOrder?: number; // 排序
    deptId?: Id; // 所属部门编号
    deptName?: string; // 所属部门名称
    status?: number; // 状态：0停用 1启用
    remark: string; // 备注
    createTime?: number | string; // 创建时间
    updateTime?: number | string; // 更新时间
  }

  export type SaveReq = Omit<
    SystemSource,
    | 'createTime'
    | 'deptName'
    | 'id'
    | 'ownerMobile'
    | 'ownerUserName'
    | 'updateTime'
  > & { id?: Id };
}

/** 查询来源系统分页 */
export async function getSystemSourcePage(
  params: PageParam & { deptId?: FoundationSystemSourceApi.Id },
) {
  const result = await requestClient.get<
    PageResult<FoundationSystemSourceApi.SystemSource & { sort_order?: number }>
  >('/dataforge/system-source/page', { params });
  return {
    ...result,
    list: result.list.map((item) => normalizeSystemSource(item)),
  };
}

/** 查询来源系统详情 */
export async function getSystemSource(id: FoundationSystemSourceApi.Id) {
  const result = await requestClient.get<
    FoundationSystemSourceApi.SystemSource & { sort_order?: number }
  >(`/dataforge/system-source/get?id=${id}`);
  return normalizeSystemSource(result);
}

/** 新增来源系统 */
export function createSystemSource(data: FoundationSystemSourceApi.SaveReq) {
  return requestClient.post<FoundationSystemSourceApi.Id>(
    '/dataforge/system-source/create',
    data,
  );
}

/** 修改来源系统 */
export function updateSystemSource(data: FoundationSystemSourceApi.SaveReq) {
  return requestClient.put<boolean>('/dataforge/system-source/update', data);
}

/** 删除来源系统 */
export function deleteSystemSource(id: FoundationSystemSourceApi.Id) {
  return requestClient.delete(`/dataforge/system-source/delete?id=${id}`);
}

/** 批量删除来源系统 */
export function deleteSystemSourceList(ids: FoundationSystemSourceApi.Id[]) {
  return requestClient.delete(
    `/dataforge/system-source/delete-list?ids=${ids.join(',')}`,
  );
}

/** 导出来源系统 */
export function exportSystemSource(params: any) {
  return requestClient.download('/dataforge/system-source/export-excel', {
    params,
  });
}
