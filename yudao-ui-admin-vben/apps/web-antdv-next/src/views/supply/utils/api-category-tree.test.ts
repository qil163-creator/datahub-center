import { describe, expect, it } from 'vitest';

import { buildApiCategoryTree, filterApiCategoryTree } from './api-category-tree';

const root = { id: '9007199254740993', name: '接口类目', parentId: 0 };
const branch = { id: 12, name: '数据查询', parentId: root.id };
const first = { id: '9007199254740995', name: 'Water API', parentId: '12' };
const second = { id: 14, name: 'Energy API', parentId: 12 };

describe('数据服务类目搜索', () => {
  it('用完整祖先路径显示匹配叶子并排除不匹配的同级节点', () => {
    const tree = buildApiCategoryTree([root, branch, first, second]);
    const matched = filterApiCategoryTree(tree, ' water ');
    expect(matched).toHaveLength(1);
    expect(matched[0]?.id).toBe(root.id);
    expect(matched[0]?.children).toHaveLength(1);
    expect(matched[0]?.children?.[0]?.children?.map((child) => child.id)).toEqual([first.id]);
    expect(filterApiCategoryTree(tree, 'energy')[0]?.children?.[0]?.children?.map((child) => child.id)).toEqual([second.id]);
  });

  it('只匹配父级时收起无关分支，清空关键词可恢复原树且不改写源数据', () => {
    const flat = [root, branch, first, second];
    const tree = buildApiCategoryTree(flat);
    expect(filterApiCategoryTree(tree, '接口类目')[0]?.children).toEqual([]);
    expect(filterApiCategoryTree(tree, '不存在')).toEqual([]);
    expect(filterApiCategoryTree(tree, '')[0]?.children?.[0]?.children).toHaveLength(2);
    expect(root).not.toHaveProperty('children');
    expect(branch).not.toHaveProperty('children');
  });
});
