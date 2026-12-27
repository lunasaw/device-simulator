import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils';
import Antd, { message } from 'ant-design-vue';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter, RouterView } from 'vue-router';
import { afterEach, expect, it, vi } from 'vitest';
import { ds2Client } from '@/api/ds2';
import type { DS2Device, DS2Lab, DS2Peer } from '@/api/types';
import { useInstanceStore } from '@/stores/instance';
import { useLabStore } from '@/stores/lab';
import { useSceneStore } from '@/stores/scene';
import ProtocolLabView from '@/views/lab/ProtocolLabView.vue';
import { deviceLabQuery, registrationTargets } from '@/views/devices/registration';
import { entryForRelation } from '@/views/peers/peerEntry';

const contract = JSON.parse(readFileSync(resolve(__dirname, '../../../docs/contracts/product-v1/openapi.json'), 'utf8'));
const sample = contract.paths['/sim/v2/scenes/{sceneId}/devices/{deviceId}'].get.responses[200]
  .content['application/json'].examples['ds.v2.device.ok'].value as DS2Device & { status: { bindings: Array<{ state: string; sharedChannels: unknown[] }> } };
const asOf = '2026-12-23T10:00:05Z';
const device = { kind: 'DEVICE', id: 'D7', sceneId: 'S1' };
const peer = (id: string) => ({ kind: 'PEER', id, sceneId: 'S1' });
const gb = (initiator = device, upper = 'P1') => ({ protocol: 'GB28181', initiator, responder: peer(upper) });
const onvif = (responder = device, client = 'Client') => ({ protocol: 'ONVIF', initiator: peer(client), responder });

function endpoint(peerId: string, role: string, external = false): DS2Peer {
  const source = external ? 'EXTERNAL' : 'LOCAL';
  const identity = { name: '端-' + peerId, role, source };
  const config = external ? { ...identity, targetRef: peerId } : identity;
  return {
    revision: 1, activeRevision: 1, applyState: 'ACTIVE', saved: config, active: structuredClone(config),
    status: { ...identity, sceneId: 'S1', peerId, state: external ? 'EXTERNAL' : 'READY', associations: [] },
  };
}

function fixtures() {
  const d = structuredClone(sample);
  const upper = endpoint('P1', 'GB_UPPER');
  const lower = endpoint('Sub', 'GB_LOWER');
  lower.active.uppers = [{ peerId: 'P1' }];
  lower.saved = { ...lower.active, uppers: [{ peerId: 'Outside' }] };
  lower.applyState = 'PENDING';
  lower.status.bindings = [{ ...d.status.bindings[0], bindingId: 'B2', sharedChannels: [] }];
  const peers = [
    upper, lower, endpoint('Outside', 'GB_UPPER', true), endpoint('Client', 'ONVIF_CLIENT'),
    endpoint('Remote', 'ONVIF_CLIENT', true), endpoint('Camera', 'GB_DEVICE', true),
    endpoint('Platform', 'GB_LOWER', true), endpoint('Soap', 'ONVIF_DEVICE', true),
  ];
  return { d, upper, lower, peers };
}

it('opens a stable lab link for the only active upper and shared channel', () => {
  const { d, peers } = fixtures();
  d.active.uppers[0].peerId = 'Outside';
  Object.assign(d.status.bindings[0], { peerId: 'Outside', state: 'MANUAL_OFF' });
  const targets = registrationTargets('S1', d, peers);
  expect(targets).toHaveLength(1);
  expect(targets[0]).toMatchObject({ peerId: 'Outside', bindingId: 'B1', channels: ['C1'] });
  const query = deviceLabQuery('S1', d, targets[0], {});
  expect(query).toMatchObject({ sceneId: 'S1', deviceId: 'D7', controllerPeerId: 'Outside', protocol: 'GB28181', channelId: 'C1' });
  expect(query.openModal).toBeUndefined();
});

