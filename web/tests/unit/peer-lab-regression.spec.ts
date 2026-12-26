import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils';
import Antd, { message } from 'ant-design-vue';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter, RouterView } from 'vue-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { DS2_OPERATIONS } from '@/api/catalog';
import { ds2Client } from '@/api/ds2';
import type { DS2Device, DS2Lab, DS2Peer } from '@/api/types';
import { buildConfigureDeviceRequest, loadDeviceConfigDraft } from '@/components/deviceConfigContract';
import { useInstanceStore } from '@/stores/instance';
import { useLabStore } from '@/stores/lab';
import { useSceneStore } from '@/stores/scene';
import { useWorkspaceStore } from '@/stores/workspace';
import ProtocolLabView from '@/views/lab/ProtocolLabView.vue';
import PeersView from '@/views/peers/PeersView.vue';

const oas = JSON.parse(readFileSync(resolve(__dirname, '../../../docs/contracts/product-v1/openapi.json'), 'utf8'));
const example = oas.paths['/sim/v2/scenes/{sceneId}/devices/{deviceId}'].get.responses[200]
  .content['application/json'].examples['ds.v2.device.ok'].value as DS2Device;
const asOf = '2026-12-23T10:00:05Z';
const revision = { revision: 1, activeRevision: 1, applyState: 'ACTIVE' };

// Two NVRs, each with two PTZ channels. The same physical C2 is shared to B but not to A.
function recorder(id: 'D7' | 'D8'): DS2Device {
  const name = '录像机' + id;
  const gbId = '3402000000132000000' + id[1];
  const channels = ['C1', 'C2'].map((channelId, i) => ({
    ...example.saved.channels[0], channelId, name: channelId, gbId: '340200000013100000' + id[1] + i,
  }));
  const uppers = [
    { peerId: 'A', grants: [{ channelId: 'C1' }] },
    { peerId: 'B', grants: [{ channelId: 'C2' }] },
    { peerId: 'None', grants: [] },
    { peerId: 'External', grants: [{ channelId: 'C2' }] },
  ];
  const config = {
    ...example.saved, name, kind: 'NVR', channels, uppers, groupIds: [],
    identity: {
      ...example.saved.identity, serial: id, gbId, mac: '02:00:00:00:00:0' + id[1],
      onvifUuid: '00000000-0000-4000-8000-00000000000' + id[1],
    },
    network: { mode: 'SHARED_IP', bindIp: '127.0.0.1' },
  };
  return {
    ...revision, saved: config, active: structuredClone(config),
    status: {
      ...example.status, name, kind: 'NVR', deviceId: id, sessionIds: [],
      channels: channels.map(({ channelId }) => ({ ...example.status.channels![0], channelId, activeStreams: 0 })),
      bindings: uppers.map(({ peerId, grants }) => ({
        bindingId: id + '-' + peerId, generation: 1, gbId, peerId, state: 'REGISTERED', heartbeat: 'FRESH',
        sharedChannels: grants, lastAckAt: asOf,
      })),
    },
  };
}

function peer(peerId: string, role: string, target?: Record<string, unknown>): DS2Peer {
  const source = target ? 'EXTERNAL' : 'LOCAL';
  const identity = { name: '端-' + peerId, role, source };
  const config = { ...identity, ...target };
  return {
    ...revision, active: config, saved: config,
    status: { ...identity, peerId, sceneId: 'S1', state: target ? 'EXTERNAL' : 'READY', associations: [] },
  };
}

function boundLower(peerId: string, upperId: string): DS2Peer {
  const lower = peer(peerId, 'GB_LOWER');
  const gbId = upperId === 'A' ? '34020000002000000004' : '34020000002000000005';
  const config = {
    ...lower.saved, gbId, uppers: [{ peerId: upperId }],
    sharedSources: [{ channelId: 'LC1', deviceId: 'D7', sourceChannelId: 'C1' }],
  };
  lower.status.bindings = [{
    bindingId: 'B-' + peerId, peerId: upperId, generation: 1, gbId, state: 'REGISTERED', heartbeat: 'FRESH',
    sharedChannels: [{ channelId: 'LC1' }],
  }];
  return { ...lower, active: config, saved: config };
}

