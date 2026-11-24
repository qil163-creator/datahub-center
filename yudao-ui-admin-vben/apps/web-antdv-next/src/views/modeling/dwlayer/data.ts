import type { VbenFormSchema } from '#/adapter/form';
import type { FoundationDwLayerApi } from '#/api/modeling/dwlayer';

import { CommonStatusEnum, DICT_TYPE } from '@vben/constants';
import { getDictOptions } from '@vben/hooks';

import { getSimpleUserList } from '#/api/system/user';

/** 新增分层默认值 */
export function getLayerCreateDefaults(): Partial<FoundationDwLayerApi.DwLayer> {
  return {
    sortOrder: 1,
    isBuiltin: 0,
    status: CommonStatusEnum.ENABLE,
  };
}

/** 新增/修改的表单 */
export function useFormSchema(): VbenFormSchema[] {
  return [
    {
      fieldName: 'id',
      component: 'Input',
      dependencies: {
        triggerFields: [''],
        resolve: () => ({ show: false }),
      },
    },
    {
      fieldName: 'category',
      label: '分层分类',
      rules: 'selectRequired',
      component: 'Select',
      componentProps: () => ({
        options: getDictOptions(DICT_TYPE.MODELING_DW_LAYER_CATEGORY, 'string'),
        placeholder: '请选择分层分类',
      }),
    },
    {
      fieldName: 'layerName',
      label: '分层名称',
      rules: 'required',
      component: 'Input',
      componentProps: {
        placeholder: '请输入分层名称',
      },
    },
    {
      fieldName: 'layerCode',
      label: '分层编码',
      rules: 'required',
      component: 'Input',
      componentProps: {
        placeholder: '请输入分层编码，如 ODS、DWD',
      },
    },
    {
      fieldName: 'tablePrefix',
      label: '默认表前缀',
      rules: 'required',
      component: 'Input',
      componentProps: {
        placeholder: '请输入默认表前缀，如 ods_',
      },
    },
    {
      fieldName: 'defaultTableType',
      label: '默认表类型',
      rules: 'selectRequired',
      component: 'Select',
      componentProps: () => ({
        options: getDictOptions(DICT_TYPE.DEFAULT_TABLE_TYPE, 'string'),
        placeholder: '请选择默认表类型',
      }),
    },
    {
      fieldName: 'description',
      label: '说明',
      component: 'TextArea',
      componentProps: {
        placeholder: '请输入说明',
        rows: 3,
      },
    },
    {
      fieldName: 'ownerUserId',
      label: '负责人',
      component: 'ApiSelect',
      componentProps: {
        api: getSimpleUserList,
        labelField: 'nickname',
        valueField: 'id',
        placeholder: '请选择负责人',
        allowClear: true,
      },
    },
    {
      fieldName: 'sortOrder',
      label: '排序',
      rules: 'required',
      component: 'InputNumber',
      componentProps: {
        class: '!w-full',
        min: 0,
        placeholder: '请输入排序',
      },
    },
    {
      fieldName: 'status',
      label: '状态',
      rules: 'required',
      component: 'RadioGroup',
      componentProps: () => ({
        options: getDictOptions(DICT_TYPE.COMMON_STATUS, 'number'),
        buttonStyle: 'solid',
        optionType: 'button',
      }),
    },
    {
      fieldName: 'isBuiltin',
      label: '是否内置',
      component: 'RadioGroup',
      defaultValue: 0,
      componentProps: () => ({
        disabled: true,
        options: getDictOptions(DICT_TYPE.IS_BUILTIN, 'number'),
        buttonStyle: 'solid',
        optionType: 'button',
      }),
      dependencies: {
        triggerFields: ['id'],
        resolve: ({ values }) => ({ show: !!values.id }),
      },
    },
  ];
}
