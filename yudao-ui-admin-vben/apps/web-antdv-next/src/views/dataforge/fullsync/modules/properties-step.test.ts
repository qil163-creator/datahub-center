import type { App } from 'vue';

import type { FullSyncConfig } from '#/api/dataforge/fullsync';

import { createApp, h, nextTick, ref } from 'vue';

import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import { createDefaultConfig } from '#/api/dataforge/fullsync';

import PropertiesStep from './properties-step.vue';

let app: App;
let host: HTMLDivElement;

beforeEach(() => {
  host = document.createElement('div');
  document.body.append(host);
});

afterEach(() => {
  app.unmount();
  host.remove();
});

function mount(initial: Partial<FullSyncConfig> = {}) {
  const config = ref({ ...createDefaultConfig(), ...initial });
  app = createApp({
    setup: () => () => h(PropertiesStep, {
      batchWorkerGroups: ['batch'],
      config: config.value,
      periodicUnavailable: '',
      realtimeUnavailable: '',
      realtimeWorkerGroups: ['cdc'],
      'onUpdate:config': (value) => { config.value = value; },
    }),
  });
  app.mount(host);
  return config;
}

it('仅允许保存实际支持的异常策略，也可纠正旧草稿中的其他策略', async () => {
  const config = mount({ errorContinue: true, dirtyDataStrategy: 'IGNORE' });
  for (const group of host.querySelectorAll('.fws-policy-options')) {
    const radios = [...group.querySelectorAll<HTMLInputElement>('input[type="radio"]')];
    const enabled = radios.filter((radio) => !radio.disabled);
    expect(enabled).toHaveLength(1);
    expect(enabled[0]?.closest('label')?.textContent).toContain('停止任务');
    enabled[0]!.click();
    await nextTick();
  }
  expect(config.value.errorContinue).toBe(false);
  expect(config.value.dirtyDataStrategy).toBe('STOP');
});

it('按后端默认值显示批次大小，修改后可在批任务和实时任务间保留', async () => {
  const config = mount();
  const batch = () => host.querySelector<HTMLInputElement>('#fws-batch-size')!;
  expect(batch().value).toBe('1000');
  batch().value = '3000';
  batch().dispatchEvent(new Event('input', { bubbles: true }));
  await vi.waitFor(() => expect(config.value.batchSize).toBe(3000));
  const realtime = [...host.querySelectorAll('label')].find((label) => label.textContent?.includes('实时同步（CDC）'));
  realtime!.querySelector('input')!.click();
  await vi.waitFor(() => expect(config.value.executionMethod).toBe('REALTIME'));
  expect(batch().value).toBe('3000');
  expect(host.querySelector('#fws-retryTimes')).not.toBeNull();
  expect(host.querySelector('#fws-delay')).toBeNull();
});
