import { afterEach, describe, expect, it, vi } from 'vitest';
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter } from 'vue-router';
import Antd from 'ant-design-vue';
import { ds2Client } from '@/api/ds2';
import type { DS2Transport } from '@/api/client';
import type { DS2Device, DS2Template } from '@/api/types';
import { buildConfigureDeviceRequest, loadDeviceConfigDraft } from '@/components/deviceConfigContract';
import { buildCreateDeviceRequest } from '@/components/deviceCreateContract';
import DevicesView from '@/views/devices/DevicesView.vue';
import { useSceneStore } from '@/stores/scene';

const bindings = [
  { peerId: 'A', version: '2022', gbId: '34020000001320000001', credentialRef: 'alias',
    grants: [{ channelId: 'C2', gbId: '34020000001320000002' }], heartbeatSeconds: 22, reconnect: false },
  { peerId: 'B', version: '2016', grants: [] }, { peerId: 'C' },
];
function recorder(id: string): DS2Device {
  const cfg = { name: id, kind: 'NVR', protocols: ['GB28181', 'ONVIF'], profiles: ['S'], uppers: bindings,
    network: { mode: 'SHARED_IP', rtspPort: 15001, discoveryPort: 15002, advertisedIp: '127.0.0.7', transport: 'UDP' } };
  return { saved: cfg, active: cfg, revision: 2, activeRevision: 2, applyState: 'ACTIVE',
    status: { sceneId: 'S', deviceId: id, power: 'OFF', channels: [{ channelId: 'C1' }, { channelId: 'C2' }] } } as unknown as DS2Device;
}
const tpl = { name: 'IPC', templateId: 'ipc', revision: 1, builtIn: true, value: { type: 'DEVICE', kind: 'IPC', defaults: {} } } as DS2Template;

describe('设备编辑按上级保留共享范围与国标身份', () => {
  it('重排和新增时保留混用的版本、凭据、编码、空授权与继承', () => {
    const dev = recorder('D');
    const draft = loadDeviceConfigDraft(dev);
    draft.peerIds = ['B', 'C', 'A', 'D'];
    const request = buildConfigureDeviceRequest(draft, dev, 'LATER');
    expect(request.ok && request.body.patch).toEqual({ uppers: [
      bindings[1], bindings[2], bindings[0], { peerId: 'D', version: '2022' },
    ] });
  });
  it('只改通告不丢其他端口、不重写绑定，留空可恢复继承', () => {
    const dev = recorder('D');
    const draft = loadDeviceConfigDraft(dev);
    expect(draft.advertisedIp).toBe('127.0.0.7');
    draft.advertisedIp = '';
    const request = buildConfigureDeviceRequest(draft, dev, 'NOW');
    expect(request.ok && request.body.patch).toEqual({ network: {
      mode: 'SHARED_IP', rtspPort: 15001, discoveryPort: 15002, transport: 'UDP',
    } });
  });
  it('创建与编辑都拒绝通配通告，显式通告须预览', () => {
    const dev = recorder('D');
    const draft = { ...loadDeviceConfigDraft(dev), advertisedIp: '0.0.0.0' };
    const form = { ...draft, kind: 'IPC' as const, templateId: 'ipc', channelCount: 1, peerIds: [], startNow: false };
    expect(buildConfigureDeviceRequest(draft, dev, 'NOW').ok).toBe(false);
    expect(buildCreateDeviceRequest(form, tpl).ok).toBe(false);
    const request = buildCreateDeviceRequest({ ...form, advertisedIp: '127.0.0.8' }, tpl);
    expect(request.ok && request.needsPlan).toBe(true);
    expect(request.ok && request.body.overrides?.network).toEqual({ mode: 'SHARED_IP', advertisedIp: '127.0.0.8' });
  });
});

enableAutoUnmount(afterEach);
afterEach(() => { ds2Client.setTransport(null); });
async function devices(url: string, stateOnly = false, transport?: DS2Transport) {
  const pinia = createPinia();
  setActivePinia(pinia);
  const store = useSceneStore();
  store.currentSceneId = 'S';
  store.scenes = [{ sceneId: 'S' } as never];
  ds2Client.setTransport(transport ?? (async ({ operation: { operationId } }) => ({
    status: 200, headers: {}, json: operationId === 'device' ? recorder('D2') : { items: operationId === 'devices'
      ? stateOnly ? [{ ...recorder('D2').status, name: 'D2' }] : [recorder('D1'), recorder('D2')] : [] },
  })));
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/devices', component: DevicesView }, { path: '/lab', component: { template: '<div />' } },
  ] });
  await router.push(url);
  const page = mount(DevicesView, { global: { plugins: [pinia, router, Antd], stubs: { PreviewPlayer: true } } });
  await flushPromises();
  return { page, router };
}

