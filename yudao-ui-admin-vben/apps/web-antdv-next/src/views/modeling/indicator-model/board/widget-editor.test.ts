/* eslint-disable vue/one-component-per-file -- 测试中的局部组件替身。 */
import type { PropType } from 'vue';

import type { IndicatorModelApi } from '#/api/modeling/indicator-model';

import { createApp, defineComponent, h, ref } from 'vue';

import { describe, expect, it, vi } from 'vitest';

import {
  getActiveIndicatorOptions,
  getIndicatorQueryMeta,
} from '#/api/modeling/indicator-model';

import WidgetEditor from './widget-editor.vue';

vi.mock('@vben/stores', () => ({
  useAccessStore: () => ({
    accessCodes: [],
    accessToken: 'access',
    refreshToken: 'refresh',
  }),
}));
vi.mock('#/api/modeling/indicator-model', () => ({
  getActiveIndicatorOptions: vi.fn(),
  getIndicatorQueryMeta: vi.fn(),
}));
vi.mock('antdv-next', () => {
  const Plain = defineComponent({
    setup: () => () => h('span'),
  });
  return {
    Button: Plain,
    DateRangePicker: Plain,
    Input: Plain,
    InputNumber: Plain,
    Modal: defineComponent({
      props: {
        open: Boolean,
        okButtonProps: {
          type: Object as PropType<{ disabled?: boolean }>,
          default: undefined,
        },
      },
      emits: ['ok'],
      setup: (props, { emit, slots }) => () =>
        props.open
          ? h('section', [
              slots.default?.(),
              h('button', {
                'data-save': '',
                disabled: props.okButtonProps?.disabled,
                onClick: () => emit('ok'),
              }),
            ])
          : null,
    }),
    Select: defineComponent({
      props: {
        disabled: Boolean,
        placeholder: { type: String, default: undefined },
        value: {
          type: [Array, String] as PropType<string | string[]>,
          default: undefined,
        },
      },
      emits: ['update:value'],
      setup: (props, { emit }) => () =>
        h('input', {
          value: Array.isArray(props.value) ? props.value.join(',') : props.value,
          disabled: props.disabled,
          placeholder: props.placeholder,
          onChange: (event: Event) =>
            emit('update:value', [(event.target as HTMLInputElement).value]),
        }),
    }),
  };
});

describe('看板组件的指标联动', () => {
  it('等待最新指标元数据，过滤旧字段并清除不支持的时间设置', async () => {
    const old = Promise.withResolvers<IndicatorModelApi.QueryMeta>();
    const next = Promise.withResolvers<IndicatorModelApi.QueryMeta>();
    const firstId = '9007199254740993';
    const secondId = '9007199254740994';
    const shared = { fieldUid: 'shared', fieldName: 'shared', dataType: 'INT' };
    vi.mocked(getActiveIndicatorOptions).mockResolvedValue([]);
    vi.mocked(getIndicatorQueryMeta).mockImplementation((ids) =>
      ids[0] === firstId ? old.promise : next.promise,
    );
    const widget: IndicatorModelApi.BoardWidget = {
      key: 'w1',
      title: '交易汇总',
      chartType: 'TABLE',
      query: {
        indicatorIds: [firstId],
        dimensions: ['prior', 'shared'],
        filters: [
          { fieldUid: 'prior', value: '7' },
          { fieldUid: 'shared', value: '42' },
        ],
        timeGrain: 'DAY',
        timeRange: { start: '2026-01-01', end: '2026-01-31' },
        limit: 100,
      },
    };
    const open = ref(true);
    const save = vi.fn();
    const app = createApp({
      setup: () => () =>
        h(WidgetEditor, {
          open: open.value,
          widget,
          'onUpdate:open': (value: boolean) => (open.value = value),
          onSave: save,
        }),
    });
    const host = document.createElement('div');
    document.body.append(host);
    app.mount(host);
    try {
      const button = host.querySelector<HTMLButtonElement>('[data-save]')!;
      expect(button.disabled).toBe(true);
      const select = host.querySelector<HTMLInputElement>(
        'input[placeholder^="选择指标"]',
      )!;
      select.value = secondId;
      select.dispatchEvent(new Event('change'));
      await vi.waitFor(() =>
        expect(getIndicatorQueryMeta).toHaveBeenCalledWith([secondId]),
      );
      expect(button.disabled).toBe(true);
      next.resolve({
        dimensions: [shared],
        timeSupported: false,
        derivedPeriods: [],
      });
      await vi.waitFor(() => expect(button.disabled).toBe(false));
      old.resolve({
        dimensions: [],
        timeSupported: true,
        derivedPeriods: ['MONTH'],
      });
      await old.promise;
      button.click();
      expect(save).toHaveBeenCalledWith({
        ...widget,
        query: {
          indicatorIds: [secondId],
          dimensions: ['shared'],
          filters: [{ fieldUid: 'shared', value: '42' }],
          timeGrain: undefined,
          timeRange: undefined,
          limit: 100,
        },
      });
      expect(widget.query.indicatorIds).toEqual([firstId]);
    } finally {
      app.unmount();
      host.remove();
    }
  });
});
