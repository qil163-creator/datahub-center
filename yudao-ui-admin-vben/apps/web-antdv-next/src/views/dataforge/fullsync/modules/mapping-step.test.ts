import type { FullSyncConfig } from '#/api/dataforge/fullsync';

import { createApp, defineComponent, h, ref } from 'vue';

import { expect, it, vi } from 'vitest';

import { createDefaultConfig } from '#/api/dataforge/fullsync';

import MappingStep from './mapping-step.vue';

vi.mock('@vben/icons', () => ({ IconifyIcon: () => null }));
vi.mock('@vben/stores', async (importOriginal) => ({
  ...await importOriginal<typeof import('@vben/stores')>(),
  useAccessStore: () => ({ accessToken: 'test' }),
}));
vi.mock('#/api/dataforge/database', () => ({
  getDatabaseTableList: async () => [{ tableName: 'ods_store', remarks: '目标库备注' }],
}));

it('保存默认前缀和新表中文名，匹配已有表时保留目标库备注', async () => {
  const config = ref<FullSyncConfig>({
    ...createDefaultConfig(), autoCreateTargetTables: true,
    sourceDatabaseId: '1', targetDatabaseId: '2', sourceSelectedTables: ['orders', 'store'],
  });
  const host = document.createElement('div');
  document.body.append(host);
  const app = createApp(defineComponent({
    setup: () => () => h(MappingStep, {
      config: config.value, canCreate: true, product: 'DORIS',
      tables: [{ name: 'orders', comment: '来源订单' }, { name: 'store', comment: '来源门店' }],
      'onUpdate:config': (next) => { config.value = next; },
    }),
  }));
  try {
    app.mount(host);
    const prefix = () => [...host.querySelectorAll('button')].find((button) => button.textContent?.trim() === '配置目标表默认前缀')!;
    const selectAll = host.querySelector<HTMLInputElement>('.fsm-table thead input[type="checkbox"]');
    expect(selectAll).toBeTruthy();
    selectAll!.click();
    await vi.waitFor(() => expect(prefix().disabled).toBe(false));
    prefix().click();
    const input = await vi.waitFor(() => {
      const el = document.querySelector<HTMLInputElement>('input[aria-label="目标表默认前缀"]');
      expect(el).toBeTruthy();
      return el!;
    });
    input.value = 'ods_';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await vi.waitFor(() => expect(input.value).toBe('ods_'));
    input.closest('.ant-modal')!.querySelector<HTMLButtonElement>('.ant-modal-footer .ant-btn-primary')!.click();
    await vi.waitFor(() => expect(config.value.defaultTargetTablePrefix).toBe('ods_'));
    expect(config.value.configMap?.orders).toEqual({ targetTableName: 'ods_orders', targetTableComment: '来源订单' });
    expect(config.value.configMap?.store).toEqual({ targetTableName: 'ods_store' });
    expect(config.value.tableProperties?.store?.targetComment).toBe('目标库备注');
    const comment = host.querySelector<HTMLInputElement>('input[aria-label="orders目标中文表名称"]')!;
    comment.value = '业务订单';
    comment.dispatchEvent(new Event('input', { bubbles: true }));
    await vi.waitFor(() => expect(config.value.configMap?.orders?.targetTableComment).toBe('业务订单'));
    expect(config.value.tableProperties?.orders?.targetComment).toBe('业务订单');
    expect(host.querySelector('input[aria-label="store目标中文表名称"]')).toBeNull();
  } finally {
    app.unmount();
    host.remove();
  }
});