describe('设备入口保留用户选择', () => {
  it('刷新选中设备的重连状态，不重发注册或切换通道', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    try {
      const d = recorder('D2');
      const binding = { peerId: 'A', bindingId: 'B1', generation: 2, state: 'REGISTERED' };
      d.active.channels = [{ channelId: 'C2', enabled: true }] as DS2Device['active']['channels'];
      Object.assign(d.status, { power: 'ON', gb: 'READY', network: 'UP', generation: 2, bindings: [binding] });
      const upper = { name: '外部国标平台', source: 'EXTERNAL', role: 'GB_UPPER' };
      const peer = { active: upper, saved: upper, status: { ...upper, peerId: 'A', sceneId: 'S' } };
      const writes: string[] = [];
      const { page } = await devices('/devices?deviceId=D2&channelId=C2', false, async ({ operation }) => {
        if (operation.isWrite) writes.push(operation.operationId);
        const items = operation.operationId === 'devices' ? [structuredClone(d)] : operation.operationId === 'peers' ? [peer] : [];
        return { status: 200, headers: {}, json: operation.operationId === 'device' ? structuredClone(d) : { items } };
      });
      expect(page.text()).toContain('已注册');
      binding.state = 'RECONNECTING';
      await vi.advanceTimersByTimeAsync(5000);
      expect(page.text()).toContain('重连中');
      binding.state = 'REGISTERED';
      await vi.advanceTimersByTimeAsync(5000);
      expect(page.text()).toContain('已注册');
      expect(page.text()).toContain('C2');
      expect(writes).toEqual([]);
    } finally {
      vi.useRealTimers();
    }
  });

  it.each([true, false])('sends registration from the device only when supported (%s)', async available => {
    const d = recorder('D2');
    const bound = { bindingId: 'B1', peerId: 'A', generation: 2, state: 'MANUAL_OFF', sharedChannels: [{ channelId: 'C2' }] };
    d.active.channels = [{ channelId: 'C2', enabled: true }] as DS2Device['active']['channels'];
    Object.assign(d.status, { power: 'ON', gb: 'READY', network: 'UP', generation: 2, bindings: [bound] });
    const upper = { name: '外部国标平台', source: 'EXTERNAL', role: 'GB_UPPER' };
    const peer = { active: upper, saved: upper, status: { ...upper, peerId: 'A', sceneId: 'S' } };
    const writes: Array<{ url: string; body: unknown }> = [];
    const { page } = await devices('/devices?deviceId=D2', false, async ({ operation: { operationId }, url, bodyText }) => {
      if (operationId === 'registration') {
        writes.push({ url, body: JSON.parse(bodyText!) });
        Object.assign(bound, { state: 'REGISTERED', lastAckAt: '2026-12-27T12:00:00Z', heartbeat: 'FRESH' });
        return { status: 202, headers: {}, json: { operationId: 'Q1', state: 'ACCEPTED' } };
      }
      if (operationId === 'operation') return { status: 200, headers: {}, json: { operationId: 'Q1', state: 'SUCCEEDED' } };
      const items = operationId === 'devices' ? [structuredClone(d)] : operationId === 'peers' ? [peer]
        : operationId === 'capabilities' ? [{ action: 'registration', available }] : [];
      return { status: 200, headers: {}, json: { items } };
    });
    expect(page.text()).toContain('外部国标平台');
    expect(page.text()).toContain('未注册');
    await page.findAll('button').find(b => b.text().includes('发送注册'))!.trigger('click');
    await flushPromises();
    expect(writes).toHaveLength(available ? 1 : 0);
    if (available) {
      expect(writes[0].url).toContain('/scenes/S/devices/D2/');
      expect(writes[0].url).toContain('/B1/');
      expect(writes[0].body).toEqual({ action: 'REGISTER' });
      expect(page.text()).toContain('已注册');
    } else {
      expect(page.text()).toContain('未注册');
    }
  });
  it('明确链接保留设备、通道、协议和对端', async () => {
    const { page, router } = await devices('/devices?deviceId=D2&channelId=C2&protocol=GB28181&peerId=A&role=GB_DEVICE');
    await page.findAll('button').find(b => b.text().includes('协议调试'))!.trigger('click');
    await flushPromises();
    expect(router.currentRoute.value.query).toMatchObject({
      deviceId: 'D2', channelId: 'C2', protocol: 'GB28181', peerId: 'A', role: 'GB_DEVICE',
    });
  });
  it.each(['/devices', '/devices?deviceId=missing'])('%s 不替用户选第一台或首通道', async url => {
    const { page, router } = await devices(url);
    expect(page.find('[data-testid="open-device-config-btn"]').exists()).toBe(false);
    await page.get('[data-testid="device-tree-item-D2"]').trigger('click');
    await page.findAll('button').find(b => b.text().includes('协议调试'))!.trigger('click');
    await flushPromises();
    expect(router.currentRoute.value.query).toMatchObject({ deviceId: 'D2', openModal: '1' });
    expect(router.currentRoute.value.query.channelId).toBeUndefined();
  });
});

it('rc.4 设备状态列表下直接定位需要读取指定设备配置', async () => {
  const { page, router } = await devices('/devices?deviceId=D2&channelId=C2&protocol=ONVIF', true);
  expect(page.find('[data-testid="open-device-config-btn"]').exists()).toBe(true);
  await page.findAll('button').find(b => b.text().includes('协议调试'))!.trigger('click');
  await flushPromises();
  expect(router.currentRoute.value.query).toMatchObject({ deviceId: 'D2', channelId: 'C2', protocol: 'ONVIF', role: 'ONVIF_DEVICE' });
});