it('does not guess an upper or channel after changes to bindings or sharing', () => {
  const { d, peers } = fixtures();
  expect(registrationTargets('S2', d, peers)).toEqual([]);
  d.active.uppers[0].grants = [];
  const [target] = registrationTargets('S1', d, peers);
  expect(target.channels).toEqual([]);
  expect(deviceLabQuery('S1', d, target, {}).channelId).toBeUndefined();
  expect(deviceLabQuery('S1', d, undefined, {}).openModal).toBe('1');
  expect(deviceLabQuery('S1', d, target, { protocol: 'ONVIF' }).controllerPeerId).toBeUndefined();
  expect(deviceLabQuery('S1', d, target, { peerId: 'Outside' }).controllerPeerId).toBe('Outside');
  Object.assign(d.status.bindings[0], { generation: 1000 });
  expect(registrationTargets('S1', d, peers)).toEqual([]);
});

type Options = {
  pair?: DS2Lab['pair'];
  prepare?: (data: ReturnType<typeof fixtures>) => void;
  denied?: string;
  noCapabilities?: boolean;
  viewId?: string;
  profiles?: string[];
  preview?: Promise<void>;
  relationRows?: unknown[];
  registrationPage?: (cursor: string | null) => { items: unknown[]; nextCursor?: string };
};

afterEach(() => {
  ds2Client.setTransport(null);
  vi.restoreAllMocks();
  document.body.innerHTML = '';
});
enableAutoUnmount(afterEach);

// The list APIs use rc.4 state rows. Only detail reads expose active and pending configuration.
async function render(query: string, options: Options = {}) {
  const data = fixtures();
  options.prepare?.(data);
  const { d, peers } = data;
  const pinia = createPinia();
  setActivePinia(pinia);
  useSceneStore().currentSceneId = 'S1';
  useInstanceStore().viewId = 'V1';
  const writes: Array<{ action: string; body: unknown }> = [];
  const reads: URL[] = [];
  const labs = options.pair ? [{
    labId: 'L1', sceneId: 'S1', viewId: options.viewId || 'V1', pair: options.pair, openedAt: asOf,
    sessionIds: [], activeFaultIds: [], captureIds: [], externalView: 'NOT_APPLICABLE',
  }] : [];
  const capabilities = ['query', 'remotePtz', 'play', 'subscribe', 'alarm', 'registration', 'injectFault', 'recoverFault', 'stopSession']
    .map(action => ({ action, available: action !== options.denied, support: 'CONDITIONAL',
      ...(action === options.denied && { reason: '目标动作已停用' }) }));
  useInstanceStore().capabilities = capabilities.map(item => ({ ...item, available: true }));
  ds2Client.setTransport(async ({ operation, url, bodyText, headers }) => {
    const action = operation.operationId;
    if (operation.isWrite) {
      writes.push({ action, body: JSON.parse(bodyText!) });
      if (action === 'injectFault' && headers['X-DS-Mode'] === 'PREVIEW' && options.preview) {
        await options.preview;
        return { status: 200, headers: {}, json: { planId: 'Plan1', executable: true } };
      }
      if (action === 'query' && options.profiles) {
        return { status: 202, headers: {}, json: { operationId: 'Q1', state: 'ACCEPTED' } };
      }
      return { status: 422, headers: {}, json: { error: { code: 'PRECONDITION', message: '离线写入边界' } } };
    }
    const request = new URL(url, 'http://localhost');
    reads.push(request);
    const id = request.pathname.split('/').pop();
    const filter = request.searchParams.get('action');
    if (action === 'registrations' && options.registrationPage) {
      return { status: 200, headers: {}, json: { ...options.registrationPage(request.searchParams.get('cursor')), total: 2, asOf } };
    }
    const items: Record<string, unknown[]> = {
      devices: [d.status], peers: peers.map(p => p.status), labs, groups: [], captures: [], sessions: [],
      relations: options.relationRows ?? [{ relationId: 'R1', eligible: true, state: 'READY', source: 'LOCAL', pair: { ...gb(), channelId: 'C1' } }],
      capabilities: options.noCapabilities ? [] : capabilities.filter(c => !filter || filter === c.action),
    };
    const details: Record<string, unknown> = {
      device: id === 'D7' ? d : undefined,
      peer: peers.find(p => p.status.peerId === id),
      operation: { operationId: 'Q1', state: 'SUCCEEDED' },
      queryResult: {
        operationId: 'Q1', type: 'PROFILES', complete: true, total: options.profiles?.length,
        entries: options.profiles?.map((profileToken, i) => ({
          profileToken, name: '视频流' + i,
          target: { kind: 'CHANNEL', id: 'C1', sceneId: 'S1', deviceId: i ? 'D7' : 'D8' },
        })),
      },
      workspace: { scene: { sceneId: 'S1' } },
      timeline: { items: [], nextAfter: 0, earliestSeq: 0, lastSeq: 0 },
    };
    const json = items[action] ? { items: items[action], total: items[action].length, asOf } : details[action];
    return json ? { status: 200, headers: {}, json: structuredClone(json) }
      : { status: 404, headers: {}, json: { error: { code: 'NOT_FOUND', message: action } } };
  });
  vi.spyOn(message, 'error').mockImplementation(() => (() => {}) as never);
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/lab', component: ProtocolLabView }, { path: '/peers', component: { template: '<div/>' } }] });
  await router.push('/lab?' + query);
  const page = mount(RouterView, {
    attachTo: document.body,
    global: { plugins: [pinia, Antd, router], stubs: { PreviewPlayer: true } },
  });
  await flushPromises();
  return { reads, writes, page, router };
}

