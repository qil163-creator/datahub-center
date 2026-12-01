import { describe, expect, it } from 'vitest';

import {
  buildSourceDeptTree,
  getSourceDeptName,
  getSourceOwnerInfo,
  getSourceOwnerOptions,
} from './lookups';

const deptId = '9007199254740993';
const ownerUserId = '9007199254740995';

describe('来源系统部门和负责人', () => {
  it('用无损字符串连接部门树并匹配负责人', () => {
    const departments = [
      { id: 100, name: '水务', parentId: 0 },
      { id: deptId, name: '水文中心', parentId: '100' },
    ];
    const users = [
      { deptId, id: ownerUserId, nickname: '水文联系人', mobile: '12345' },
      { deptId: 100, id: 27, nickname: '水务联系人' },
    ];

    expect(buildSourceDeptTree(departments)).toMatchObject([
      { id: '100', children: [{ id: deptId }] },
    ]);
    expect(getSourceDeptName(departments, '100')).toBe('水务');
    expect(getSourceOwnerOptions(users, deptId)).toEqual([
      { label: '水文联系人', value: ownerUserId },
    ]);
    expect(getSourceOwnerOptions(users, '100')).toEqual([
      { label: '水务联系人', value: '27' },
    ]);
    expect(getSourceOwnerInfo(users, ownerUserId)).toEqual({
      ownerMobile: '12345',
      ownerUserName: '水文联系人',
    });
  });

  it('只在原有记录中保留精简列表缺失的历史编号', () => {
    const departments = [{ id: 100, name: '水务' }];
    const source = { deptId, ownerUserId };

    expect(buildSourceDeptTree(departments)).toMatchObject([{ id: '100' }]);
    expect(buildSourceDeptTree(departments, deptId)).toMatchObject([
      { id: '100' },
      { disabled: true, id: deptId, name: `部门 #${deptId}（不可选）` },
    ]);
    expect(getSourceOwnerOptions([], deptId)).toEqual([]);
    expect(getSourceOwnerOptions([], deptId, source)).toEqual([
      {
        disabled: true,
        label: `用户 #${ownerUserId}（不可选）`,
        value: ownerUserId,
      },
    ]);
    expect(getSourceOwnerOptions([], '100', source)).toEqual([]);
  });
});
