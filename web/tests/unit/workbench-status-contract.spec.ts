import Antd from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createMemoryHistory, createRouter } from 'vue-router';
import { ds2Client } from '@/api/ds2';
import type { DS2Device, DS2Workspace } from '@/api/types';
import { useInstanceStore } from '@/stores/instance';
import { useSceneStore } from '@/stores/scene';
import { useWorkspaceStore } from '@/stores/workspace';
import WorkbenchView from '@/views/workbench/WorkbenchView.vue';

const Blank = { template: '<div />' };

const PreviewPlayerStub = {
  name: 'PreviewPlayer',
  props: ['sceneId', 'deviceId', 'deviceName', 'channelId', 'channelName', 'mode', 'online', 'autoPlay', 'compact'],
  template:
    '<div data-testid="preview-stub" :data-device-id="deviceId" :data-channel-id="channelId" :data-channel-name="channelName" :data-online="String(online)" :data-autoplay="String(autoPlay)" />',
};

// Matches real Java DeviceService.toDeviceView() & docs/contracts/product-v1/models.py:
// no top-level deviceId, power=ON|OFF|STARTING|STOPPING|LOST|FAILED, status.bindings, status.onvif,
// per-channel activeStreams (no top-level status.activeStreams, no channel.name inside status.channels).
function makeContractDevice(overrides: {
  deviceId: string;
  name: string;
  power: string;
  onvif?: string;
  channelOnline?: boolean;
  channelStreams?: number;
  bindings?: Array<Record<string, unknown>>;
}): DS2Device {
  return {
    saved: {
      name: overrides.name,
      kind: 'IPC',
      identity: { gbId: '34020000001320000001' },
      network: { bindIp: '127.0.0.1', sipPort: 5060 },
      protocols: ['GB28181', 'ONVIF'],
      uppers: [],
      profiles: ['S'],
      channels: [{ channelId: 'C1', name: '主通道', source: 'BUILTIN' }],
      media: {},
      archive: {},
      clock: {},
      alarmRules: [],
      faultRules: [],
      groupIds: [],
      autoStart: true,
    },
    active: {
      name: overrides.name,
      kind: 'IPC',
      identity: { gbId: '34020000001320000001' },
      network: { bindIp: '127.0.0.1', sipPort: 5060 },
      protocols: ['GB28181', 'ONVIF'],
      uppers: [],
      profiles: ['S'],
      channels: [{ channelId: 'C1', name: '主通道', source: 'BUILTIN' }],
      media: {},
      archive: {},
      clock: {},
      alarmRules: [],
      faultRules: [],
      groupIds: [],
      autoStart: true,
    },
    status: {
      deviceId: overrides.deviceId,
      sceneId: 'S2',
      generation: 1,
      name: overrides.name,
      kind: 'IPC',
      power: overrides.power,
      network: 'UP',
      uptimeMs: overrides.power === 'ON' ? 12_000 : 0,
      gb: overrides.power === 'ON' ? 'READY' : 'STOPPED',
      onvif: overrides.onvif ?? (overrides.power === 'ON' ? 'READY' : 'STOPPED'),
      bindings: (overrides.bindings ?? []) as DS2Device['status']['uppers'],
      channels: [
        {
          channelId: 'C1',
          source: 'BUILTIN',
          online: overrides.channelOnline ?? overrides.power === 'ON',
          capabilities: ['PTZ'],
          activeStreams: overrides.channelStreams ?? 0,
          recording: false,
        },
      ],
      faultIds: [],
      sessionIds: [],
    },
    revision: 1,
    activeRevision: 1,
    applyState: 'ACTIVE',
  };
}

