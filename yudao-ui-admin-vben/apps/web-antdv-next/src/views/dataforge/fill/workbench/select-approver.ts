import { h } from 'vue';

import { Modal, Select } from 'antdv-next';

import { getFillApprovalNodes } from '#/api/dataforge/fill/approval-nodes';
import { getSimpleUserList } from '#/api/system/user';

type Selection = Record<string, string[]>;

/** 只为流程中要求发起人自选的节点收集审批人。 */
export async function selectFillApprovers(
  workItemId: number | string,
  emptyReport = false,
): Promise<null | Selection> {
  const nodes = await getFillApprovalNodes(workItemId, emptyReport);
  if (nodes.length === 0) return {};

  const users = await getSimpleUserList();
  const options = users.flatMap((user) =>
    user.id == null
      ? []
      : [{
          label: user.deptName ? `${user.nickname}（${user.deptName}）` : user.nickname,
          value: String(user.id),
        }],
  );
  const selection: Selection = {};
  return new Promise((resolve) => {
    const dialog = Modal.confirm({
      afterClose: () => resolve(null),
      cancelText: '取消',
      content: h('div', nodes.map((node) =>
        h('div', { class: 'mb-3', key: node.id }, [
          h('div', { class: 'mb-1' }, node.name),
          h(Select, {
            'aria-label': node.name,
            mode: 'multiple',
            onChange: (value) => {
              selection[node.id] = Array.isArray(value) ? value.map(String) : [];
              dialog.update({ okButtonProps: { disabled: nodes.some((n) => !selection[n.id]?.length) } });
            },
            optionFilterProp: 'label',
            options,
            placeholder: '请选择审批人',
            showSearch: true,
            style: { width: '100%' },
          }),
        ]),
      )),
      okButtonProps: { disabled: true },
      okText: '确认审批人',
      onCancel: () => resolve(null),
      onOk: () => resolve(selection),
      title: '选择本次填报的审批人',
    });
  });
}
