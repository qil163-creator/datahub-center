/* eslint-disable vue/one-component-per-file -- 通过表格和描述控件替身操作实际页面。 */
import type { App, Component } from 'vue';

import { createApp, defineComponent, h, nextTick, reactive, ref } from 'vue';

import { afterEach, expect, it, vi } from 'vitest';

import Instances from '../metacollectinstance/index.vue';
import TaskDetail from '../metacollecttask/detail.vue';
import Tasks from '../metacollecttask/index.vue';

const mock = vi.hoisted(() => ({
  download: vi.fn(),
  getDetail: vi.fn(),
  instancePage: vi.fn(),
  save: vi.fn(),
  taskPage: vi.fn(),
}));
const route = reactive({
  name: 'GovernanceMetaCollectTaskDetail',
  params: { id: '1' },
  query: { taskId: '1' },
});
const rows = [{ id: '9007199254740993' }, { id: '9007199254740995' }];
let submit: (values: Record<string, unknown>) => Promise<void>;
let app: App | undefined;
const host = document.createElement('div');

vi.mock('vue-router', () => ({ useRoute: () => route, useRouter: () => ({}) }));
vi.mock('@vben/access', () => ({
  useAccess: () => ({ hasAccessByCodes: () => true }),
}));
vi.mock('@vben/stores', () => ({ useAccessStore: () => ({}) }));
vi.mock('@vben/utils', () => ({
  downloadFileFromBlobPart: mock.save,
  formatDate: String,
}));
vi.mock('@vben/icons', () => ({ IconifyIcon: () => null, addIcon: vi.fn() }));
vi.mock('@vben/common-ui', () => ({
  Page: defineComponent({
    setup:
      (_, { slots }) =>
      () =>
        h('main', slots.default?.()),
  }),
  useVbenModal: () => [() => null, {}],
  confirm: vi.fn(),
}));
vi.mock('antdv-next', () => ({
  Button: defineComponent({
    setup:
      (_, { slots }) =>
      () =>
        h('button', slots.default?.()),
  }),
  Descriptions: defineComponent({
    setup:
      (_, { slots }) =>
      () =>
        h('dl', slots.default?.()),
  }),
  DescriptionsItem: defineComponent({
    props: { label: { type: String, required: true } },
    setup:
      (props, { slots }) =>
      () =>
        h('dd', { 'data-label': props.label }, slots.default?.()),
  }),
  message: {},
  Switch: () => null,
  TabPane: () => null,
  Tabs: () => null,
}));
vi.mock('#/adapter/business-vxe-table', () => ({
  ACTION_ICON: {},
  TableAction: () => null,
}));
vi.mock('#/adapter/vxe-table', () => ({
  ACTION_ICON: {},
  TableAction: () => null,
}));
vi.mock('#/components/detail-back-button/index.vue', () => ({
  default: () => null,
}));
vi.mock('#/components/text-ellipsis-cell', () => ({
  TextEllipsisCell: () => null,
}));
vi.mock('#/utils', () => ({ getRangePickerDefaultProps: () => ({}) }));
vi.mock('../metacollectinstance/modules/log.vue', () => ({
  default: () => null,
}));
vi.mock('../metacollecttask/modules/form.vue', () => ({ default: () => null }));
vi.mock('#/api/governance/metacollectinstance', () => ({
  deleteMetaCollectInstanceList: vi.fn(),
  downloadMetaCollectInstanceLog: mock.download,
  getMetaCollectInstancePage: mock.instancePage,
}));
vi.mock('#/api/governance/metacollecttask', () => ({
  deleteMetaCollectTaskList: vi.fn(),
  getMetaCollectTask: mock.getDetail,
  getMetaCollectTaskPage: mock.taskPage,
  runMetaCollectTask: vi.fn(),
  updateMetaCollectTaskEnabled: vi.fn(),
  updateMetaCollectTaskScheduleEnabled: vi.fn(),
}));
vi.mock('./use-metadata-grid', () => ({
  useMetadataGrid: (
    _columns: unknown,
    fetch: (page: { pageNo: number }) => Promise<unknown>,
    form?: { handleSubmit: typeof submit },
  ) => {
    if (form) submit = form.handleSubmit;
    return {
      Grid: defineComponent({
        setup:
          (_, { slots }) =>
          () =>
            h(
              'div',
              rows.map((row) => slots.actions?.({ row })),
            ),
      }),
      gridApi: { setGridOptions: vi.fn() },
      selected: ref([]),
      load: () => fetch({ pageNo: 1 }),
    };
  },
}));