function mountWorkbenchWithData(
  devices: DS2Device[],
  workspaceOverride?: Partial<DS2Workspace>,
  viewPref: 'auto' | 'card' | 'list' = 'auto',
) {
  const sceneStore = useSceneStore();
  const instanceStore = useInstanceStore();
  const workspaceStore = useWorkspaceStore();
  instanceStore.entryMode = 'v2';
  sceneStore.scenes = [
    {
      sceneId: 'S2',
      name: '快速体验 · GB28181',
      revision: 1,
      autoStart: false,
      demo: true,
      state: 'RUNNING',
      deviceCount: devices.length,
      peerCount: 1,
    },
  ];
  sceneStore.currentSceneId = 'S2';
  sceneStore.setViewPref(viewPref, 'S2');

  const running = devices.filter((d) => d.status.power === 'ON' || d.status.power === 'RUNNING').length;
  const activeStreams = devices.reduce(
    (sum, d) =>
      sum +
      (typeof d.status.activeStreams === 'number'
        ? d.status.activeStreams
        : (d.status.channels || []).reduce((cs, ch) => cs + (ch.activeStreams || 0), 0)),
    0,
  );
  const ws: DS2Workspace = {
    scene: sceneStore.scenes[0],
    configured: devices.length,
    running,
    offline: Math.max(0, devices.length - running),
    alerts: [],
    recentOperationIds: [],
    activeStreams,
    ...workspaceOverride,
  };

  vi.spyOn(workspaceStore, 'refresh').mockImplementation(async () => {
    workspaceStore.workspace = ws;
    workspaceStore.devices = devices;
    workspaceStore.groups = [];
  });

  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/workbench', component: Blank },
      { path: '/lab', component: Blank },
      { path: '/devices', component: Blank },
    ],
  });

  const wrapper = mount(WorkbenchView, {
    global: {
      plugins: [Antd, router],
      stubs: { DeviceCreateDrawer: true, PreviewPlayer: PreviewPlayerStub },
    },
  });

  return { wrapper, router, workspaceStore };
}