it.each([
  ['C1', 'deviceId=D7&controllerPeerId=P1&channelId=C1', { ...gb(), channelId: 'C1' }],
  ['C2', 'deviceId=D7&controllerPeerId=Outside', gb(device, 'Outside')],
  ['C3', 'managedPeerId=Camera&controllerPeerId=P1', gb(peer('Camera'))],
  ['C4', 'peerId=Sub', gb(peer('Sub'))],
  ['C5', 'managedPeerId=Sub&controllerPeerId=Outside', gb(peer('Sub'), 'Outside')],
  ['C6', 'managedPeerId=Platform&controllerPeerId=P1', gb(peer('Platform'))],
  ['C7a', 'deviceId=D7&controllerPeerId=Client', onvif()],
  ['C7b', 'managedPeerId=Soap&controllerPeerId=Client', onvif(peer('Soap'))],
  ['C8', 'deviceId=D7&controllerPeerId=Remote', onvif(device, 'Remote')],
] as const)('%s uses explicit targets and the effective protocol direction', async (_, query, pair) => {
  const { reads, writes } = await render(query);
  expect(writes).toEqual([{ action: 'openLab', body: { viewId: 'V1', pair } }]);
  const controller = pair.protocol === 'ONVIF' ? pair.initiator : pair.responder;
  expect(reads.some(r => r.pathname.endsWith('/peers/' + controller.id))).toBe(true);
});

it.each([
  '', 'sceneId=other&deviceId=D7&peerId=P1', 'deviceId=D7&controllerPeerId=Sub',
  'deviceId=D7&peerId=P1&peerId=Outside', 'deviceId=D7&controllerPeerId=P1&protocol=OTHER',
  'managedPeerId=Camera&controllerPeerId=Outside', 'managedPeerId=Soap&controllerPeerId=Remote',
  'managedPeerId=Client&controllerPeerId=Soap', 'managedPeerId=Camera&controllerPeerId=Client',
  'deviceId=D7&peerId=P1&channelId=gone', 'managedPeerId=Sub&controllerPeerId=P1&channelId=C1',
  'managedPeerId=Sub&openModal=1', 'controllerPeerId=P1&openModal=1', 'peerId=P1',
  'relationId=gone', 'labId=gone&deviceId=D7&peerId=P1',
])('never guesses an endpoint or a channel for /lab?%s', async query => {
  const { writes } = await render(query);
  expect(writes).toEqual([]);
});

it('refuses a protocol present only in the pending configuration', async () => {
  const { writes } = await render('deviceId=D7&controllerPeerId=Client', {
    prepare: ({ d }) => { d.active.protocols = ['GB28181']; d.applyState = 'PENDING'; },
  });
  expect(writes).toEqual([]);
});

it('does not focus another view when an explicit lab is missing', async () => {
  await render('labId=L1', { pair: gb(), viewId: 'V2' });
  expect(useLabStore().activeTab).toBeNull();
});

