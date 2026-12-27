import Antd, { message } from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter } from 'vue-router';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { defineComponent, h } from 'vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import { DS2ApiError, type DS2Transport } from '@/api/client';
import { createOfflineMockTransport } from '@/api/mock-transport';
import type { DS2Device, DS2Peer, DS2Template } from '@/api/types';
import DeviceCreateDrawer from '@/components/DeviceCreateDrawer.vue';
import TemplateManagerDrawer from '@/components/TemplateManagerDrawer.vue';
import {
  buildCreateDeviceRequest,
  isDeviceTemplate,
  pickDefaultDeviceTemplate,
  readPeerId,
  readTemplateDefaults,
  type DeviceCreateFormState,
} from '@/components/deviceCreateContract';
import DevicesView from '@/views/devices/DevicesView.vue';
import { useSceneStore } from '@/stores/scene';

function makeTpl(
  templateId: string,
  kind: 'IPC' | 'NVR',
  channelCount = 1,
  builtIn = true,
  caps: string[] = ['AUDIO', 'EVENTS', 'REPLAY', 'PTZ'],
  profiles: string[] = ['S'],
  protocols: string[] = ['GB28181', 'ONVIF'],
): DS2Template {
  return {
    templateId,
    name: templateId,
    revision: 1,
    builtIn,
    value: {
      type: 'DEVICE',
      kind,
      channelCount,
      defaults: {
        name: templateId,
        autoStart: false,
        protocols,
        profiles,
        channels: Array.from({ length: channelCount }, (_, i) => ({
          channelId: `C${i + 1}`,
          name: `通道 ${i + 1}`,
          enabled: true,
          source: { type: 'BUILTIN' },
          capabilities: caps,
        })),
      },
    },
  };
}

function baseForm(overrides: Partial<DeviceCreateFormState> = {}): DeviceCreateFormState {
  return {
    templateId: 'ptz',
    name: 'Skydive测试设备',
    kind: 'IPC',
    enableGb: true,
    enableOnvif: true,
    peerIds: [],
    channelCount: 1,
    networkMode: 'SHARED_IP',
    bindIp: '',
    listenerId: '',
    sipPort: undefined,
    soapPort: undefined,
    gbVersion: '2016',
    onvifProfiles: ['S'],
    startNow: true,
    ...overrides,
  };
}

function makeRouter() {
  const Empty = defineComponent({ render: () => h('div') });
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: Empty },
      { path: '/devices', component: Empty },
      { path: '/scenes', component: Empty },
      { path: '/lab', component: Empty },
    ],
  });
}

function bodyEl<T extends Element = HTMLElement>(sel: string): T | null {
  return document.body.querySelector<T>(sel);
}

async function mountDrawer(sceneId: string) {
  const router = makeRouter();
  await router.push('/devices');
  const wrapper = mount(DeviceCreateDrawer, {
    props: { open: false, sceneId },
    global: { plugins: [Antd, router] },
    attachTo: document.body,
  });
  await wrapper.setProps({ open: true });
  await flushPromises();
  return { wrapper, router };
}

async function waitForAsyncOp() {
  await flushPromises();
  await new Promise((r) => setTimeout(r, 150));
  await flushPromises();
}

