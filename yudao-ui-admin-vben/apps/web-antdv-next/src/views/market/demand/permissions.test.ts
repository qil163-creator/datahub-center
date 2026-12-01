import type { App, Component, SetupContext } from 'vue';

import type { MarketApi } from '#/api/asset/market';
import type { ActionItem } from '#/components/table-action/typing';

import { createApp, h } from 'vue';

import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import Match from './match/index.vue';
import Mine from './mine/index.vue';

const mock = vi.hoisted(() => ({
  row: {} as MarketApi.Demand,
  codes: [] as string[],
  actions: [] as ActionItem[],
  userId: '9007199254740993',
  open: vi.fn(),
  close: vi.fn(),
}));
const permitted = (codes: string[] = []) =>
  codes.length === 0 || codes.some((code) => mock.codes.includes(code));

vi.mock('@vben/access', () => ({
  useAccess: () => ({ hasAccessByCodes: permitted }),
}));
vi.mock('@vben/stores', () => ({
  useUserStore: () => ({ userInfo: { userId: mock.userId } }),
}));
vi.mock('@vben/common-ui', () => ({
  Page: (_: unknown, { slots }: SetupContext) => h('main', slots.default?.()),
  useVbenDrawer: () => [() => null, { setData: mock.open }],
  useVbenModal: () => [() => null, {}],
}));
vi.mock('antdv-next', () => ({ Tag: () => null, message: { success: vi.fn() } }));
vi.mock('#/adapter/business-vxe-table', () => ({
  ACTION_ICON: {},
  TableAction: Object.assign(
    (props: { actions: ActionItem[]; dropDownActions?: ActionItem[] }) => {
      mock.actions = [...props.actions, ...(props.dropDownActions ?? [])]
        .filter((action) => action.ifShow !== false && permitted(action.auth));
      return null;
    },
    { props: ['actions', 'dropDownActions'] },
  ),
  useVbenVxeGrid: () => [
    (_: unknown, { slots }: SetupContext) => h('div', slots.actions?.({ row: mock.row })),
    { query: vi.fn() },
  ],
}));
vi.mock('#/api/asset/market', () => ({ closeMarketDemand: mock.close }));
vi.mock('../modules/demand-detail.vue', () => ({ default: {} }));
vi.mock('../modules/demand-form.vue', () => ({ default: {} }));
vi.mock('./data', () => ({ useDemandColumns: () => [], useDemandFormSchema: () => [] }));

let app: App;
function labels(page: Component) {
  app = createApp(page);
  app.mount(document.createElement('div'));
  return mock.actions.map((action) => action.label);
}

beforeEach(() => {
  vi.clearAllMocks();
  mock.row = { id: '8', status: 2, acceptanceStatus: 0, applyUserId: '9007199254740992' };
  mock.codes = ['asset:demand:query'];
  mock.actions = [];
});
afterEach(() => app.unmount());

it('只读对接人员可查看需求详情', () => {
  expect(labels(Match)).toEqual(['详情']);
});

it.each([
  [0, '9007199254740992', ['对接', '驳回']],
  [0, '9007199254740993', ['对接']],
  [1, '9007199254740992', ['详情']],
] as const)('匹配人员按验收和归属显示操作：%s/%s', (acceptance, owner, expected) => {
  mock.codes.push('asset:demand:match');
  mock.row.acceptanceStatus = acceptance;
  mock.row.applyUserId = owner;
  expect(labels(Match)).toEqual(expected);
});

it('匹配权限允许申请人关闭或撤销本人已发布需求', () => {
  mock.codes.push('asset:demand:match');
  mock.row.status = 1;
  mock.row.applyUserId = mock.userId;
  expect(labels(Mine)).toEqual(['详情', '关闭', '撤销']);
});
