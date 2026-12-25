import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router';
import AppLayout from '@/layouts/AppLayout.vue';

export const NAV_ITEMS = [
  { key: 'workbench', path: '/workbench', title: '工作台', icon: 'LayoutDashboard' },
  { key: 'devices', path: '/devices', title: '模拟设备', icon: 'Video' },
  { key: 'peers', path: '/peers', title: '测试端', icon: 'Network' },
  { key: 'lab', path: '/lab', title: '协议实验室', icon: 'FlaskConical' },
  { key: 'test-center', path: '/test-center', title: '测试中心', icon: 'Gauge' },
  { key: 'scenes', path: '/scenes', title: '场景管理', icon: 'Layers' },
  { key: 'runtime', path: '/runtime', title: '运行中心', icon: 'Activity' },
  { key: 'settings', path: '/settings', title: '系统设置', icon: 'Settings' },
] as const;

const routes: RouteRecordRaw[] = [
  {
    path: '/',
    component: AppLayout,
    redirect: '/workbench',
    children: [
      {
        path: 'workbench',
        name: 'workbench',
        meta: { title: '工作台' },
        component: () => import('@/views/workbench/WorkbenchView.vue'),
      },
      {
        path: 'devices',
        name: 'devices',
        meta: { title: '模拟设备' },
        component: () => import('@/views/devices/DevicesView.vue'),
      },
      {
        path: 'peers',
        name: 'peers',
        meta: { title: '测试端' },
        component: () => import('@/views/peers/PeersView.vue'),
      },
      {
        path: 'lab',
        name: 'lab',
        meta: { title: '协议实验室' },
        component: () => import('@/views/lab/ProtocolLabView.vue'),
      },
      {
        path: 'test-center',
        name: 'test-center',
        meta: { title: '测试中心' },
        component: () => import('@/views/test-center/TestCenterView.vue'),
      },
      {
        path: 'scenes',
        name: 'scenes',
        meta: { title: '场景管理' },
        component: () => import('@/views/scenes/ScenesView.vue'),
      },
      {
        path: 'runtime',
        name: 'runtime',
        meta: { title: '运行中心' },
        component: () => import('@/views/runtime/RuntimeView.vue'),
      },
      {
        path: 'settings',
        name: 'settings',
        meta: { title: '系统设置' },
        component: () => import('@/views/settings/SettingsView.vue'),
      },
    ],
  },
  {
    path: '/:pathMatch(.*)*',
    redirect: '/workbench',
  },
];

export const router = createRouter({
  history: createWebHistory(),
  routes,
});