describe('deviceCreateContract (pure OpenAPI alignment)', () => {
  it('matches the active SIP transport of each selected upper', () => {
    const current = { revision: 1, activeRevision: 1, applyState: 'ACTIVE' };
    const peers: DS2Peer[] = [
      { ...current, status: { peerId: 'remote' }, active: { transport: 'TCP' }, saved: { transport: 'TCP' } },
      { ...current, status: { peerId: 'local' }, active: { network: { transport: 'TCP' } }, saved: {} },
      { ...current, status: { peerId: 'udp' }, active: { transport: 'UDP' }, saved: { transport: 'TCP' }, revision: 2 },
    ];
    const result = buildCreateDeviceRequest(baseForm({ peerIds: ['remote', 'local', 'udp'] }), makeTpl('ptz', 'IPC'), peers);
    expect(result.ok).toBe(true);
    if (result.ok) {
      expect(result.body.overrides?.uppers?.map(u => u.transport)).toEqual(['TCP', 'TCP', undefined]);
    }
  });

  it('filters DEVICE templates strictly by value.type and reads defaults & status.peerId', () => {
    const ptz = makeTpl('ptz', 'IPC');
    const mobile = makeTpl('mobile', 'IPC', 1, true, ['PTZ', 'POSITION']);
    const track: DS2Template = { templateId: 'route-patrol', name: 'route', revision: 1, builtIn: true, value: { type: 'TRACK', track: {} } };
    expect(isDeviceTemplate(ptz)).toBe(true);
    expect(isDeviceTemplate(track)).toBe(false);
    expect(pickDefaultDeviceTemplate([mobile, ptz])?.templateId).toBe('ptz');
    expect(readTemplateDefaults(mobile)).toMatchObject({ kind: 'IPC', channelCount: 1, protocols: ['GB28181', 'ONVIF'], profiles: ['S'] });
    expect(readTemplateDefaults(mobile).capabilities).toContain('POSITION');

    const realPeer: DS2Peer = {
      revision: 1,
      activeRevision: 1,
      applyState: 'ACTIVE',
      saved: { name: '上级甲', source: 'LOCAL', role: 'GB_UPPER' },
      active: { name: '上级甲', source: 'LOCAL', role: 'GB_UPPER' },
      status: { peerId: 'P9', source: 'LOCAL', role: 'GB_UPPER', state: 'READY' },
    };
    expect(readPeerId(realPeer)).toBe('P9');
  });

  it('builds minimal DS2CreateDevice for default built-in ptz (no uppers, no network, no PREVIEW)', () => {
    const res = buildCreateDeviceRequest(baseForm(), makeTpl('ptz', 'IPC'));
    expect(res).toEqual({
      ok: true,
      needsPlan: false,
      body: {
        templateId: 'ptz',
        templateRevision: 1,
        overrides: { name: 'Skydive测试设备' },
        startNow: true,
      },
    });
  });

  it('omits overrides completely when nothing differs from template defaults (minProperties: 1)', () => {
    const res = buildCreateDeviceRequest(baseForm({ name: '   ' }), makeTpl('ptz', 'IPC'));
    expect(res).toEqual({
      ok: true,
      needsPlan: false,
      body: {
        templateId: 'ptz',
        templateRevision: 1,
        startNow: true,
      },
    });
  });

  it('maps protocol/profile overrides, NVR channelCount, upper peer version, and custom templates correctly', () => {
    const nvr = buildCreateDeviceRequest(
      baseForm({
        templateId: 'nvr-16',
        kind: 'NVR',
        channelCount: 8,
        enableGb: true,
        enableOnvif: true,
        onvifProfiles: ['S', 'G'],
        peerIds: ['P1', 'P1'],
        gbVersion: '2022',
      }),
      makeTpl('nvr-16', 'NVR', 16),
    );
    expect(nvr.ok).toBe(true);
    if (nvr.ok) {
      expect(nvr.needsPlan).toBe(true);
      expect(nvr.body).toEqual({
        templateId: 'nvr-16',
        templateRevision: 1,
        channelCount: 8,
        overrides: {
          name: 'Skydive测试设备',
          profiles: ['S', 'G'],
          uppers: [{ peerId: 'P1', version: '2022' }],
        },
        startNow: true,
      });
    }

    const gbOnly = buildCreateDeviceRequest(baseForm({ enableOnvif: false, onvifProfiles: [] }), makeTpl('ptz', 'IPC'));
    expect(gbOnly.ok && gbOnly.body.overrides).toEqual({ name: 'Skydive测试设备', protocols: ['GB28181'] });

    const onvifOnly = buildCreateDeviceRequest(baseForm({ enableGb: false, peerIds: ['P1'] }), makeTpl('ptz', 'IPC'));
    expect(onvifOnly.ok && onvifOnly.body.overrides).toEqual({ name: 'Skydive测试设备', protocols: ['ONVIF'] });

    const customTpl = buildCreateDeviceRequest(baseForm({ name: '' }), makeTpl('T1', 'IPC', 1, false));
    expect(customTpl.ok && customTpl.needsPlan).toBe(true);
  });

  it('builds DS2Network variants without onvifPort and rejects invalid combinations', () => {
    const shared = buildCreateDeviceRequest(
      baseForm({ sipPort: 5070, soapPort: 8070 }),
      makeTpl('ptz', 'IPC'),
    );
    expect(shared.ok).toBe(true);
    if (shared.ok) {
      expect(shared.needsPlan).toBe(true);
      expect(shared.body.overrides?.network).toEqual({ mode: 'SHARED_IP', sipPort: 5070, soapPort: 8070 });
      expect(shared.body.overrides?.network).not.toHaveProperty('onvifPort');
    }

    expect(buildCreateDeviceRequest(baseForm({ networkMode: 'DEDICATED_IP', bindIp: '' }), makeTpl('ptz', 'IPC')).ok).toBe(false);
    expect(buildCreateDeviceRequest(baseForm({ networkMode: 'SHARED_LISTENER', listenerId: '' }), makeTpl('ptz', 'IPC')).ok).toBe(false);
    const listener = buildCreateDeviceRequest(
      baseForm({ networkMode: 'SHARED_LISTENER', listenerId: 'listener-1' }),
      makeTpl('ptz', 'IPC'),
    );
    expect(listener.ok && listener.body.overrides?.network).toEqual({ mode: 'SHARED_LISTENER', listenerId: 'listener-1' });
    expect(buildCreateDeviceRequest(baseForm({ enableOnvif: true, onvifProfiles: [] }), makeTpl('ptz', 'IPC')).ok).toBe(false);
    expect(buildCreateDeviceRequest(baseForm({ name: 'x' }), undefined).ok).toBe(false);
  });
});