const peers = [
  peer('A', 'GB_UPPER'), peer('B', 'GB_UPPER'), peer('None', 'GB_UPPER'), peer('Unbound', 'GB_UPPER'),
  peer('Lower', 'GB_LOWER'), peer('Client', 'ONVIF_CLIENT'),
  boundLower('SubA', 'A'), boundLower('SubExt', 'External'),
  peer('External', 'GB_UPPER', { targetRef: 'upper-test' }),
  peer('Observer', 'ONVIF_CLIENT', { targetRef: 'client-test' }),
  peer('Camera', 'GB_DEVICE', { targetRef: 'camera-test' }),
  peer('Cascade', 'GB_LOWER', { targetRef: 'cascade-test' }),
  peer('Onvif', 'ONVIF_DEVICE', { address: { ip: '127.0.0.7', port: 18080, scheme: 'HTTP' } }),
];

const device = { kind: 'DEVICE', id: 'D7', sceneId: 'S1' };
const endpoint = (id: string) => ({ kind: 'PEER', id, sceneId: 'S1' });
const gb = (id: string, channelId?: string) => ({
  protocol: 'GB28181', initiator: device, responder: endpoint(id), ...(channelId && { channelId }),
});
const onvif = (id: string) => ({ protocol: 'ONVIF', initiator: endpoint(id), responder: device, channelId: 'C2' });

afterEach(() => {
  ds2Client.setTransport(null);
  vi.restoreAllMocks();
  document.body.innerHTML = '';
});
enableAutoUnmount(afterEach);

async function renderPage(url: string, pair?: DS2Lab['pair'], playAvailable = true) {
  const pinia = createPinia();
  setActivePinia(pinia);
  const scene = {
    sceneId: 'S1', name: '离线实验室', revision: 1, autoStart: false, demo: false, state: 'RUNNING',
    deviceCount: 2, peerCount: peers.length,
  };
  useSceneStore().scenes = [scene];
  useSceneStore().currentSceneId = scene.sceneId;
  useInstanceStore().viewId = 'V1';
  const devices = [recorder('D7'), recorder('D8')];
  const external = peers.some((p) => p.status.source === 'EXTERNAL' &&
    [pair?.initiator?.id, pair?.responder?.id].includes(String(p.status.peerId)));
  const labs = pair ? [{
    sceneId: 'S1', viewId: 'V1', labId: 'L1', pair, openedAt: asOf, sessionIds: [], activeFaultIds: [],
    captureIds: [], externalView: external ? 'UNSELECTED' : 'NOT_APPLICABLE',
  }] : [];
  const relations = devices.flatMap((d) => d.active.uppers.map(({ peerId }) => ({
    relationId: 'R-' + d.status.deviceId + '-' + peerId, source: peerId === 'External' ? 'EXTERNAL' : 'LOCAL',
    state: 'READY', eligible: true, pair: { ...gb(peerId), initiator: { ...device, id: d.status.deviceId } },
  })));
  // rc.3's generic catalog does not narrow permissions by binding. A target can further restrict play.
  const capabilities = (['query', 'play', 'remotePtz', 'subscribe'] as const).map((action) => ({
    action, method: 'POST', path: DS2_OPERATIONS[action].path,
    parameters: [], prerequisites: ['角色方向匹配且已授权'], example: 'sim v2 ' + action,
    support: 'CONDITIONAL', available: true,
    ...(action === 'play' && !playAvailable && { available: false, reason: '媒体资源不足' }),
  }));
  useInstanceStore().capabilities = capabilities;
  const lists: Record<string, unknown[]> = {
    devices, peers, labs, relations, capabilities, groups: [], sessions: [], captures: [], ports: [],
  };
  const writes: Array<{ action: string; body: unknown }> = [];
  ds2Client.setTransport(async ({ operation, bodyText, url }) => {
    const action = operation.operationId;
    if (operation.isWrite) {
      // Stop at the serialized request. No success response, session or media is simulated.
      writes.push({ action, body: JSON.parse(bodyText!) });
      return { status: 422, headers: {}, json: { error: { code: 'PRECONDITION', message: '离线请求终点' } } };
    }
    const filter = new URL(url, 'http://localhost').searchParams.get('action');
    const items = action === 'capabilities' && filter ? capabilities.filter((c) => c.action === filter) : lists[action];
    if (items) return { status: 200, headers: {}, json: { items: structuredClone(items), total: items.length, asOf } };
    if (action === 'workspace') {
      return { status: 200, headers: {}, json: { scene, configured: 2, running: 2, offline: 0, alerts: [], recentOperationIds: [], activeStreams: 0 } };
    }
    if (action === 'timeline') return { status: 200, headers: {}, json: { items: [], earliestSeq: 0, lastSeq: 0, nextAfter: 0 } };
    if (action === 'settings') return { status: 200, headers: {}, json: { active: { network: { bindIp: '127.0.0.1' } } } };
    return { status: 404, headers: {}, json: { error: { code: 'NOT_FOUND', message: action } } };
  });
  vi.spyOn(message, 'error').mockImplementation(() => (() => {}) as never);
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/peers', component: PeersView }, { path: '/lab', component: ProtocolLabView }],
  });
  await router.push(url);
  const page = mount(RouterView, {
    attachTo: document.body,
    global: { plugins: [pinia, Antd, router], stubs: { PreviewPlayer: true } },
  });
  await flushPromises();
  if (url.startsWith('/lab')) {
    expect(useWorkspaceStore().devices).toHaveLength(2);
    if (pair) expect(useLabStore().activeTab?.lab.pair).toEqual(pair);
  }
  return { page, router, writes };
}