it.each([
  [gb(), { protocol: 'GB28181', role: 'GB_UPPER', source: 'LOCAL', peerId: 'P1', deviceId: 'D7' }],
  [gb(peer('Camera')), { protocol: 'GB28181', role: 'GB_UPPER', source: 'LOCAL', peerId: 'P1', managedPeerId: 'Camera' }],
  [onvif(device, 'Remote'), { protocol: 'ONVIF', role: 'ONVIF_CLIENT', source: 'EXTERNAL', peerId: 'Remote', deviceId: 'D7' }],
] as const)('requests scoped capabilities for %o', async (pair, filters) => {
  const { reads } = await render('labId=L1', { pair });
  const request = reads.find(r => r.pathname.endsWith('/capabilities'));
  expect(Object.fromEntries(request?.searchParams || [])).toMatchObject({ sceneId: 'S1', labId: 'L1', ...filters });
  expect(request?.searchParams.has('channelId')).toBe(false);
});

it.each([
  ['unregistered', ({ d }) => { d.status.bindings[0].state = 'MANUAL_OFF'; }],
  ['controller stopped', ({ upper }) => { upper.status.state = 'STOPPED'; }],
  ['no grants', ({ d }) => { d.active.uppers[0].grants = []; }],
  ['revoked mapping', ({ d }) => { d.status.bindings[0].sharedChannels = []; }],
  ['offline channel', ({ d }) => { d.status.channels![0].online = false; }],
] satisfies [string, NonNullable<Options['prepare']>][])('denies play even with generic availability when %s', async (_, prepare) => {
  const { page, writes } = await render('labId=L1', { pair: { ...gb(), channelId: 'C1' }, prepare });
  expect(page.get('[data-testid="lab-left-pane"]').text()).toContain('南门球机');
  await page.find('[data-testid="lab-play-btn"]').trigger('click');
  await flushPromises();
  expect(writes).toEqual([]);
});

it('checks the exact channel and shows scoped rejection even when the global catalog permits play', async () => {
  const { page, reads, writes } = await render('labId=L1', { pair: { ...gb(), channelId: 'C1' }, denied: 'play' });
  expect(reads.some(r => r.searchParams.get('channelId') === 'C1' && r.searchParams.get('labId') === 'L1')).toBe(true);
  expect(page.text()).toContain('目标动作已停用');
  await page.get('[data-testid="lab-play-btn"]').trigger('click');
  await flushPromises();
  expect(writes).toEqual([]);
});

it('does not turn a missing capability into permission', async () => {
  const { page, writes } = await render('labId=L1', { pair: { ...gb(), channelId: 'C1' }, noCapabilities: true });
  await page.get('[data-testid="lab-play-btn"]').trigger('click');
  await flushPromises();
  expect(writes).toEqual([]);
});

it('keeps valid live playback for omitted grants on a registered binding', async () => {
  const { page, writes } = await render('labId=L1', { pair: { ...gb(), channelId: 'C1' } });
  await page.get('[data-testid="lab-play-btn"]').trigger('click');
  await flushPromises();
  expect(writes).toMatchObject([{ action: 'play', body: { media: { type: 'LIVE' } } }]);
});

it('retains the selected side in ambiguous legacy links and excludes external controllers for an external device', async () => {
  const { router, writes } = await render('peerId=Camera');
  expect(router.currentRoute.value.query).toMatchObject({ openModal: '1', managedPeerId: 'Camera' });
  const selectors = document.querySelectorAll<HTMLElement>('.ant-modal .ant-select-selector');
  expect(selectors[0].textContent).toContain('端-Camera');
  selectors[1].dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
  await flushPromises();
  const labels = Array.from(document.querySelectorAll('.ant-select-item-option'), el => el.textContent);
  expect(labels).toHaveLength(1);
  expect(labels[0]).toContain('端-P1');
  expect(writes).toEqual([]);
});

it('keeps quick pairing an explicit device-level action when no controller exists', async () => {
  const { writes } = await render('openModal=1&deviceId=D7', {
    prepare: data => { data.peers = []; },
  });
  const submit = document.querySelector<HTMLButtonElement>('.ant-modal-footer .ant-btn-primary')!;
  expect(submit.disabled).toBe(true);
  document.querySelector<HTMLInputElement>('.ant-modal input[type=checkbox]')!.click();
  await flushPromises();
  submit.click();
  await flushPromises();
  expect(writes).toEqual([{
    action: 'quickPair', body: { protocol: 'GB28181', role: 'GB_UPPER', viewId: 'V1', target: device },
  }]);
});

