/* eslint-disable vue/one-component-per-file -- 独立控件替身用于验证真实列表交互。 */
import type { App, PropType } from 'vue';

import { createApp, defineComponent, h, nextTick, reactive, ref } from 'vue';

import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import ModelList from './model-list.vue';

const state = vi.hoisted(() => ({
  access: { accessToken: 'first', refreshToken: '' },
  user: { userInfo: { userId: 'first' } },
  load: vi.fn(),
  push: vi.fn(),
  selected: [] as { id: string; maintenanceSupported?: boolean }[],
  row: { id: '9007199254740995', maintenanceSupported: false },
  page: vi.fn(),
  reset: vi.fn(),
  latest: vi.fn(),
  formValues: {} as Record<string, unknown>,
  submit: undefined as ((values: Record<string, unknown>) => void) | undefined,
  select: undefined as ((keys: string[]) => void) | undefined,
}));
vi.mock('@vben/access', () => ({ useAccess: () => ({ hasAccessByCodes: () => true }) }));
vi.mock('vue-router', () => ({ useRouter: () => ({ hasRoute: () => true, push: state.push }) }));
vi.mock('@vben/stores', () => ({
  useAccessStore: () => state.access,
  useUserStore: () => state.user,
}));
vi.mock('@vben/icons', () => ({ IconifyIcon: () => null }));
vi.mock('#/adapter/vxe-table', () => ({
  TableAction: defineComponent({
    props: { actions: { type: Array as PropType<{ label: string; ifShow?: boolean; onClick?: () => void }[]>, required: true } },
    setup: (props) => () => h('div', props.actions.filter((item) => item.ifShow !== false).map((item) =>
      h('button', { 'data-row-action': item.label, onClick: item.onClick }, item.label))),
  }),
}));
vi.mock('#/api/governance/masterdomain', () => ({ getMasterDomainSimpleList: async () => [] }));
vi.mock('#/api/governance/masterdata', () => ({
  getMaintainModelDataCount: vi.fn(),
  getMaintainModelPage: state.page,
}));
vi.mock('antdv-next', () => ({
  Alert: () => null,
  Button: defineComponent({ setup: (_, { slots }) => () => h('button', slots.default?.()) }),
  Input: () => null,
  Tooltip: defineComponent({ setup: (_, { slots }) => () => h('span', slots.default?.()) }),
  Tree: defineComponent({
    emits: ['select'],
    setup(_props, { emit }) {
      state.select = (keys) => emit('select', keys);
      return () => null;
    },
  }),
}));
vi.mock('../../metadata-common/use-metadata-grid', () => ({
  useMetadataGrid: (
    _columns: unknown,
    fetchPage: (page: { pageNo: number; pageSize: number }) => Promise<unknown>,
    options: { handleSubmit: (values: Record<string, unknown>) => void },
  ) => {
    state.submit = options.handleSubmit;
    state.load.mockImplementation(() => fetchPage({ pageNo: 1, pageSize: 10 }));
    return {
      Grid: defineComponent({ setup: (_, { slots }) => () => h('section', [
        slots['toolbar-tools']?.(), slots.actions?.({ row: state.row }),
      ]) }),
      selected: ref(state.selected),
      load: state.load,
      error: ref(false),
      gridApi: { formApi: { reset: state.reset, setLatestSubmissionValues: state.latest } },
    };
  },
}));

let app: App | undefined;
let host: HTMLDivElement;
async function flush() {
  for (let index = 0; index < 10; index++) await Promise.resolve();
  await nextTick();
}
beforeEach(() => {
  vi.clearAllMocks();
  state.access = reactive({ accessToken: 'first', refreshToken: '' });
  state.user = reactive({ userInfo: { userId: 'first' } });
  state.page.mockResolvedValue({ list: [], total: 0 });
  state.selected = reactive([]);
  state.reset.mockImplementation(async () => { state.formValues = {}; });
  host = document.createElement('div');
  app = createApp(ModelList);
  app.directive('access', {});
  app.mount(host);
});
afterEach(() => {
  app?.unmount();
  host.remove();
});

it('用户变化清理模型搜索、类目与原生表单，后续请求不沿用前一用户条件', async () => {
  state.formValues = { name: '旧模型', tableName: 'OLD_TABLE', status: 1, createTime: ['2026-10-01', '2026-10-02'] };
  state.submit?.(state.formValues);
  state.select?.(['9007199254740993']);
  await flush();
  expect(state.page).toHaveBeenLastCalledWith(expect.objectContaining({ name: '旧模型', tableName: 'OLD_TABLE', domainId: '9007199254740993' }));
  state.user.userInfo.userId = 'second';
  await flush();
  expect(state.formValues).toEqual({});
  expect(state.reset).toHaveBeenCalledOnce();
  expect(state.latest).toHaveBeenCalledExactlyOnceWith({});
  expect(state.page).toHaveBeenLastCalledWith({ pageNo: 1, pageSize: 10, name: '', tableName: '', status: 1, createTime: undefined, domainId: undefined });
});


it('行查重和单选查重传递完整模型编号，多选或未选时禁用工具栏查重', async () => {
  const toolbar = [...host.querySelectorAll('button')].find(
    (item) => item.dataset.rowAction === undefined && item.textContent?.includes('查重'),
  )!;
  expect(toolbar.disabled).toBe(true);
  host.querySelector<HTMLButtonElement>('[data-row-action="查重"]')!.click();
  const target = { name: 'GovernanceMasterMatch', query: { modelId: state.row.id } };
  expect(state.push).toHaveBeenLastCalledWith(target);
  state.selected.push(state.row);
  await flush();
  expect(toolbar.disabled).toBe(false);
  toolbar.click();
  expect(state.push).toHaveBeenCalledTimes(2);
  expect(state.push).toHaveBeenLastCalledWith(target);
  state.selected.push({ id: '2' });
  await flush();
  expect(toolbar.disabled).toBe(true);
});