describe('实验室入口按实际角色与明确目标配对', () => {
  it.each([
    ['设备与下级同侧', 'deviceId=D7&peerId=Lower'],
    ['国标设备与 ONVIF 客户端协议不符', 'protocol=GB28181&deviceId=D7&peerId=Client'],
    ['外部 ONVIF 设备与本地设备同侧', 'deviceId=D7&peerId=Onvif'],
    ['显式设备已删除', 'deviceId=gone&peerId=A'],
    ['显式测试端已删除', 'deviceId=D7&peerId=gone'],
    ['显式实验室已删除', 'labId=gone'],
    ['下级旧链接无绑定上级', 'peerId=Lower'],
    ['上级关联多台设备', 'peerId=A'],
    ['设备关联多个上级', 'deviceId=D7&protocol=GB28181'],
  ])('%s时，不自动打开其他组合', async (_, query) => {
    const { writes } = await renderPage('/lab?' + query);
    expect(writes, query).toEqual([]);
  });

  it.each([
    ['C4', 'SubA', 'A'],
    ['C5', 'SubExt', 'External'],
  ])('%s 下级旧链接仅有一个有效绑定，向该上级打开双 PEER 观察', async (_, lower, upper) => {
    const { writes } = await renderPage('/lab?peerId=' + lower);
    expect(writes, lower).toEqual([{
      action: 'openLab',
      body: { viewId: 'V1', pair: { protocol: 'GB28181', initiator: endpoint(lower), responder: endpoint(upper) } },
    }]);
  });

  it('指定设备与上级但没选通道时保留设备级观察，不擅自选 C1', async () => {
    const { writes } = await renderPage('/lab?deviceId=D7&peerId=A');
    expect(writes).toEqual([{ action: 'openLab', body: { viewId: 'V1', pair: gb('A') } }]);
  });

  it('从设备级观察新建配对时，未选通道不应发送通道级 quickPair', async () => {
    const { page, writes } = await renderPage('/lab?labId=L1', gb('A'));
    await page.get('[data-testid="lab-new-tab-btn"]').trigger('click');
    await flushPromises();
    document.querySelector<HTMLButtonElement>('.ant-modal-footer .ant-btn-primary')!.click();
    await flushPromises();
    expect(writes).not.toContainEqual(expect.objectContaining({
      action: 'quickPair', body: expect.objectContaining({ target: expect.objectContaining({ kind: 'CHANNEL' }) }),
    }));
  });

  it('从没有绑定的下级卡片进入时保留被管身份并等待选择上级', async () => {
    const { page, router, writes } = await renderPage('/peers');
    const card = page.findAll('[data-peer-source="LOCAL"]').find((el) => el.text().includes('端-Lower'))!;
    await card.findAll('button').find((el) => el.text().includes('协议调试'))!.trigger('click');
    await flushPromises();
    expect(router.currentRoute.value.path).toBe('/lab');
    expect.soft(router.currentRoute.value.query).toMatchObject({ openModal: '1', managedPeerId: 'Lower' });
    expect(writes).toEqual([]);
  });
});

