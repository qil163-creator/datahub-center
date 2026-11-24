export interface LayerNavigationItem {
  id: number | string;
  /** 分层分类，字典 modeling_dw_layer_category 的键值 */
  category?: string;
  layerCode?: string;
  layerName?: string;
  /** 分层默认表类型 */
  defaultTableType?: string;
}

export interface LayerCategoryOption {
  label: string;
  value: string;
}

/** 导航节点：分类为合成的不可选分组，分层保留原始字段并统一为字符串 key */
export type LayerNavigationNode<T extends LayerNavigationItem> = Partial<
  Omit<T, 'id'>
> &
  Pick<LayerNavigationItem, 'category' | 'layerCode' | 'layerName'> & {
    id: string;
    parentId: string;
    selectable: boolean;
  };

/** 贴源层分类的字典键值；模型导航不展示贴源层 */
const SOURCE_CATEGORY = 'SOURCE';

/** 分类分组节点的 key，加前缀避免与分层编号冲突 */
export function layerCategoryKey(category: string) {
  return `category:${category}`;
}

/**
 * API 扁平分层按字典分类分组，树结构交给调用方 handleTree。
 * 分类顺序沿用字典顺序，字典里缺失的分类值排在最后并以原值显示；没有分类的分层直接挂在根上。
 */
export function groupLayersByCategory<T extends LayerNavigationItem>(
  items: readonly T[],
  categories: readonly LayerCategoryOption[] = [],
): LayerNavigationNode<T>[] {
  const order = new Map(
    categories.map((option, index) => [option.value, index]),
  );
  const labels = new Map(
    categories.map((option) => [option.value, option.label]),
  );
  const layers = items.map((item) => ({
    ...item,
    id: String(item.id),
    parentId: item.category ? layerCategoryKey(item.category) : '0',
    selectable: true,
  }));
  const used = [
    ...new Set(layers.map((item) => item.category).filter(Boolean)),
  ] as string[];
  const rank = (value: string) => order.get(value) ?? order.size;
  const groups = used
    .toSorted((left, right) => rank(left) - rank(right))
    .map(
      (value) =>
        ({
          id: layerCategoryKey(value),
          parentId: '0',
          category: value,
          layerName: labels.get(value) ?? value,
          selectable: false,
        }) as LayerNavigationNode<T>,
    );
  return [...groups, ...layers];
}

/** 模型导航：在分类分组基础上隐藏贴源层分类整组（不删库表），并按名称或编码筛选，保留命中分层的分组 */
export function prepareLayerNavigation<T extends LayerNavigationItem>(
  items: readonly T[],
  categories: readonly LayerCategoryOption[] = [],
  keyword = '',
): LayerNavigationNode<T>[] {
  const source = groupLayersByCategory(
    items.filter((item) => item.category !== SOURCE_CATEGORY),
    categories,
  );
  const text = keyword.trim().toLowerCase();
  if (!text) return source;

  const byId = new Map(source.map((item) => [item.id, item]));
  const keepIds = new Set<string>();
  for (const item of source) {
    if (
      !item.selectable ||
      (!item.layerName?.toLowerCase().includes(text) &&
        !item.layerCode?.toLowerCase().includes(text))
    )
      continue;
    let current: LayerNavigationNode<T> | undefined = item;
    while (current && !keepIds.has(current.id)) {
      keepIds.add(current.id);
      current = byId.get(current.parentId);
    }
  }
  return source.filter((item) => keepIds.has(item.id));
}

/** 模型管理左树：节点类型与列表筛选载荷（对齐 qData type 0/1/2/3，筛选用 id） */
export type ModelNavNodeType =
  | 'APP_ROOT'
  | 'BIZ_CATEGORY'
  | 'DATA_DOMAIN'
  | 'PUBLIC_ROOT'
  | 'SUBJECT_DOMAIN';

export interface ModelNavFilter {
  bizCategoryId?: number | string;
  dataDomainId?: number | string;
  subjectDomainId?: number | string;
}

export interface ModelNavFlatNode {
  id: string;
  parentId: string;
  title: string;
  nodeType: ModelNavNodeType;
  selectable: boolean;
  filter: ModelNavFilter;
}

