import { Modal } from 'antdv-next';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { selectFillApprovers } from './select-approver';

const api = vi.hoisted(() => ({ nodes: vi.fn(), users: vi.fn() }));
vi.mock('#/api/dataforge/fill/approval-nodes', () => ({ getFillApprovalNodes: api.nodes }));
vi.mock('#/api/system/user', () => ({ getSimpleUserList: api.users }));

const largeId = '9223372036854775806';
beforeEach(() => {
  vi.resetAllMocks();
  api.nodes.mockResolvedValue([{ id: 'first', name: '初审' }, { id: 'last', name: '复核' }]);
  api.users.mockResolvedValue([{ id: largeId, nickname: '大编号审批人' }, { id: 19, nickname: '复核员' }]);
});
afterEach(async () => {
  Modal.destroyAll();
  await vi.waitUntil(() => !document.querySelector('.ant-modal-confirm'));
});

async function action(text: string) {
  return vi.waitFor(() => {
    const button = [...document.querySelectorAll('button')].find((node) => node.textContent?.replaceAll(/\s/gu, '') === text);
    if (!button) throw new Error(`找不到按钮 ${text}`);
    return button;
  });
}

async function choose(index: number, name: string) {
  const inputs = document.querySelectorAll<HTMLInputElement>('.ant-select input');
  const input = inputs[index]!;
  input.focus();
  input.dispatchEvent(new KeyboardEvent('keydown', { bubbles: true, key: 'ArrowDown', keyCode: 40 }));
  const option = await vi.waitFor(() => {
    if (input.getAttribute('aria-expanded') !== 'true') throw new Error('等待下拉框打开');
    const current = [...document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden)')].at(-1);
    const content = [...(current?.querySelectorAll('.ant-select-item-option-content') ?? [])].find((item) => item.textContent === name);
    if (!content) throw new Error(`找不到选项 ${name}`);
    return content as HTMLElement;
  });
  option.parentElement?.dispatchEvent(new MouseEvent('click', { bubbles: true }));
  input.dispatchEvent(new KeyboardEvent('keydown', { bubbles: true, key: 'Escape', keyCode: 27 }));
}

describe('填报审批人选择', () => {
  it('按节点选择审批人并原样传回大整型字符串', async () => {
    const result = selectFillApprovers('55', true);
    const confirm = await action('确认审批人');
    expect(confirm.disabled).toBe(true);
    await choose(0, '大编号审批人');
    expect(confirm.disabled).toBe(true);
    await choose(1, '复核员');
    const ready = await action('确认审批人');
    await vi.waitFor(() => expect(ready.disabled).toBe(false));
    ready.click();
    await expect(result).resolves.toEqual({ first: [largeId], last: ['19'] });
    expect(api.nodes).toHaveBeenCalledWith('55', true);
  });

  it('取消时返回空结果，固定审批节点不需要选择人', async () => {
    const cancelled = selectFillApprovers('55');
    const cancel = await action('取消');
    cancel.click();
    await expect(cancelled).resolves.toBeNull();
    api.nodes.mockResolvedValueOnce([]);
    await expect(selectFillApprovers('56')).resolves.toEqual({});
    expect(api.users).toHaveBeenCalledTimes(1);
  });
});
