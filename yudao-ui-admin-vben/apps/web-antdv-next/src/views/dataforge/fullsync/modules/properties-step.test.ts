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

it('两组策略均可切换，保留已保存的选项及另一组的配置', async () => {
  const config = mount({ errorContinue: true, dirtyDataStrategy: 'IGNORE' });
  const options = (group: string) => [...host.querySelectorAll<HTMLInputElement>(
    `[aria-labelledby="fws-policy-${group}"] input[type="radio"]`,
  )];
  const [errorContinue, errorStop] = options('error');
  const [dirtyIgnore, dirtyStop, dirtyContinue] = options('dirty');
  expect(errorContinue!.checked).toBe(true);
  expect(dirtyIgnore!.checked).toBe(true);
  expect([...options('error'), ...options('dirty')].every((option) => !option.disabled)).toBe(true);
  errorStop!.click();
  await nextTick();
  expect(config.value).toMatchObject({ errorContinue: false, dirtyDataStrategy: 'IGNORE' });
  errorContinue!.click();
  await nextTick();
  for (const [radio, value] of [[dirtyStop!, 'STOP'], [dirtyContinue!, 'CONTINUE'], [dirtyIgnore!, 'IGNORE']] as const) {
    radio.click();
    await vi.waitFor(() => expect(config.value).toMatchObject({ errorContinue: true, dirtyDataStrategy: value }));
  }
});

it('错误继续的批任务可设置每台 Worker 的并发表数，停止任务和实时同步不提供', async () => {
  const config = mount();
  const parallel = () => host.querySelector<HTMLInputElement>('#fws-parallel');
  const error = (label: string) => [...host.querySelectorAll('[aria-labelledby="fws-policy-error"] label')]
    .find((item) => item.textContent?.includes(label))!.querySelector('input')!;
  expect(parallel()).toBeNull();

  error('错误继续执行').click();
  // 第一次选择错误继续时给出默认上限，避免上百张表同时启动。
  await vi.waitFor(() => expect(config.value).toMatchObject({ errorContinue: true, maxParallelTables: 5 }));
  expect(parallel()!.value).toBe('5');
  expect(host.querySelector('label[for="fws-parallel"]')!.textContent).toBe('每台 Worker 并发表数');

  parallel()!.value = '8';
  parallel()!.dispatchEvent(new Event('input', { bubbles: true }));
  await vi.waitFor(() => expect(config.value.maxParallelTables).toBe(8));
  parallel()!.value = '';
  parallel()!.dispatchEvent(new Event('input', { bubbles: true }));
  await vi.waitFor(() => expect(config.value.maxParallelTables).toBeUndefined());
  expect(parallel()!.placeholder).toBe('不限制');

  error('停止任务').click();
  await vi.waitFor(() => expect(parallel()).toBeNull());
});

it('已设置的并发表数在切换错误处理策略后保留，实时同步不显示', async () => {
  const config = mount({ errorContinue: true, maxParallelTables: 3 });
  const parallel = () => host.querySelector<HTMLInputElement>('#fws-parallel');
  const error = (label: string) => [...host.querySelectorAll('[aria-labelledby="fws-policy-error"] label')]
    .find((item) => item.textContent?.includes(label))!.querySelector('input')!;
  expect(parallel()!.value).toBe('3');
  error('停止任务').click();
  await vi.waitFor(() => expect(parallel()).toBeNull());
  error('错误继续执行').click();
  await vi.waitFor(() => expect(parallel()!.value).toBe('3'));
  expect(config.value.maxParallelTables).toBe(3);

  const realtime = [...host.querySelectorAll('label')].find((label) => label.textContent?.includes('实时同步（CDC）'));
  realtime!.querySelector('input')!.click();
  await vi.waitFor(() => expect(config.value.executionMethod).toBe('REALTIME'));
  expect(parallel()).toBeNull();
});

it('Cron 草稿回显已保存的表达式，切换回来还原编辑中的表达式', async () => {
  const config = mount({ executionMethod: 'CRON', taskType: 3, cron: '0 15 9 * * ?' });
  const cron = () => host.querySelector<HTMLInputElement>('#fws-cron')!;
  expect(cron().value).toBe('0 15 9 * * ?');
  cron().value = '0 30 10 * * ?';
  cron().dispatchEvent(new Event('input', { bubbles: true }));
  await vi.waitFor(() => expect(config.value.cron).toBe('0 30 10 * * ?'));
  const method = (label: string) => [...host.querySelectorAll('[aria-labelledby="fws-method-label"] label')]
    .find((item) => item.textContent?.trim() === label)!.querySelector('input')!;
  method('实时同步（CDC）').click();
  await vi.waitFor(() => expect(config.value).toMatchObject({ executionMethod: 'REALTIME', cron: '' }));
  expect(cron()).toBeNull();
  method('周期执行（Cron）').click();
  await vi.waitFor(() => expect(cron().value).toBe('0 30 10 * * ?'));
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
