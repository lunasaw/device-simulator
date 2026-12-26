import Antd from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createMemoryHistory, createRouter } from 'vue-router';
import WorkbenchView from '@/views/workbench/WorkbenchView.vue';
import { createOfflineMockTransport } from '@/api/mock-transport';
import { ds2Client } from '@/api/ds2';
import { useInstanceStore } from '@/stores/instance';
import { useSceneStore } from '@/stores/scene';

const Blank = { template: '<div />' };

function mountWorkbench() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/workbench', component: Blank },
      { path: '/lab', component: Blank },
      { path: '/scenes', component: Blank },
    ],
  });
  const wrapper = mount(WorkbenchView, {
    global: {
      plugins: [Antd, router],
      stubs: { DeviceCreateDrawer: true, PreviewPlayer: true },
    },
  });
  return { wrapper, router };
}

describe('Workbench empty view: v2 mount guard for 立即体验', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    ds2Client.setTransport(createOfflineMockTransport().transport);
  });

  it('console entry (no /sim/v2 mount): shows notice, disables demo/create, never calls demo', async () => {
    const instance = useInstanceStore();
    instance.entryMode = 'console';
    instance.offlineMock = false;
    const scene = useSceneStore();
    const startDemo = vi.spyOn(scene, 'startDemo');

    const { wrapper } = mountWorkbench();
    await flushPromises();

    expect(wrapper.find('[data-testid="workbench-empty-view"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="workbench-v2-unavailable"]').text()).toContain('/sim/v2');
    for (const id of ['workbench-demo-gb', 'workbench-demo-onvif', 'workbench-create-device']) {
      expect(wrapper.find(`[data-testid="${id}"]`).attributes('disabled'), id).toBeDefined();
    }

    await wrapper.find('[data-testid="workbench-demo-gb"]').trigger('click');
    await wrapper.find('[data-testid="workbench-demo-onvif"]').trigger('click');
    await flushPromises();
    expect(startDemo).not.toHaveBeenCalled();
  });

  it.each([
    ['workbench-demo-gb', 'GB28181'],
    ['workbench-demo-onvif', 'ONVIF'],
  ] as const)('v2 entry: no notice, %s starts %s demo and routes to /lab', async (id, protocol) => {
    const instance = useInstanceStore();
    instance.entryMode = 'v2';
    const scene = useSceneStore();
    const startDemo = vi.spyOn(scene, 'startDemo');

    const { wrapper, router } = mountWorkbench();
    await router.push('/workbench');
    await flushPromises();

    expect(wrapper.find('[data-testid="workbench-v2-unavailable"]').exists()).toBe(false);
    const btn = wrapper.find(`[data-testid="${id}"]`);
    expect(btn.attributes('disabled')).toBeUndefined();

    await btn.trigger('click');
    await flushPromises();
    expect(startDemo).toHaveBeenCalledWith(protocol, instance.viewId);
    expect(router.currentRoute.value.path).toBe('/lab');
    expect(router.currentRoute.value.query.labId).toBeTruthy();
  });
});