async function mountPage(component: Component) {
  app = createApp(component);
  app.mount(host);
  await Promise.resolve();
  await nextTick();
}
afterEach(() => {
  app?.unmount();
  route.query.taskId = '1';
  vi.clearAllMocks();
});

it.each([
  { page: Tasks, load: mock.taskPage, name: '任务' },
  { page: Instances, load: mock.instancePage, name: '实例' },
])('$name 日期查询明确按首尾自然日筛选', async ({ page, load }) => {
  await mountPage(page);
  const createTime = ['2026-12-01 00:00:00', '2026-12-01 00:00:00'];
  await submit({ createTime });
  expect(load).toHaveBeenCalledWith(
    expect.objectContaining({ createTime, createTimeByDay: true }),
  );
});

it.each([
  [0, 1, false],
  [1, 0, false],
  [1, 1, true],
])(
  '任务上线状态 %i 和调度状态 %i 控制下次执行时间',
  async (enabled, scheduleEnabled, visible) => {
    mock.getDetail.mockResolvedValue({
      enabled,
      scheduleEnabled,
      nextRunTime: 123,
    });
    await mountPage(TaskDetail);
    const field = host.querySelector('[data-label="下次执行时间"]');
    expect(field?.textContent).toBe(visible ? '123' : undefined);
  },
);

function clickDownload(index: number) {
  const buttons = [...host.querySelectorAll('button')].filter((button) =>
    button.textContent?.includes('下载日志'),
  );
  buttons[index]!.click();
}

it('两个实例乱序完成分别保存日志，同一实例在下载中只发一个请求', async () => {
  const first = Promise.withResolvers<Blob>();
  const second = Promise.withResolvers<Blob>();
  mock.download
    .mockReturnValueOnce(first.promise)
    .mockReturnValueOnce(second.promise);
  await mountPage(Instances);
  clickDownload(0);
  clickDownload(0);
  clickDownload(1);
  expect(mock.download.mock.calls).toEqual(rows.map((row) => [row.id]));
  const firstLog = new Blob(['first']);
  const secondLog = new Blob(['second']);
  second.resolve(secondLog);
  await second.promise;
  first.resolve(firstLog);
  await first.promise;
  expect(mock.save.mock.calls).toEqual([
    [
      {
        source: secondLog,
        fileName: 'meta-collect-instance-9007199254740995.log',
      },
    ],
    [
      {
        source: firstLog,
        fileName: 'meta-collect-instance-9007199254740993.log',
      },
    ],
  ]);
});

it('切换任务后旧响应不会保存日志，也不会解除新下载的重复点击保护', async () => {
  const old = Promise.withResolvers<Blob>();
  const fresh = Promise.withResolvers<Blob>();
  mock.download
    .mockReturnValueOnce(old.promise)
    .mockReturnValueOnce(fresh.promise);
  await mountPage(Instances);
  clickDownload(0);
  route.query.taskId = '2';
  clickDownload(0);
  old.resolve(new Blob());
  await old.promise;
  clickDownload(0);
  expect(mock.download).toHaveBeenCalledTimes(2);
  expect(mock.save).not.toHaveBeenCalled();
  fresh.resolve(new Blob());
  await fresh.promise;
  expect(mock.save).toHaveBeenCalledOnce();
});