// Use the rendered controls. Both omission and disabling are safe ways to prevent a write.
// The local controls below exercise the same selectors, actions, Pinia store and DS2 client.
async function attempt(label: string) {
  const button = [...document.querySelectorAll('button')].find((el) =>
    el.getAttribute('aria-label') === label || el.textContent?.replace(/\s/g, '') === label,
  );
  button?.click();
  await flushPromises();
}

async function specialty(label: string) {
  const toggle = [...document.querySelectorAll('[data-testid="lab-mode-switcher"] label')]
    .find((el) => el.textContent?.includes('专项调试'))?.querySelector<HTMLInputElement>('input');
  toggle?.click();
  await flushPromises();
  await attempt(label);
}

describe('协议动作的发起权与通道授权', () => {
  it.each([
    ['C2 外部上级', gb('External', 'C2'), '目录/能力查询'],
    ['C8 外部客户端', onvif('Observer'), '媒体配置查询'],
  ] as const)('%s只可观察，不代查、代播或发起首包超时验证', async (_, pair, query) => {
    const { page, writes } = await renderPage('/lab?labId=L1', pair);
    expect(page.get('[data-testid="lab-right-pane"]').text()).toContain('外部');
    await attempt(query);
    await attempt('发起点播');
    await attempt('验证首包超时');
    expect(writes, query).toEqual([]);
  });

  it('C8 外部客户端不发起 PullPoint 订阅', async () => {
    const { writes } = await renderPage('/lab?labId=L1', onvif('Observer'));
    await specialty('报警事件');
    await attempt('订阅事件');
    expect(writes).toEqual([]);
  });

  it.each([
    ['未明确通道', gb('A')],
    ['通道已失效', gb('A', 'gone')],
    ['上级无绑定', gb('Unbound', 'C2')],
    ['上级已明确不共享任何通道', gb('None', 'C2')],
    ['C2 只向其他上级共享', gb('A', 'C2')],
    ['外部上级无代控权', gb('External', 'C2')],
    ['外部 ONVIF 客户端无代控权', onvif('Observer')],
  ] as const)('%s时不能点播或经实验室下发云台 STOP', async (reason, pair) => {
    const { writes } = await renderPage('/lab?labId=L1', pair);
    await attempt('发起点播');
    await specialty('云台控制');
    await attempt('停止');
    expect(writes.filter(({ action }) => action === 'play' || action === 'remotePtz'), reason).toEqual([]);
  });

  it('明确有共享的 C2 仍须遵守 play.available=false', async () => {
    const { writes } = await renderPage('/lab?labId=L1', gb('B', 'C2'), false);
    await attempt('发起点播');
    expect(writes).toEqual([]);
  });

  it('正对照：设备级观察可在选择通道前通过本地上级查询目录', async () => {
    const { writes } = await renderPage('/lab?labId=L1', gb('A'));
    await attempt('目录/能力查询');
    expect(writes).toMatchObject([{ action: 'query', body: { type: 'CATALOG' } }]);
  });

  it('正对照：本地上级 B 可以对已授权的 C2 发起点播及云台 STOP', async () => {
    const { writes } = await renderPage('/lab?labId=L1', gb('B', 'C2'));
    await attempt('发起点播');
    await specialty('云台控制');
    await attempt('停止');
    expect(writes).toMatchObject([
      { action: 'play', body: { media: { type: 'LIVE' } } },
      { action: 'remotePtz', body: { action: 'STOP' } },
    ]);
  });

  it('正对照：C7a 本地客户端无需国标绑定即可查询 Profile 和订阅事件', async () => {
    const { writes } = await renderPage('/lab?labId=L1', onvif('Client'));
    await attempt('媒体配置查询');
    await specialty('报警事件');
    await attempt('订阅事件');
    expect(writes).toMatchObject([
      { action: 'query', body: { type: 'PROFILES' } },
      { action: 'subscribe', body: { type: 'EVENTS' } },
    ]);
  });

  it('新增上级时原有上级的通道限制与显式空授权不变', () => {
    const nvr = recorder('D7');
    const draft = loadDeviceConfigDraft(nvr);
    draft.peerIds.push('Unbound');
    const result = buildConfigureDeviceRequest(draft, nvr, 'NOW');
    expect(result.ok && result.body.patch.uppers).toEqual(expect.arrayContaining([
      expect.objectContaining({ peerId: 'A', grants: [{ channelId: 'C1' }] }),
      expect.objectContaining({ peerId: 'B', grants: [{ channelId: 'C2' }] }),
      expect.objectContaining({ peerId: 'None', grants: [] }),
      expect.objectContaining({ peerId: 'External', grants: [{ channelId: 'C2' }] }),
      expect.objectContaining({ peerId: 'Unbound' }),
    ]));
  });
});