describe('Strict offline mock contract enforcement', () => {
  let mock: ReturnType<typeof createOfflineMockTransport>;

  beforeEach(() => {
    setActivePinia(createPinia());
    mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
  });

  it('rejects templates query param kind=DEVICE and accepts type=DEVICE', async () => {
    await expect(
      ds2Api.templates({ query: { kind: 'DEVICE' } }),
    ).rejects.toMatchObject({ status: 400 });

    const res = await ds2Api.templates<{ items: DS2Template[] }>({ query: { type: 'DEVICE' } });
    expect(res.items.map((t) => t.templateId)).toEqual(['fixed', 'ptz', 'mobile', 'nvr-4', 'nvr-8', 'nvr-16']);
    expect(res.items.every((t) => t.value.type === 'DEVICE')).toBe(true);
  });

  it('rejects legacy flat createDevice body, missing X-DS-Mode, empty overrides, and missing X-DS-Plan', async () => {
    await expect(
      ds2Client.invoke('createDevice', {
        pathParams: { sceneId: 'scene-empty' },
        body: { templateId: 'ptz', startNow: true },
      }),
    ).rejects.toMatchObject({ status: 428 });

    await expect(
      ds2Client.invoke('createDevice', {
        pathParams: { sceneId: 'scene-empty' },
        mode: 'EXECUTE',
        body: { templateId: 'tpl-ptz', name: 'x', kind: 'PTZ_DOME', profiles: { gb28181: '2016', onvif: ['S'] } },
      }),
    ).rejects.toMatchObject({ status: 400 });

    await expect(
      ds2Client.invoke('createDevice', {
        pathParams: { sceneId: 'scene-empty' },
        mode: 'EXECUTE',
        body: { templateId: 'ptz', overrides: {} },
      }),
    ).rejects.toMatchObject({ status: 400 });

    await expect(
      ds2Client.invoke('createDevice', {
        pathParams: { sceneId: 'scene-empty' },
        mode: 'EXECUTE',
        body: { templateId: 'ptz', overrides: { kind: 'PTZ_DOME' } },
      }),
    ).rejects.toMatchObject({ status: 400 });

    await expect(
      ds2Client.invoke('createDevice', {
        pathParams: { sceneId: 'scene-empty' },
        mode: 'EXECUTE',
        body: { templateId: 'ptz', overrides: { network: { mode: 'SHARED_IP', onvifPort: 8000 } } },
      }),
    ).rejects.toMatchObject({ status: 400 });

    await expect(
      ds2Client.invoke('createDevice', {
        pathParams: { sceneId: 'scene-empty' },
        mode: 'EXECUTE',
        body: { templateId: 'ptz', overrides: { uppers: [] } },
      }),
    ).rejects.toMatchObject({ status: 428 });
  });
});