it('will not reuse a lab for a different explicit channel in a link', async () => {
  const { writes } = await render('labId=L1&channelId=other', { pair: { ...gb(), channelId: 'C1' } });
  expect(useLabStore().activeTab).toBeNull();
  expect(writes).toEqual([]);
});

it('does not inherit a channel from the relation when no one selected it', async () => {
  const { writes } = await render('relationId=R1');
  expect(writes).toEqual([{ action: 'openLab', body: { viewId: 'V1', pair: gb() } }]);
});

it('keeps authorized local registration on an external upper without enabling remote controls', async () => {
  const { page, writes } = await render('labId=L1', {
    pair: gb(device, 'Outside'),
    prepare: ({ d }) => {
      d.active.uppers[0].peerId = 'Outside';
      Object.assign(d.status.bindings[0], { peerId: 'Outside', state: 'MANUAL_OFF' });
    },
  });
  const registration = page.get('[data-testid="lab-left-pane"]').findAll('button').find(b => b.text().includes('发送注册'))!;
  await registration.trigger('click');
  await flushPromises();
  expect(writes).toEqual([{ action: 'registration', body: { action: 'REGISTER', labId: 'L1' } }]);
  expect(page.find('[data-testid="lab-play-btn"]').exists()).toBe(false);
});

it('checks the binding generation before using an otherwise shared channel', async () => {
  const { page, writes } = await render('labId=L1', {
    pair: { ...gb(), channelId: 'C1' }, prepare: ({ d }) => { d.status.generation = 2; },
  });
  await page.get('[data-testid="lab-play-btn"]').trigger('click');
  await flushPromises();
  expect(writes).toEqual([]);
});

it('keeps ONVIF channel controls locked until an explicit profile token is available', async () => {
  const { page, writes } = await render('labId=L1', { pair: { ...onvif(), channelId: 'C1' } });
  await page.get('[data-testid="lab-play-btn"]').trigger('click');
  await flushPromises();
  expect(writes).toEqual([]);
  expect(page.text()).not.toContain('发送注册');
});

it('uses the profile token of the selected ONVIF lab without a GB binding', async () => {
  const { page, reads, writes } = await render('labId=L1', {
    pair: { ...onvif(), channelId: 'C1', profileToken: 'selected-video' },
    prepare: ({ d }) => { d.active.uppers = []; d.status.bindings = []; },
  });
  expect(reads.some(r => r.searchParams.get('profileToken') === 'selected-video')).toBe(true);
  await page.get('[data-testid="lab-play-btn"]').trigger('click');
  await flushPromises();
  expect(writes).toMatchObject([{ action: 'play', body: { media: { type: 'LIVE', profileToken: 'selected-video' } } }]);
});

it('only pairs an explicitly chosen Profile from the current device and never guesses by name', async () => {
  const { page, writes } = await render('labId=L1', {
    pair: onvif(), profiles: ['another-device', 'sub', 'main'],
  });
  await page.get('[data-testid="lab-right-pane"]').findAll('button').find(b => b.text().includes('媒体配置查询'))!.trigger('click');
  await flushPromises();
  expect(writes).toEqual([{ action: 'query', body: { type: 'PROFILES' } }]);
  const choices = Array.from(document.querySelectorAll<HTMLButtonElement>('.ant-modal button'))
    .filter(b => b.textContent?.includes('选择此配置'));
  expect(choices).toHaveLength(2);
  choices[1].click();
  await flushPromises();
  expect(writes[1]).toEqual({
    action: 'openLab', body: { viewId: 'V1', pair: { ...onvif(), channelId: 'C1', profileToken: 'main' } },
  });
});

it('does not submit a pending fault plan after leaving its authorized lab', async () => {
  let resume!: () => void;
  const preview = new Promise<void>(resolve => { resume = resolve; });
  const { page, writes } = await render('labId=L1', { pair: { ...gb(), channelId: 'C1' }, preview });
  await page.get('[data-testid="lab-right-pane"]').findAll('button').find(b => b.text().includes('验证首包超时'))!.trigger('click');
  await flushPromises();
  expect(writes.map(w => w.action)).toEqual(['injectFault']);
  await useLabStore().selectTab('');
  resume();
  await flushPromises();
  expect(writes.map(w => w.action)).toEqual(['injectFault']);
});