describe('测试端角色、直连地址与双 PEER 回读', () => {
  it.each([
    ['LOCAL', ['GB_LOWER', 'GB_UPPER', 'ONVIF_CLIENT']],
    ['EXTERNAL', ['GB_DEVICE', 'GB_LOWER', 'GB_UPPER', 'ONVIF_CLIENT', 'ONVIF_DEVICE']],
  ] as const)('新建 %s 测试端只提供该来源支持的角色', async (source, expected) => {
    const { page } = await renderPage('/peers');
    await page.get('[data-testid="create-peer-btn"]').trigger('click');
    await flushPromises();
    const radio = document.querySelector<HTMLInputElement>(`.ant-modal input[value="${source}"]`)!;
    radio.click();
    await flushPromises();
    expect(radio.checked).toBe(true);
    const select = document.querySelector<HTMLElement>('.ant-modal .ant-select-selector')!;
    select.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    await flushPromises();
    const roles = [...document.querySelectorAll('.ant-select-item-option')]
      .map((el) => el.textContent?.match(/GB_\w+|ONVIF_\w+/)?.[0]).sort();
    expect(roles).toEqual(expected);
  });

  it('C7b 从已保存的直连 ONVIF 设备回读 address.ip 和端口，无需 targetRef', async () => {
    const { page } = await renderPage('/peers');
    const card = page.findAll('[data-peer-source="EXTERNAL"]').find((el) => el.text().includes('端-Onvif'))!;
    expect.soft(card.text()).toContain('127.0.0.7');
    expect(card.text()).toContain('18080');
  });

  it.each([
    ['C3', 'Camera', 'A', 'GB28181'],
    ['C6', 'Cascade', 'A', 'GB28181'],
    ['C7b', 'Onvif', 'Client', 'ONVIF'],
  ])('%s 外部被管端在左侧只读，本地主控端在右侧', async (_, managed, controller, protocol) => {
    const pair = protocol === 'ONVIF'
      ? { protocol, initiator: endpoint(controller), responder: endpoint(managed) }
      : { protocol, initiator: endpoint(managed), responder: endpoint(controller) };
    const { page } = await renderPage('/lab?labId=L1', pair);
    const left = page.get('[data-testid="lab-left-pane"]');
    const right = page.get('[data-testid="lab-right-pane"]');
    expect.soft(left.text()).toContain('端-' + managed);
    expect.soft(right.text()).toContain('端-' + controller);
    expect(left.findAll('button:not([disabled])').map((b) => b.text()).join(' '))
      .not.toMatch(/发送注册|触发报警|模拟断流/);
  });
});