function isEnabledStatus(status?: null | number | string) {
  return status === undefined || status === null || Number(status) === 0;
}

/**
 * 对齐 qData getTreeData：固定合成根「公共层」「应用层」，不读数仓分层。
 * 公共层 → 业务分类树 → 0136 关联数据域；应用层 → 主题域树。
 */
export function buildModelNavFlatNodes(input: {
  bizCategories: Array<{
    dataDomains?: Array<{
      code?: string;
      id?: number | string;
      name?: string;
      status?: number | string;
    }>;
    id?: number | string;
    name?: string;
    parentId?: number | string;
    status?: number | string;
  }>;
  keyword?: string;
  subjectDomains: Array<{
    id?: number | string;
    name?: string;
    parentId?: number | string;
    status?: number | string;
  }>;
}): ModelNavFlatNode[] {
  const PUBLIC_ROOT = 'nav:public';
  const APP_ROOT = 'nav:app';

  const nodes: ModelNavFlatNode[] = [
    {
      id: PUBLIC_ROOT,
      parentId: '0',
      title: '公共层',
      nodeType: 'PUBLIC_ROOT',
      selectable: true,
      filter: {},
    },
    {
      id: APP_ROOT,
      parentId: '0',
      title: '应用层',
      nodeType: 'APP_ROOT',
      selectable: true,
      filter: {},
    },
  ];

  const cats = (input.bizCategories ?? []).filter((c) =>
    isEnabledStatus(c.status),
  );
  const catIds = new Set(cats.map((c) => String(c.id)));
  for (const cat of cats) {
    if (cat.id == null) continue;
    const catId = `bc:${cat.id}`;
    const rawParent = cat.parentId == null ? '0' : String(cat.parentId);
    const parent =
      rawParent !== '0' && catIds.has(rawParent)
        ? `bc:${rawParent}`
        : PUBLIC_ROOT;
    nodes.push({
      id: catId,
      parentId: parent,
      title: cat.name ?? catId,
      nodeType: 'BIZ_CATEGORY',
      selectable: true,
      filter: { bizCategoryId: cat.id },
    });
    for (const domain of cat.dataDomains ?? []) {
      if (domain.id == null || !isEnabledStatus(domain.status)) continue;
      nodes.push({
        id: `dd:${cat.id}:${domain.id}`,
        parentId: catId,
        title: domain.name ?? String(domain.id),
        nodeType: 'DATA_DOMAIN',
        selectable: true,
        filter: { bizCategoryId: cat.id, dataDomainId: domain.id },
      });
    }
  }

  const subjects = (input.subjectDomains ?? []).filter((s) =>
    isEnabledStatus(s.status),
  );
  const subjectIds = new Set(subjects.map((s) => String(s.id)));
  for (const sub of subjects) {
    if (sub.id == null) continue;
    const sid = `sd:${sub.id}`;
    const rawParent = sub.parentId == null ? '0' : String(sub.parentId);
    const parent =
      rawParent !== '0' && subjectIds.has(rawParent)
        ? `sd:${rawParent}`
        : APP_ROOT;
    nodes.push({
      id: sid,
      parentId: parent,
      title: sub.name ?? sid,
      nodeType: 'SUBJECT_DOMAIN',
      selectable: true,
      filter: { subjectDomainId: sub.id },
    });
  }

  const text = (input.keyword ?? '').trim().toLowerCase();
  if (!text) return nodes;

  const byId = new Map(nodes.map((n) => [n.id, n]));
  const keep = new Set<string>();
  for (const n of nodes) {
    if (!n.title.toLowerCase().includes(text)) continue;
    let cur: ModelNavFlatNode | undefined = n;
    while (cur && !keep.has(cur.id)) {
      keep.add(cur.id);
      cur = byId.get(cur.parentId);
    }
  }
  return nodes.filter((n) => keep.has(n.id));
}

export function parseModelNavSelection(
  selectedId?: null | number | string,
  nodes: ModelNavFlatNode[] = [],
): ModelNavFilter {
  if (selectedId == null || selectedId === '') return {};
  const hit = nodes.find((n) => n.id === String(selectedId));
  return hit?.filter ?? {};
}
