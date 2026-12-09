/* eslint-disable vue/one-component-per-file -- 分页组件使用原生控件替身验证详情页的交互。 */
import type { App, PropType } from 'vue';
import type { Router } from 'vue-router';

import { createApp, defineComponent, h, shallowRef } from 'vue';
import { createMemoryHistory, createRouter, RouterView } from 'vue-router';

import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import { createDefaultConfig } from '#/api/dataforge/fullsync';

import Detail from './detail.vue';

const api = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock('#/api/request', () => ({ requestClient: api }));
vi.mock('#/api/dataforge/database', () => ({
  getDatabaseSimpleList: async () => [{ id: '2', name: '目标库', productId: 'DORIS' }],
}));
vi.mock('@vben/access', () => ({ useAccess: () => ({ hasAccessByCodes: () => true }) }));
vi.mock('@vben/stores', () => ({ useAccessStore: () => ({}), useUserStore: () => ({}) }));
vi.mock('@vben/icons', () => ({ IconifyIcon: () => null }));
vi.mock('@vben/common-ui', () => ({
  Page: defineComponent({ setup: (_, { slots }) => () => h('main', slots.default?.()) }),
}));
vi.mock('./modules/instance-history.vue', () => ({ default: () => null }));
vi.mock('#/adapter/vxe-table', () => ({
  NativeVxePager: shallowRef(defineComponent({
    props: {
      currentPage: { type: Number, required: true },
      pageSize: { type: Number, required: true },
      pageSizes: { type: Array as PropType<number[]>, required: true },
      total: { type: Number, required: true },
    },
    emits: ['page-change'],
    setup(props, { emit }) {
      const change = (currentPage: number, pageSize = props.pageSize) =>
        emit('page-change', { currentPage, pageSize });
      return () => h('nav', { 'data-current': props.currentPage, 'data-total': props.total }, [
        h('button', { onClick: () => change(props.currentPage + 1) }, '下一页'),
        h('button', { onClick: () => change(Math.ceil(props.total / props.pageSize)) }, '末页'),
        h('select', {
          'aria-label': '每页条数', value: props.pageSize,
          onChange: (event: Event) => change(props.currentPage, Number((event.target as HTMLSelectElement).value)),
        }, props.pageSizes.map((size) => h('option', { value: size }, String(size)))),
      ]);
    },
  })),
}));

let app: App;
let host: HTMLDivElement;
let router: Router;

beforeEach(async () => {
  api.get.mockClear();
  api.get.mockImplementation(async (url: string) => {
    if (url === '/system/user/simple-list') return [];
    const id = url.split('/').at(-1);
    const sourceSelectedTables = Array.from({ length: 79 }, (_, i) => `source_${id}_${i + 1}`);
    const appendColumns = id === '20' ? Array.from({ length: 24 }, (_, i) => ({
      name: `field_${i + 1}`, description: `追加字段 ${i + 1}`, type: 'DECIMAL',
      length: 8, scale: 0, ...(i > 0 ? { value: '0' } : { defaultValue: '0' }),
    })) : [];
    return {
      id, status: 'DRAFT',
      config: {
        ...createDefaultConfig(), taskName: `同步任务 ${id}`, sourceSelectedTables,
        autoCreateTargetTables: true, targetDatabaseId: '2', appendColumns,
        ...(id === '30' ? { errorContinue: true, maxParallelTables: 4 } : {}),
        ...(id === '31' ? { errorContinue: true } : {}),
        tableProperties: {
          [`source_${id}_11`]: {
            sourceComment: '水质采样记录', targetTable: 'ods_sample', targetComment: '采样明细',
            partitionColumn: 'sample_date', partitionRanges: [{ name: 'p_first', lessThan: '2026-01-01' }],
            bucketColumns: ['site_id', 'sample_id'], bucketCount: 8, replicaCount: 2,
          },
        },
      },
    };
  });
  router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/full-sync/detail/:id', component: Detail }],
  });
  await router.push('/full-sync/detail/20');
  host = document.createElement('div');
  document.body.append(host);
  app = createApp(RouterView);
  app.use(router);
  app.mount(host);
  await vi.waitFor(() => {
    if (!host.querySelector('[aria-label="多表映射分页"]')) throw new Error('多表映射分页尚未渲染');
  });
});
afterEach(() => { app.unmount(); host.remove(); });

function click(label: string) {
  const button = [...host.querySelectorAll('button')].find((el) => el.textContent === label);
  expect(button).toBeDefined();
  button!.click();
}

async function expectPage(page: number, first: number, last: number, task = '20') {
  await vi.waitFor(() => {
    const pager = host.querySelector<HTMLElement>('[aria-label="多表映射分页"]');
    expect(pager?.dataset.current).toBe(String(page));
    expect(pager?.dataset.total).toBe('79');
    const rows = [...host.querySelectorAll('tbody tr.ant-table-row')].map((row) => [
      row.children[0]?.textContent?.trim(), row.children[1]?.textContent?.trim(),
    ]);
    expect(rows).toEqual(Array.from({ length: last - first + 1 }, (_, i) => [
      String(first + i), `source_${task}_${first + i}`,
    ]));
  });
}