describe('DeviceCreateDrawer, TemplateManagerDrawer & DevicesView contract integration', () => {
  let mock: ReturnType<typeof createOfflineMockTransport>;

  beforeEach(() => {
    setActivePinia(createPinia());
    mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
  });

  afterEach(async () => {
    message.destroy();
    await flushPromises();
    document.body.innerHTML = '';
  });

  it('fetches templates with type=DEVICE, reads status.peerId, runs PREVIEW then EXECUTE with X-DS-Plan', async () => {
    const custom: DS2Transport = async (req) => {
      if (req.operation.operationId === 'peers') {
        return {
          status: 200,
          headers: { 'content-type': 'application/json' },
          json: {
            items: [
              {
                revision: 1,
                activeRevision: 1,
                applyState: 'ACTIVE',
                saved: { name: '本地测试上级', source: 'LOCAL', role: 'GB_UPPER' },
                active: { name: '本地测试上级', source: 'LOCAL', role: 'GB_UPPER' },
                status: { peerId: 'P9', source: 'LOCAL', role: 'GB_UPPER', state: 'READY' },
              },
            ],
          },
        };
      }
      return mock.transport(req);
    };
    ds2Client.setTransport(custom);

    const { wrapper } = await mountDrawer('scene-empty');
    const tplReq = mock.requestLog.find((r) => r.operationId === 'templates');
    expect(tplReq?.url).toContain('type=DEVICE');
    expect(tplReq?.url).not.toContain('kind=');

    const input = bodyEl<HTMLInputElement>('[data-testid="create-device-name"]')!;
    input.value = 'Skydive测试设备';
    input.dispatchEvent(new Event('input'));
    await flushPromises();

    bodyEl<HTMLButtonElement>('[data-testid="create-device-submit"]')!.click();
    await waitForAsyncOp();

    const createCalls = mock.requestLog.filter((r) => r.operationId === 'createDevice');
    expect(createCalls.map((c) => c.headers['X-DS-Mode'])).toEqual(['PREVIEW', 'EXECUTE']);
    expect(createCalls[1].headers['X-DS-Plan']).toBeTruthy();
    expect(createCalls[1].body).toEqual({
      templateId: 'ptz',
      templateRevision: 1,
      overrides: {
        name: 'Skydive测试设备',
        uppers: [{ peerId: 'P9', version: '2016' }],
      },
      startNow: true,
    });
    expect(wrapper.emitted('update:open')?.at(-1)).toEqual([false]);
    wrapper.unmount();
  });

  it('blocks EXECUTE and shows inline error when PREVIEW returns executable=false', async () => {
    const blocked: DS2Transport = async (req) => {
      if (req.operation.operationId === 'peers') {
        return {
          status: 200,
          headers: { 'content-type': 'application/json' },
          json: {
            items: [
              {
                revision: 1,
                activeRevision: 1,
                applyState: 'ACTIVE',
                saved: { name: '本地测试上级', source: 'LOCAL', role: 'GB_UPPER' },
                active: { name: '本地测试上级', source: 'LOCAL', role: 'GB_UPPER' },
                status: { peerId: 'P9', source: 'LOCAL', role: 'GB_UPPER', state: 'READY' },
              },
            ],
          },
        };
      }
      if (req.operation.operationId === 'createDevice' && req.headers['X-DS-Mode'] === 'PREVIEW') {
        return {
          status: 200,
          headers: { 'content-type': 'application/json' },
          json: {
            runId: 'run-1',
            planId: 'plan-bad',
            expiresAt: '2026-12-26T01:00:00Z',
            executable: false,
            action: 'createDevice',
            targets: [],
            sessions: [],
            changes: [],
            issues: [{ code: 'PORT_IN_USE', message: 'SIP 端口 5070 冲突', field: '/overrides/network/sipPort' }],
            warnings: [],
            requiresRestart: false,
            requiresConfirmation: false,
          },
        };
      }
      return mock.transport(req);
    };
    ds2Client.setTransport(blocked);

    const { wrapper } = await mountDrawer('scene-empty');
    bodyEl<HTMLButtonElement>('[data-testid="create-device-submit"]')!.click();
    await waitForAsyncOp();

    expect(mock.requestLog.filter((r) => r.operationId === 'createDevice')).toHaveLength(0);
    expect(bodyEl('[data-testid="create-device-error"]')?.textContent).toContain('SIP 端口 5070 冲突');
    expect(bodyEl('[data-testid="create-device-sip-port"]')).toBeTruthy();
    expect(wrapper.emitted('update:open')).toBeUndefined();
    wrapper.unmount();
  });

  it('shows template load error and disables submit instead of falling back to tpl-ptz', async () => {
    const failingTpl: DS2Transport = async (req) => {
      if (req.operation.operationId === 'templates') {
        throw new DS2ApiError(500, '模板服务不可用');
      }
      return mock.transport(req);
    };
    ds2Client.setTransport(failingTpl);

    const { wrapper } = await mountDrawer('scene-empty');
    expect(bodyEl('[data-testid="create-device-meta-error"]')?.textContent).toContain('模板服务不可用');
    expect(bodyEl<HTMLButtonElement>('[data-testid="create-device-submit"]')!.disabled).toBe(true);
    wrapper.unmount();
  });

  it('TemplateManagerDrawer queries type=DEVICE instead of kind=DEVICE', async () => {
    const wrapper = mount(TemplateManagerDrawer, {
      props: { open: false, kind: 'DEVICE' },
      global: { plugins: [Antd] },
      attachTo: document.body,
    });
    await wrapper.setProps({ open: true });
    await flushPromises();
    const tplReq = mock.requestLog.find((r) => r.operationId === 'templates');
    expect(tplReq?.url).toContain('type=DEVICE');
    expect(tplReq?.url).not.toContain('kind=');
    wrapper.unmount();
  });

  it('DevicesView displays a real-contract created device (status.deviceId, power=ON, kind=IPC) and restarts by status.deviceId', async () => {
    const contractDevice = {
      saved: {
        name: 'Skydive测试设备',
        kind: 'IPC',
        identity: { serial: 'SN-D1', gbId: '34020000001320000001' },
        network: { mode: 'SHARED_IP', bindIp: '127.0.0.1' },
        protocols: ['GB28181', 'ONVIF'],
        profiles: ['S'],
        uppers: [],
        channels: [{ channelId: 'C1', name: '主通道', source: 'BUILTIN', capabilities: ['PTZ'] }],
      },
      active: {
        name: 'Skydive测试设备',
        kind: 'IPC',
        identity: { serial: 'SN-D1', gbId: '34020000001320000001' },
        network: { mode: 'SHARED_IP', bindIp: '127.0.0.1' },
        protocols: ['GB28181', 'ONVIF'],
        profiles: ['S'],
        uppers: [],
        channels: [{ channelId: 'C1', name: '主通道', source: 'BUILTIN', capabilities: ['PTZ'] }],
      },
      status: {
        deviceId: 'D1',
        sceneId: 'S1',
        power: 'ON',
        gb: 'READY',
        onvif: 'READY',
        bindings: [],
        channels: [{ channelId: 'C1', name: '主通道', source: 'BUILTIN', online: true, capabilities: ['PTZ'], activeStreams: 0, recording: false }],
      },
      revision: 1,
      activeRevision: 1,
      applyState: 'ACTIVE',
    } as unknown as DS2Device;

    const calls: Array<{ op: string; url: string }> = [];
    ds2Client.setTransport(async (req) => {
      calls.push({ op: req.operation.operationId, url: req.url });
      switch (req.operation.operationId) {
        case 'workspace':
          return { status: 200, headers: {}, json: { scene: { sceneId: 'S1', name: '默认场景', revision: 1, autoStart: false, demo: false, state: 'STOPPED', deviceCount: 1, peerCount: 0 }, configured: 1, running: 1, offline: 0, alerts: [], recentOperationIds: [], activeStreams: 0 } };
        case 'devices':
          return { status: 200, headers: {}, json: { items: [contractDevice] } };
        case 'groups':
        case 'peers':
        case 'faults':
          return { status: 200, headers: {}, json: { items: [] } };
        case 'power':
          return { status: 200, headers: {}, json: { runId: 'r1', operationId: 'op-p', requestId: 'req-p', action: 'power', state: 'SUCCEEDED', effect: 'APPLIED', acceptedAt: '2026-12-26T00:00:00Z', targets: [], stages: [], results: [] } };
        default:
          return { status: 200, headers: {}, json: {} };
      }
    });

    const sceneStore = useSceneStore();
    sceneStore.scenes = [{ sceneId: 'S1', name: '默认场景', revision: 1, autoStart: false, demo: false, state: 'STOPPED', deviceCount: 1, peerCount: 0 }];
    sceneStore.currentSceneId = 'S1';

    const router = makeRouter();
    await router.push('/devices');
    const wrapper = mount(DevicesView, { global: { plugins: [Antd, router], stubs: { PreviewPlayer: true } } });
    await flushPromises();

    expect(wrapper.find('[data-testid="device-tree-item-D1"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="device-power-tag"]').text()).toBe('运行中');

    const restartBtn = wrapper.findAll('button').find((b) => b.text().includes('重启设备'));
    expect(restartBtn).toBeTruthy();
    await restartBtn!.trigger('click');
    await flushPromises();

    const powerCall = calls.find((c) => c.op === 'power');
    expect(powerCall?.url).toContain('/scenes/S1/devices/D1/power');
    wrapper.unmount();
  });
});
