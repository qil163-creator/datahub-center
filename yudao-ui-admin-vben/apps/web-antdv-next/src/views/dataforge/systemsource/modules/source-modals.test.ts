/* eslint-disable vue/one-component-per-file -- 隔离弹窗和详情字段组件，验证真实接口路径。 */
import type { App } from 'vue';

import type { VbenFormSchema } from '#/adapter/form';

import { createApp, defineComponent, h, nextTick } from 'vue';

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import Detail from './detail.vue';
import Form from './form.vue';

interface ModalCallbacks {
  onConfirm?: () => Promise<void>;
  onOpenChange: (open: boolean) => Promise<void>;
}

const state = vi.hoisted(() => ({
  get: vi.fn(),
  put: vi.fn(),
  modal: undefined as ModalCallbacks | undefined,
  schema: [] as VbenFormSchema[],
  values: {} as Record<string, unknown>,
}));

vi.mock('@vben/stores', () => ({
  useAccessStore: () => ({
    accessToken: 'source-user',
    refreshToken: 'refresh',
  }),
}));
vi.mock('@vben/hooks', () => ({ getDictOptions: () => [] }));
vi.mock('#/locales', () => ({ $t: (key: string) => key }));
vi.mock('#/api/request', () => ({
  requestClient: { get: state.get, put: state.put },
}));
vi.mock('#/adapter/form', () => ({
  useVbenForm: ({ schema }: { schema: VbenFormSchema[] }) => {
    state.schema = schema;
    return [
      () => h('div'),
      {
        getValues: () => state.values,
        reset: () => {
          state.values = {};
        },
        setValues: (values: Record<string, unknown>) => {
          Object.assign(state.values, values);
        },
        validate: () => ({ valid: true }),
      },
    ];
  },
  z: { number: () => ({ default: () => undefined }) },
}));
vi.mock('@vben/common-ui', () => ({
  useVbenModal: (callbacks: ModalCallbacks) => {
    state.modal = callbacks;
    return [
      defineComponent({
        setup:
          (_, { slots }) =>
          () =>
            h('div', slots.default?.()),
      }),
      {
        close: () => callbacks.onOpenChange(false),
        getData: () => ({ id: '9007199254740997' }),
        lock: vi.fn(),
        setState: vi.fn(),
        unlock: vi.fn(),
      },
    ];
  },
}));
vi.mock('antdv-next', () => ({ message: { success: vi.fn() } }));
vi.mock('#/views/modeling/modelcommon/detail-field-form.vue', () => ({
  default: defineComponent({
    props: { fields: { type: Array, required: true } },
    setup: (props) => () => h('pre', JSON.stringify(props.fields)),
  }),
}));

const source = {
  deptId: '9007199254740993',
  id: '9007199254740997',
  name: '水文来源系统',
  ownerUserId: '9007199254740995',
  sortOrder: 0,
  status: 0,
  type: 'BUSINESS',
};

let app: App | undefined;
let container: HTMLDivElement;

beforeEach(() => {
  container = document.createElement('div');
  document.body.append(container);
  state.get.mockReset().mockImplementation((path: string) => {
    switch (path) {
      case '/dataforge/system-source/get?id=9007199254740997': {
        return Promise.resolve(source);
      }
      case '/system/dept/simple-list':
      case '/system/user/simple-list': {
        return Promise.resolve([]);
      }
      default: {
        return Promise.reject(new Error(`未授权的请求 ${path}`));
      }
    }
  });
  state.put.mockReset().mockResolvedValue(true);
});

afterEach(() => {
  app?.unmount();
  app = undefined;
  container.remove();
});

describe('来源系统弹窗的接口权限及编号契约', () => {
  it('通过精简部门接口编辑，并无损回传历史部门与负责人编号', async () => {
    app = createApp(Form);
    app.mount(container);
    await state.modal!.onOpenChange(true);

    expect(state.values).toMatchObject(source);
    const deptField = state.schema.find(
      (field) => field.fieldName === 'deptId',
    );
    expect(deptField?.component).toBe('TreeSelect');
    expect(state.get.mock.calls.map(([path]) => path)).toEqual([
      '/system/dept/simple-list',
      '/system/user/simple-list',
      '/dataforge/system-source/get?id=9007199254740997',
    ]);

    await state.modal!.onConfirm!();
    expect(state.put).toHaveBeenCalledWith(
      '/dataforge/system-source/update',
      expect.objectContaining(source),
    );
  });

  it('精简部门查询暂时失败时仍显示详情与原始编号', async () => {
    state.get.mockImplementation((path: string) => {
      switch (path) {
        case '/dataforge/system-source/get?id=9007199254740997': {
          return Promise.resolve(source);
        }
        case '/system/dept/simple-list': {
          return Promise.reject(new Error('部门精简列表暂时不可用'));
        }
        case '/system/user/simple-list': {
          return Promise.resolve([
            { id: source.ownerUserId, nickname: '水文联系人' },
          ]);
        }
        default: {
          return Promise.reject(new Error(`未授权的请求 ${path}`));
        }
      }
    });
    app = createApp(Detail);
    app.mount(container);
    await state.modal!.onOpenChange(true);
    await nextTick();

    expect(state.get.mock.calls.map(([path]) => path)).toEqual([
      '/dataforge/system-source/get?id=9007199254740997',
      '/system/dept/simple-list',
      '/system/user/simple-list',
    ]);
    expect(container.textContent).toContain(source.name);
    expect(container.textContent).toContain(`部门 #${source.deptId}`);
    expect(container.textContent).toContain('水文联系人');
  });
});