describe('WorkbenchView DS2 contract status mapping', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.restoreAllMocks();
  });

  it('single-device view maps power=ON, status.deviceId, status.bindings, status.onvif and channel streams consistently', async () => {
    const dev = makeContractDevice({
      deviceId: 'D1',
      name: '演示国标球机',
      power: 'ON',
      onvif: 'READY',
      channelStreams: 2,
      bindings: [
        {
          bindingId: 'B1',
          peerId: 'P1',
          state: 'REJECTED',
          issue: { message: '密码错误' },
        },
      ],
    });
    const execSpy = vi.spyOn(ds2Client, 'executeAndWait').mockResolvedValue({
      operationId: 'op-1',
      state: 'SUCCEEDED',
      action: 'power',
    } as never);

    const { wrapper, router } = mountWorkbenchWithData([dev]);
    await router.push('/workbench');
    await flushPromises();

    // Header and card agree on running state
    expect(wrapper.text()).toContain('运行中 1');
    expect(wrapper.text()).toContain('活跃出流 2 路');
    expect(wrapper.find('[data-testid="workbench-single-power-tag"]').text()).toBe('运行中');
    expect(wrapper.text()).toContain('运行中 · P1鉴权失败 · ONVIF 就绪 · 出流 2 路');

    // PreviewPlayer receives resolved contract deviceId, channel name and online=true
    const preview = wrapper.find('[data-testid="preview-stub"]');
    expect(preview.attributes('data-device-id')).toBe('D1');
    expect(preview.attributes('data-channel-id')).toBe('C1');
    expect(preview.attributes('data-channel-name')).toBe('主通道');
    expect(preview.attributes('data-online')).toBe('true');
    expect(preview.attributes('data-autoplay')).toBe('true');

    // Power button shows 关机 and sends STOP with status.deviceId (D1)
    const powerBtn = wrapper.find('[data-testid="workbench-single-power-btn"]');
    expect(powerBtn.text()).toContain('关机');
    await powerBtn.trigger('click');
    await flushPromises();
    expect(execSpy).toHaveBeenCalledWith('power', {
      pathParams: { sceneId: 'S2', deviceId: 'D1' },
      body: { action: 'STOP' },
    });

    // Retry registration uses status.deviceId (D1) and bindingId (B1)
    const retryBtn = wrapper.findAll('button').find((b) => b.text().replace(/\s+/g, '') === '重试注册');
    expect(retryBtn).toBeDefined();
    await retryBtn!.trigger('click');
    await flushPromises();
    expect(execSpy).toHaveBeenCalledWith('registration', {
      pathParams: { sceneId: 'S2', deviceId: 'D1', bindingId: 'B1' },
      body: { action: 'REGISTER' },
    });

    // Lab jump passes resolved deviceId=D1
    const labBtn = wrapper.findAll('button').find((b) => b.text().includes('进入协议调试'));
    await labBtn!.trigger('click');
    await flushPromises();
    expect(router.currentRoute.value.path).toBe('/lab');
    expect(router.currentRoute.value.query).toEqual({ deviceId: 'D1', channelId: 'C1' });
  });

  it('keeps preview offline when device is ON but its channel is offline', async () => {
    const dev = makeContractDevice({
      deviceId: 'D2',
      name: '通道离线球机',
      power: 'ON',
      channelOnline: false,
    });
    const { wrapper, router } = mountWorkbenchWithData([dev]);
    await router.push('/workbench');
    await flushPromises();

    expect(wrapper.find('[data-testid="workbench-single-power-tag"]').text()).toBe('运行中');
    const preview = wrapper.find('[data-testid="preview-stub"]');
    expect(preview.attributes('data-online')).toBe('false');
    expect(preview.attributes('data-autoplay')).toBe('false');
  });

  it('card view distinguishes ON, OFF, STARTING, STOPPING, LOST, FAILED and filters by status/status.deviceId', async () => {
    const devices = [
      makeContractDevice({ deviceId: 'D-ON', name: '开机设备', power: 'ON' }),
      makeContractDevice({ deviceId: 'D-OFF', name: '关机设备', power: 'OFF' }),
      makeContractDevice({ deviceId: 'D-START', name: '启动中设备', power: 'STARTING' }),
      makeContractDevice({ deviceId: 'D-STOP', name: '停止中设备', power: 'STOPPING' }),
      makeContractDevice({ deviceId: 'D-LOST', name: '失联设备', power: 'LOST' }),
      makeContractDevice({ deviceId: 'D-FAIL', name: '失败设备', power: 'FAILED' }),
    ];
    const { wrapper, router, workspaceStore } = mountWorkbenchWithData(devices, undefined, 'card');
    await router.push('/workbench');
    await flushPromises();

    const cardView = wrapper.find('[data-testid="workbench-card-view"]');
    expect(cardView.text()).toContain('IPC · 运行中');
    expect(cardView.text()).toContain('IPC · 已关机');
    expect(cardView.text()).toContain('IPC · 启动中');
    expect(cardView.text()).toContain('IPC · 停止中');
    expect(cardView.text()).toContain('IPC · 已失联');
    expect(cardView.text()).toContain('IPC · 启动失败');

    // Only ON card is online; card view remains static (autoPlay=false)
    const previews = cardView.findAll('[data-testid="preview-stub"]');
    expect(previews[0].attributes('data-device-id')).toBe('D-ON');
    expect(previews[0].attributes('data-online')).toBe('true');
    expect(previews[0].attributes('data-autoplay')).toBe('false');
    expect(previews[1].attributes('data-online')).toBe('false');

    // Filter RUNNING keeps only ON
    workspaceStore.getFilters('S2').statusFilter = 'RUNNING';
    await flushPromises();
    expect(wrapper.findAll('[data-testid="preview-stub"]')).toHaveLength(1);
    expect(wrapper.find('[data-testid="preview-stub"]').attributes('data-device-id')).toBe('D-ON');

    // Filter STOPPED excludes ON
    workspaceStore.getFilters('S2').statusFilter = 'STOPPED';
    await flushPromises();
    const stoppedIds = wrapper
      .findAll('[data-testid="preview-stub"]')
      .map((el) => el.attributes('data-device-id'));
    expect(stoppedIds).not.toContain('D-ON');
    expect(stoppedIds).toContain('D-OFF');

    // Keyword filter matches status.deviceId when top-level deviceId is omitted
    workspaceStore.resetFilters('S2');
    workspaceStore.getFilters('S2').keyword = 'd-lost';
    await flushPromises();
    expect(wrapper.findAll('[data-testid="preview-stub"]').map((el) => el.attributes('data-device-id'))).toEqual([
      'D-LOST',
    ]);
  });

  it('list view renders contract bindings/streams and sends STOP using status.deviceId', async () => {
    const dev = makeContractDevice({
      deviceId: 'D9',
      name: '列表国标球机',
      power: 'ON',
      channelStreams: 1,
      bindings: [{ bindingId: 'B9', peerId: 'P9', state: 'REJECTED', issue: { message: '鉴权超时' } }],
    });
    const execSpy = vi.spyOn(ds2Client, 'executeAndWait').mockResolvedValue({
      operationId: 'op-list',
      state: 'SUCCEEDED',
      action: 'power',
    } as never);

    const { wrapper, router } = mountWorkbenchWithData([dev], undefined, 'list');
    await router.push('/workbench');
    await flushPromises();

    const listView = wrapper.find('[data-testid="workbench-list-view"]');
    expect(listView.text()).toContain('运行中 · P9鉴权失败 · ONVIF 就绪 · 出流 1 路');
    expect(listView.text()).toContain('P9: 鉴权超时');
    const powerBtn = listView.findAll('button').find((b) => b.text().replace(/\s+/g, '') === '关机');
    expect(powerBtn).toBeDefined();
    await powerBtn!.trigger('click');
    await flushPromises();
    expect(execSpy).toHaveBeenCalledWith('power', {
      pathParams: { sceneId: 'S2', deviceId: 'D9' },
      body: { action: 'STOP' },
    });
  });

  it('remains compatible with legacy offline mock shape (power=RUNNING, status.uppers, status.onvifState)', async () => {
    const legacy: DS2Device = {
      deviceId: 'dev-ipc-001',
      saved: {
        name: '旧Mock球机',
        kind: 'IPC',
        identity: {},
        network: { bindIp: '127.0.0.1', sipPort: 5060 },
        protocols: ['GB28181', 'ONVIF'],
        uppers: [],
        profiles: [],
        channels: [],
        media: {},
        archive: {},
        clock: {},
        alarmRules: [],
        faultRules: [],
        groupIds: [],
        autoStart: true,
      },
      active: {
        name: '旧Mock球机',
        kind: 'IPC',
        identity: {},
        network: { bindIp: '127.0.0.1', sipPort: 5060 },
        protocols: ['GB28181', 'ONVIF'],
        uppers: [],
        profiles: [],
        channels: [],
        media: {},
        archive: {},
        clock: {},
        alarmRules: [],
        faultRules: [],
        groupIds: [],
        autoStart: true,
      },
      status: {
        power: 'RUNNING',
        onvifState: 'READY',
        activeStreams: 3,
        uppers: [{ bindingId: 'b1', peerId: 'p1', peerName: '上级A', state: 'REGISTERED' }],
        channels: [{ channelId: 'ch-1', name: '通道1', source: 'BUILTIN', online: true, capabilities: [], activeStreams: 3, recording: false }],
      },
      revision: 1,
      activeRevision: 1,
      applyState: 'ACTIVE',
    };

    const { wrapper, router } = mountWorkbenchWithData([legacy]);
    await router.push('/workbench');
    await flushPromises();

    expect(wrapper.find('[data-testid="workbench-single-power-tag"]').text()).toBe('运行中');
    expect(wrapper.text()).toContain('运行中 · 上级A已注册 · ONVIF 就绪 · 出流 3 路');
    expect(wrapper.find('[data-testid="preview-stub"]').attributes('data-online')).toBe('true');
    expect(wrapper.find('[data-testid="workbench-single-power-btn"]').text()).toContain('关机');
  });
});
