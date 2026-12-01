import type { FoundationSystemSourceApi } from '#/api/dataforge/systemsource';

import { handleTree } from '@vben/utils';

type Id = FoundationSystemSourceApi.Id;

export interface DepartmentOption {
  id?: Id;
  name: string;
  parentId?: Id;
}

interface OwnerOption {
  deptId?: Id;
  id?: Id;
  mobile?: string;
  nickname: string;
}

export function toSourceId(value?: Id): string | undefined {
  return value === undefined || value === null || value === ''
    ? undefined
    : String(value);
}

export function getSourceDeptName(depts: DepartmentOption[], deptId?: Id) {
  const id = toSourceId(deptId);
  if (!id) return undefined;
  return (
    depts.find((dept) => toSourceId(dept.id) === id)?.name ??
    `部门 #${id}（不可选）`
  );
}

export function buildSourceDeptTree(
  depts: DepartmentOption[],
  currentDeptId?: Id,
) {
  const options: {
    disabled?: boolean;
    id: string;
    name: string;
    parentId?: string;
  }[] = depts.flatMap(({ id, name, parentId }) => {
    const value = toSourceId(id);
    return value ? [{ id: value, name, parentId: toSourceId(parentId) }] : [];
  });
  const currentId = toSourceId(currentDeptId);
  if (currentId && !options.some((dept) => dept.id === currentId)) {
    options.push({
      id: currentId,
      name: getSourceDeptName([], currentId)!,
      disabled: true,
    });
  }
  return handleTree(options);
}

export function getSourceOwnerInfo(users: OwnerOption[], ownerUserId?: Id) {
  const id = toSourceId(ownerUserId);
  const user = id
    ? users.find((item) => toSourceId(item.id) === id)
    : undefined;
  return {
    ownerMobile: user?.mobile,
    ownerUserName: user?.nickname ?? (id ? `用户 #${id}（不可选）` : undefined),
  };
}

export function getSourceOwnerOptions(
  users: OwnerOption[],
  deptId?: Id,
  source?: Pick<
    FoundationSystemSourceApi.SystemSource,
    'deptId' | 'ownerUserId'
  >,
) {
  const id = toSourceId(deptId);
  if (!id) return [];

  const options: { disabled?: boolean; label: string; value: string }[] =
    users.flatMap((user) => {
      const value = toSourceId(user.id);
      return value && toSourceId(user.deptId) === id
        ? [{ label: user.nickname, value }]
        : [];
    });
  const currentOwnerId = toSourceId(source?.ownerUserId);
  if (
    currentOwnerId &&
    toSourceId(source?.deptId) === id &&
    !options.some((option) => option.value === currentOwnerId)
  ) {
    options.push({
      disabled: true,
      label: getSourceOwnerInfo(users, currentOwnerId).ownerUserName!,
      value: currentOwnerId,
    });
  }
  return options;
}
