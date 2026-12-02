import type { RouteRecordRaw } from 'vue-router';

const routes: RouteRecordRaw[] = [
  {
    path: '/develop/operations/instance/:kind/:origin/:id',
    name: 'DataforgeOpsInstanceDetail',
    component: () => import('#/views/dataforge/ops/alert-detail.vue'),
    meta: {
      activePath: '/develop/operations',
      fullPathKey: true,
      hideInMenu: true,
      title: '运行告警详情',
    },
  },
];

export default routes;