// The local binding returned by device detail can lack wire metadata. The
// registration and relation rows, not the pair itself, identify the lease.
const expiresAt = '2099-01-01T00:00:00Z';
const lease = { leaseId: 'L7', runId: 'run1', upperGeneration: 3,
  origin: 'LOCAL_DEVICE', resolvedRole: 'GB_DEVICE' } as const;
const leasedRelation = { ...lease, bindingId: 'B1', relationId: 'R7', source: 'LOCAL', eligible: true, state: 'READY', pair: gb() };
const registration = {
  ...lease, target: device, upperPeerId: 'P1', deviceGbId: '34020000001320000007', expiresAt,
  state: { ...sample.status.bindings[0], upperGeneration: 3, leaseId: 'L7', expiresAt },
  authenticated: true, channelCount: 1,
};
const prepareRegistration: Options['prepare'] = ({ d, upper }) => {
  upper.status.generation = 3;
  Object.assign(d.status.bindings[0], { expiresAt });
};
const drawerLink = 'protocol=GB28181&deviceId=D7&controllerPeerId=P1&bindingId=B1&leaseId=L7&generation=1&runId=run1&upperGeneration=3&managedRole=GB_DEVICE';

it.each([drawerLink, 'relationId=R7'])('selects the exact local registration across HTTP pages for %s', async query => {
  const { writes, reads } = await render(query, {
    prepare: prepareRegistration, relationRows: [leasedRelation],
    registrationPage: cursor => cursor === 'next' ? { items: [registration] } :
      { items: [{ ...registration, target: peer('Sub'), origin: 'LOCAL_LOWER', resolvedRole: 'GB_LOWER',
        leaseId: 'other', state: { ...registration.state, bindingId: 'B2', leaseId: 'other' } }], nextCursor: 'next' },
  });
  expect(reads.filter(url => url.pathname.endsWith('/peers/P1/registrations')).map(url => url.searchParams.get('cursor'))).toEqual([null, 'next']);
  expect(writes).toEqual([{ action: 'openLab', body: { viewId: 'V1', pair: gb() } }]);
});

it('pins the selected graph registration even if the same relation id gets a new lease', async () => {
  const query = entryForRelation(leasedRelation);
  expect(query).toMatchObject({ sceneId: 'S1', relationId: 'R7', bindingId: 'B1', leaseId: 'L7', runId: 'run1' });
  const next = { ...leasedRelation, leaseId: 'L8' };
  const { writes } = await render('relationId=R7&' + drawerLink, {
    prepare: prepareRegistration, relationRows: [next],
    registrationPage: () => ({ items: [{ ...registration, leaseId: 'L8', state: { ...registration.state, leaseId: 'L8' } }] }),
  });
  expect(writes).toEqual([]);
});

it.each([
  ['missing row', []], ['ambiguous rows', [registration, registration]],
  ['external', [{ ...registration, origin: 'EXTERNAL_PEER' }]],
  ['dynamic', [{ ...registration, origin: 'DYNAMIC_EXTERNAL' }]],
  ['wrong role', [{ ...registration, resolvedRole: 'GB_LOWER' }]],
  ['wrong scene', [{ ...registration, target: { ...device, sceneId: 'S2' } }]],
  ['wrong target', [{ ...registration, target: { ...device, id: 'D8' } }]],
  ['wrong target binding', [{ ...registration, target: { ...device, bindingId: 'B2' } }]],
  ['wrong target generation', [{ ...registration, target: { ...device, generation: 2 } }]],
  ['wrong controller', [{ ...registration, upperPeerId: 'Other' }]],
  ['wrong binding owner', [{ ...registration, state: { ...registration.state, peerId: 'Other' } }]],
  ['wrong binding', [{ ...registration, state: { ...registration.state, bindingId: 'B2' } }]],
  ['wrong GB identity', [{ ...registration, deviceGbId: '34020000001320000008' }]],
  ['previous run', [{ ...registration, runId: 'run0' }]],
  ['previous upper generation', [{ ...registration, upperGeneration: 2 }]],
  ['previous managed generation', [{ ...registration, state: { ...registration.state, generation: 2 } }]],
  ['new lease', [{ ...registration, leaseId: 'L8' }]],
  ['inconsistent lease', [{ ...registration, state: { ...registration.state, leaseId: 'old' } }]],
  ['expired lease', [{ ...registration, expiresAt: '2000-01-01T00:00:00Z' }]],
  ['expired binding', [{ ...registration, state: { ...registration.state, state: 'EXPIRED' } }]],
] satisfies [string, unknown[]][])('rejects a registered-device link with %s before opening a lab', async (_, items) => {
  const { writes, reads } = await render(drawerLink, { prepare: prepareRegistration, registrationPage: () => ({ items }) });
  expect(reads.some(url => url.pathname.endsWith('/peers/P1/registrations'))).toBe(true);
  expect(writes).toEqual([]);
  expect(useLabStore().activeTab).toBeNull();
});

