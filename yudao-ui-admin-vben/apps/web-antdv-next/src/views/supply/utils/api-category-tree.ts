import type { SupplyApiCategoryApi } from '#/api/supply/apicategory';

import {
  filterTree,
  getTreeValuesWithAncestors,
  handleTree,
  traverseTreeValues,
} from '@vben/utils';

type Category = SupplyApiCategoryApi.ApiCategory;

export function buildApiCategoryTree(categories: Category[]): Category[] {
  return handleTree(
    categories
      .filter((category) => category.id != null)
      .map((category) => ({ ...category, children: undefined })),
  );
}

export function filterApiCategoryTree(
  tree: Category[],
  search: string,
): Category[] {
  const keyword = search.trim().toLowerCase();
  if (!keyword) return tree;

  const categoryId = (node: Category) => String(node.id);
  const matches = traverseTreeValues(tree, (node) =>
    node.name?.toLowerCase().includes(keyword) ? categoryId(node) : '',
  );
  const retained = new Set(getTreeValuesWithAncestors(tree, matches, categoryId));
  return filterTree(tree, (node) => retained.has(categoryId(node)));
}
