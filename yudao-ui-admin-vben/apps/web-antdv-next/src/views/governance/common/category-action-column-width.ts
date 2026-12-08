import { preferences } from '@vben/preferences';

/** 详情、修改、新增、删除四项按钮在当前界面语言下的单行列宽。 */
export function getCategoryActionColumnWidth() {
  return preferences.app.locale === 'zh-CN' ? 256 : 292;
}