it.each([
  ['multiple bound local controllers', 'deviceId=D7', true],
  ['an already-bound device opened in modal with another local controller', 'openModal=1&deviceId=D7', false],
])('requires explicit selection instead of quickPair for %s over pure HTTP mock', async (_, query, bindBoth) => {
  const { writes } = await render(query, {
    prepare: ({ d, peers }) => {
      peers.push(endpoint('P2', 'GB_UPPER'));
      if (bindBoth) {
        d.active.uppers.push({ peerId: 'P2' });
        d.status.bindings.push(Object.assign({ ...d.status.bindings[0] }, { bindingId: 'B2', peerId: 'P2' }));
      }
    },
    relationRows: [
      { relationId: 'R1', eligible: true, state: 'READY', source: 'LOCAL', pair: gb(device, 'P1') },
      ...(bindBoth ? [{ relationId: 'R2', eligible: true, state: 'READY', source: 'LOCAL', pair: gb(device, 'P2') }] : []),
    ],
  });
  expect(writes).toEqual([]);
  expect(document.querySelector('.ant-modal input[type=checkbox]')).toBeNull();
  const submit = document.querySelector<HTMLButtonElement>('.ant-modal-footer .ant-btn-primary')!;
  expect(submit.disabled).toBe(true);
  const selectors = document.querySelectorAll<HTMLElement>('.ant-modal .ant-select-selector');
  expect(selectors[0].textContent).toContain('南门球机');
  selectors[1].dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
  await flushPromises();
  const options = Array.from(document.querySelectorAll<HTMLElement>('.ant-select-item-option'));
  expect(options.map(el => el.textContent)).toEqual(expect.arrayContaining([
    expect.stringContaining('端-P1'),
    expect.stringContaining('端-P2'),
  ]));
  options.find(el => el.textContent?.includes('端-P2'))!.click();
  await flushPromises();
  expect(submit.disabled).toBe(false);
  submit.click();
  await flushPromises();
  expect(writes).toEqual([{ action: 'openLab', body: { viewId: 'V1', pair: gb(device, 'P2') } }]);
});

it('requires explicit managed-side selection when a local controller has multiple eligible local targets', async () => {
  const { writes } = await render('controllerPeerId=P1', {
    relationRows: [
      { relationId: 'R1', eligible: true, state: 'READY', source: 'LOCAL', pair: gb(device, 'P1') },
      { relationId: 'R2', eligible: true, state: 'READY', source: 'LOCAL', pair: gb(peer('Sub'), 'P1') },
    ],
  });
  expect(writes).toEqual([]);
  expect(document.querySelector('.ant-modal input[type=checkbox]')).toBeNull();
  const submit = document.querySelector<HTMLButtonElement>('.ant-modal-footer .ant-btn-primary')!;
  expect(submit.disabled).toBe(true);
  const selectors = document.querySelectorAll<HTMLElement>('.ant-modal .ant-select-selector');
  expect(selectors[1].textContent).toContain('端-P1');
  selectors[0].dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
  await flushPromises();
  const options = Array.from(document.querySelectorAll<HTMLElement>('.ant-select-item-option'));
  expect(options.map(el => el.textContent)).toEqual(expect.arrayContaining([
    expect.stringContaining('南门球机'),
    expect.stringContaining('端-Sub'),
  ]));
  options.find(el => el.textContent?.includes('端-Sub'))!.click();
  await flushPromises();
  expect(submit.disabled).toBe(false);
  submit.click();
  await flushPromises();
  expect(writes).toEqual([{ action: 'openLab', body: { viewId: 'V1', pair: gb(peer('Sub'), 'P1') } }]);
});