it('79 条映射默认每页 10 条，翻到第二页和末页保留整表编号，修改每页条数重新分页', async () => {
  await expectPage(1, 1, 10);
  click('下一页');
  await expectPage(2, 11, 20);
  click('末页');
  await expectPage(8, 71, 79);
  const size = host.querySelector<HTMLSelectElement>('[aria-label="每页条数"]')!;
  expect(size.value).toBe('10');
  size.value = '20';
  size.dispatchEvent(new Event('change', { bubbles: true }));
  await expectPage(1, 1, 20);
  click('末页');
  await expectPage(4, 61, 79);
  expect(api.get.mock.calls.filter(([url]) => url === '/dataforge/full-sync/wizard/20')).toHaveLength(1);
});

it('切换基本信息后保留映射页码，切换到另一个任务后从第一页显示新任务的表', async () => {
  click('下一页');
  await expectPage(2, 11, 20);
  click('基本信息');
  await vi.waitFor(() => expect(host.querySelector('[aria-label="多表映射分页"]')).toBeNull());
  click('多表映射');
  await expectPage(2, 11, 20);
  await router.push('/full-sync/detail/21');
  await expectPage(1, 1, 10, '21');
});

it('基本信息只对错误继续的任务显示每台 Worker 的并发表数，未设置时显示不限制', async () => {
  const basic = async (id: string) => {
    await router.push(`/full-sync/detail/${id}`);
    await vi.waitFor(() => expect(host.textContent).toContain(`同步任务 ${id}`));
    click('基本信息');
    await vi.waitFor(() => expect(host.textContent).toContain('错误处理策略'));
    return host.textContent ?? '';
  };
  expect(await basic('20')).not.toContain('并发表数');
  expect(await basic('30')).toMatch(/每台 Worker 并发表数\s*4 张/);
  expect(await basic('31')).toMatch(/每台 Worker 并发表数\s*不限制/);
});

it('追加字段独立分页，零小数位和零默认值按原值显示，换任务后显示空态', async () => {
  click('下一页');
  await expectPage(2, 11, 20);
  click('追加字段');
  const assertFields = async (page: number, first: number, last: number) => {
    await vi.waitFor(() => {
      const pager = host.querySelector<HTMLElement>('[aria-label="追加字段分页"]');
      expect(pager?.dataset.current).toBe(String(page));
      expect(pager?.dataset.total).toBe('24');
      const rows = [...host.querySelectorAll('tbody tr.ant-table-row')];
      expect(rows.map((r) => [...r.children].map((td) => td.textContent?.trim()))).toEqual(
        Array.from({ length: last - first + 1 }, (_, i) => {
          const n = first + i;
          return [String(n), `field_${n}`, `追加字段 ${n}`, 'DECIMAL', '8', '0', '0'];
        }),
      );
    });
  };
  await assertFields(1, 1, 10);
  const size = host.querySelector<HTMLSelectElement>('[aria-label="每页条数"]')!;
  size.value = '20';
  size.dispatchEvent(new Event('change', { bubbles: true }));
  await assertFields(1, 1, 20);
  click('末页');
  await assertFields(2, 21, 24);
  click('多表映射');
  await expectPage(2, 11, 20);
  click('追加字段');
  await assertFields(2, 21, 24);
  await router.push('/full-sync/detail/21');
  await vi.waitFor(() => expect(host.textContent).toContain('同步任务 21'));
  click('追加字段');
  await vi.waitFor(() => {
    expect(host.querySelector('tbody tr.ant-table-row')).toBeNull();
    expect(host.textContent).toContain('暂无追加字段');
  });
});

it('在第二页查看指定映射的配置详情并关闭，保留当前页', async () => {
  click('下一页');
  await expectPage(2, 11, 20);
  const row = host.querySelector<HTMLElement>('tr[data-row-key="source_20_11"]')!;
  const trigger = [...row.querySelectorAll('button')].find((button) => button.textContent?.includes('配置详情'));
  expect(trigger).toBeDefined();
  trigger!.click();
  const dialog = await vi.waitFor(() => {
    const el = document.querySelector<HTMLElement>('[role="dialog"]');
    expect(el).not.toBeNull();
    return el!;
  });
  const dialogButton = (label: string) => {
    const el = [...dialog.querySelectorAll('button')].find((button) => button.textContent?.trim() === label);
    expect(el).toBeDefined();
    return el!;
  };
  const content = () => dialog.textContent ?? '';
  expect(content()).toContain('source_20_11');
  expect(content()).toContain('ods_sample');
  expect(dialogButton('查看分桶规则')).toBeDefined();
  expect(content()).not.toContain('p_first');
  dialogButton('查看分区规则').click();
  await vi.waitFor(() => expect(content()).toContain('p_first'));
  expect(content()).toContain('sample_date');
  expect(content()).toContain('2026-01-01');
  expect(content()).not.toContain('site_id');
  dialogButton('查看分桶规则').click();
  await vi.waitFor(() => expect(content()).toContain('site_id'));
  expect(content()).toContain('sample_id');
  expect(content()).toContain('BUCKETS 8');
  expect(content()).toContain('p_first');
  dialogButton('查看分区规则').click();
  await vi.waitFor(() => expect(content()).not.toContain('p_first'));
  expect(content()).toContain('site_id');
  dialog.querySelector<HTMLButtonElement>('.ant-modal-close')!.click();
  await vi.waitFor(() => expect(dialog.isConnected && !dialog.closest('[style*="display: none"]')).toBe(false));
  await expectPage(2, 11, 20);
});
