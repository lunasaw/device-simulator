import { readFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { resolve } from 'node:path';
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils';
import Antd, { message } from 'ant-design-vue';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter, RouterView } from 'vue-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { DS2Client, type DS2TransportRequest, type DS2TransportResponse } from '@/api/client';
import { ds2Client } from '@/api/ds2';
import { createOfflineMockTransport } from '@/api/mock-transport';
import type { DS2Device, DS2Lab, DS2Peer, DS2Registration, DS2Session } from '@/api/types';
import { useInstanceStore } from '@/stores/instance';
import { useLabStore } from '@/stores/lab';
import { useSceneStore } from '@/stores/scene';
import PeersView from '@/views/peers/PeersView.vue';
import ProtocolLabView from '@/views/lab/ProtocolLabView.vue';
import { draftFor, writeConfig } from '@/views/peers/peerConfig';
import { labDirectory, legalSides } from '@/views/lab/labPairing';

const oasPath = resolve(__dirname, '../../../docs/contracts/product-v1/openapi.json');
const oas = JSON.parse(readFileSync(oasPath, 'utf8'));
const deviceSample = oas.paths['/sim/v2/scenes/{sceneId}/devices/{deviceId}'].get.responses[200]
  .content['application/json'].examples['ds.v2.device.ok'].value as DS2Device;

function validateAgainstSchema(instances: Record<string, unknown>): string[] {
  const script = `
import json,sys,jsonschema
doc=json.load(open(sys.argv[1]))
errors=[]
for name,instance in json.load(sys.stdin).items():
  schema={'$ref':'#/components/schemas/'+name,'components':doc['components']}
  validator=jsonschema.Draft4Validator(schema,format_checker=jsonschema.FormatChecker())
  errors.extend([name+' '+str(list(e.absolute_path))+' '+e.message for e in validator.iter_errors(instance)])
print(json.dumps(errors,ensure_ascii=False))
`;
  const output = execFileSync('python3', ['-c', script, oasPath], {
    input: JSON.stringify(instances),
    encoding: 'utf8',
  });
  return JSON.parse(output) as string[];
}

interface Deferred<T> {
  promise: Promise<T>;
  resolve: (value: T) => void;
  reject: (reason?: unknown) => void;
}
function deferred<T>(): Deferred<T> {
  let res!: (v: T) => void;
  let rej!: (e?: unknown) => void;
  const promise = new Promise<T>((r, j) => { res = r; rej = j; });
  return { promise, resolve: res, reject: rej };
}

const reply = (json: unknown, status = 200): DS2TransportResponse => ({ status, headers: {}, json: structuredClone(json) });
const page = (...items: unknown[]) => reply({ items, total: items.length, asOf: '2026-12-26T10:00:00Z' });
const el = <T extends HTMLElement = HTMLElement>(selector: string): T => {
  const node = document.querySelector<T>(selector);
  expect(node, selector).not.toBeNull();
  return node!;
};
async function click(selector: string) {
  el(selector).click();
  await flushPromises();
}
async function fill(selector: string, value: string) {
  const input = el<HTMLInputElement>(selector);
  input.value = value;
  input.dispatchEvent(new Event('input', { bubbles: true }));
  input.dispatchEvent(new Event('change', { bubbles: true }));
  await flushPromises();
}

enableAutoUnmount(afterEach);

beforeEach(() => {
  for (const kind of ['warning', 'success', 'error', 'info'] as const) {
    vi.spyOn(message, kind).mockImplementation(() => (() => {}) as never);
  }
});

afterEach(() => {
  ds2Client.setTransport(null);
  vi.restoreAllMocks();
  document.body.innerHTML = '';
});

// ============================================================================
// 1. 外部国标三互斥分支（targetRef / address / 被动 gbId + upperPeerId）
// ============================================================================

describe('外部国标直连与被动注册三互斥分支', () => {
  it('peerConfig.writeConfig 支持外部 GB 三互斥分支、校验合法 IPv4/禁止 0.0.0.0，且严格符合 rc.4 DS2PeerCreate', () => {
    const aliasDraft = draftFor(undefined, 'EXTERNAL', 'GB_UPPER');
    aliasDraft.name = '外部上级别名';
    aliasDraft.targetMode = 'ALIAS';
    aliasDraft.targetRef = 'voglander-dev-sip';
    const aliasPayload = writeConfig(aliasDraft);
    expect(aliasPayload).toMatchObject({ name: '外部上级别名', source: 'EXTERNAL', role: 'GB_UPPER', targetRef: 'voglander-dev-sip' });
    expect(aliasPayload).not.toHaveProperty('address');
    expect(aliasPayload).not.toHaveProperty('upperPeerId');

    const directDraft = draftFor(undefined, 'EXTERNAL', 'GB_UPPER');
    directDraft.name = '外部上级直连';
    directDraft.targetMode = 'ADDRESS';
    directDraft.address = { ip: '127.0.0.9', port: 5068, scheme: 'HTTP', path: '/should-strip' };
    const directPayload = writeConfig(directDraft);
    expect(directPayload).toMatchObject({ name: '外部上级直连', source: 'EXTERNAL', role: 'GB_UPPER', address: { ip: '127.0.0.9', port: 5068 } });
    expect(directPayload.address).toEqual({ ip: '127.0.0.9', port: 5068 });
    expect(directPayload).not.toHaveProperty('targetRef');
    expect(directPayload).not.toHaveProperty('upperPeerId');

    const badZero = { ...directDraft, address: { ip: '0.0.0.0', port: 5068 } };
    expect(() => writeConfig(badZero)).toThrow(/0\.0\.0\.0|IPv4|地址/);

    const badIp = { ...directDraft, address: { ip: '999.0.0.1', port: 5068 } };
    expect(() => writeConfig(badIp)).toThrow(/IPv4|地址/);

    const passiveDevice = draftFor(undefined, 'EXTERNAL', 'GB_DEVICE');
    passiveDevice.name = '被动外部设备';
    passiveDevice.targetMode = 'PASSIVE';
    passiveDevice.upperPeerId = 'peer-gb-upper-local';
    passiveDevice.gbId = '34020000001320000088';
    const passivePayload = writeConfig(passiveDevice);
    expect(passivePayload).toMatchObject({
      name: '被动外部设备',
      source: 'EXTERNAL',
      role: 'GB_DEVICE',
      upperPeerId: 'peer-gb-upper-local',
      gbId: '34020000001320000088',
    });
    expect(passivePayload).not.toHaveProperty('targetRef');
    expect(passivePayload).not.toHaveProperty('address');

    // Passive GB_UPPER is forbidden
    const badUpperPassive = draftFor(undefined, 'EXTERNAL', 'GB_UPPER');
    badUpperPassive.name = '非法被动上级';
    badUpperPassive.targetMode = 'PASSIVE';
    badUpperPassive.upperPeerId = 'peer-gb-upper-local';
    badUpperPassive.gbId = '34020000002000000088';
    expect(() => writeConfig(badUpperPassive)).toThrow();

    // Passive without 20-digit gbId is forbidden
    const missingGbPassive = { ...passiveDevice, gbId: '' };
    expect(() => writeConfig(missingGbPassive)).toThrow(/20/);

    // Validate all 3 payloads against frozen OpenAPI DS2PeerCreate
    expect(validateAgainstSchema({
      DS2PeerCreate: aliasPayload,
    })).toEqual([]);
    expect(validateAgainstSchema({
      DS2PeerCreate: directPayload,
    })).toEqual([]);
    expect(validateAgainstSchema({
      DS2PeerCreate: passivePayload,
    })).toEqual([]);
  });

  it('PeerFields 表单切换外部国标三互斥模式时清理旧互斥字段并提交纯净载荷', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    useSceneStore().currentSceneId = 'S1';
    const localUpper: DS2Peer = {
      revision: 1, activeRevision: 1, applyState: 'ACTIVE',
      saved: { name: '本地上级甲', source: 'LOCAL', role: 'GB_UPPER', gbId: '34020000002000000001' },
      active: { name: '本地上级甲', source: 'LOCAL', role: 'GB_UPPER', gbId: '34020000002000000001' },
      status: { peerId: 'P-UP', sceneId: 'S1', name: '本地上级甲', source: 'LOCAL', role: 'GB_UPPER', state: 'READY', associations: [] },
    };
    const calls: DS2TransportRequest[] = [];
    ds2Client.setTransport(async req => {
      calls.push(req);
      const op = req.operation.operationId;
      if (op === 'peers') return page(localUpper);
      if (op === 'peer') return reply(localUpper);
      if (op === 'endpoints') return page({ targetRef: 'camera-test', role: 'GB_DEVICE', alias: '外部设备别名' });
      if (op === 'credentials') return page();
      if (op === 'operation') return reply({ operationId: 'op-1', state: 'SUCCEEDED', effect: 'SAVED', peerId: 'P-NEW' });
      if (req.operation.isWrite) return reply({ operationId: 'op-1', state: 'ACCEPTED' }, 202);
      return page();
    });
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/peers', component: PeersView }, { path: '/lab', component: { template: '<div/>' } }],
    });
    await router.push('/peers');
    mount(PeersView, { attachTo: document.body, global: { plugins: [pinia, router, Antd] } });
    await flushPromises();

    await click('[data-testid="create-peer-btn"]');
    await click('input[value="EXTERNAL"]');
    // Select GB_DEVICE role
    el('.ant-modal [data-testid="peer-role"] .ant-select-selector').dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    await flushPromises();
    const roleOpt = [...document.querySelectorAll<HTMLElement>('.ant-select-item-option')].find(o => o.textContent?.includes('GB_DEVICE'))!;
    roleOpt.click();
    await flushPromises();

    await fill('[data-testid="peer-name"]', '直连外部枪机');
    // First fill targetRef in ALIAS mode
    await fill('[data-testid="peer-target-ref"] input', 'camera-test');
    // Switch to ADDRESS mode (must NOT be disabled!)
    const addressRadio = el<HTMLInputElement>('input[value="ADDRESS"]');
    expect(addressRadio.disabled).toBe(false);
    await click('input[value="ADDRESS"]');
    await fill('[data-testid="peer-address-ip"]', '127.0.0.12');
    const portNode = document.querySelector<HTMLInputElement>('[data-testid="peer-address-port"] input')
      || el<HTMLInputElement>('[data-testid="peer-address-port"]');
    portNode.value = '5066';
    portNode.dispatchEvent(new Event('input', { bubbles: true }));
    portNode.dispatchEvent(new Event('change', { bubbles: true }));
    await flushPromises();
    // Switch to PASSIVE mode (must NOT be disabled for GB_DEVICE!)
    const passiveRadio = el<HTMLInputElement>('input[value="PASSIVE"]');
    expect(passiveRadio.disabled).toBe(false);
    await click('input[value="PASSIVE"]');
    // Pick upperPeerId and fill gbId
    el('[data-testid="peer-upper-peer-id"] .ant-select-selector').dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    await flushPromises();
    const upperOpt = [...document.querySelectorAll<HTMLElement>('.ant-select-item-option')].find(o => o.textContent?.includes('本地上级甲'))!;
    upperOpt.click();
    await flushPromises();
    await fill('[data-testid="peer-gb-id"]', '34020000001320000077');
    await click('.ant-modal-footer .ant-btn-primary');

    const createReq = calls.find(c => c.operation.operationId === 'createPeer');
    expect(createReq).toBeDefined();
    const body = JSON.parse(createReq!.bodyText!);
    expect(body).toEqual({
      name: '直连外部枪机',
      source: 'EXTERNAL',
      role: 'GB_DEVICE',
      upperPeerId: 'P-UP',
      gbId: '34020000001320000077',
    });
    expect(body).not.toHaveProperty('targetRef');
    expect(body).not.toHaveProperty('address');
  });

  it('PeerFields 外部 GB_UPPER 仅开放获准别名与获准直连地址（无被动分支），拒绝 0.0.0.0 并提交纯 {ip, port}', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    useSceneStore().currentSceneId = 'S1';
    const calls: DS2TransportRequest[] = [];
    ds2Client.setTransport(async req => {
      calls.push(req);
      const op = req.operation.operationId;
      if (op === 'peers' || op === 'endpoints' || op === 'credentials') return page();
      if (op === 'operation') return reply({ operationId: 'op-u', state: 'SUCCEEDED', effect: 'SAVED', peerId: 'P-U' });
      if (req.operation.isWrite) return reply({ operationId: 'op-u', state: 'ACCEPTED' }, 202);
      return page();
    });
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/peers', component: PeersView }, { path: '/lab', component: { template: '<div/>' } }],
    });
    await router.push('/peers');
    mount(PeersView, { attachTo: document.body, global: { plugins: [pinia, router, Antd] } });
    await flushPromises();

    await click('[data-testid="create-peer-btn"]');
    await click('input[value="EXTERNAL"]');
    // Default role is GB_UPPER -> PASSIVE must NOT exist
    expect(document.querySelector('input[value="PASSIVE"]')).toBeNull();
    expect(el<HTMLInputElement>('input[value="ADDRESS"]').disabled).toBe(false);

    await fill('[data-testid="peer-name"]', '直连外部国标上级');
    await click('input[value="ADDRESS"]');
    await fill('[data-testid="peer-address-ip"]', '0.0.0.0');
    const portNode = document.querySelector<HTMLInputElement>('[data-testid="peer-address-port"] input')
      || el<HTMLInputElement>('[data-testid="peer-address-port"]');
    portNode.value = '5060';
    portNode.dispatchEvent(new Event('input', { bubbles: true }));
    portNode.dispatchEvent(new Event('change', { bubbles: true }));
    await flushPromises();
    await click('.ant-modal-footer .ant-btn-primary');
    expect(calls.filter(c => c.operation.operationId === 'createPeer')).toHaveLength(0);

    await fill('[data-testid="peer-address-ip"]', '127.0.0.21');
    await click('.ant-modal-footer .ant-btn-primary');
    const post = calls.find(c => c.operation.operationId === 'createPeer');
    expect(post).toBeDefined();
    const submitted = JSON.parse(post!.bodyText!);
    expect(submitted).toEqual({
      name: '直连外部国标上级',
      source: 'EXTERNAL',
      role: 'GB_UPPER',
      address: { ip: '127.0.0.21', port: 5060 },
    });
    expect(validateAgainstSchema({ DS2PeerCreate: submitted })).toEqual([]);
  });

  it('mock-peer-config / offline transport 严格校验外部国标直连与被动注册互斥及非法地址拒绝', async () => {
    const mock = createOfflineMockTransport();
    const client = new DS2Client();
    client.setTransport(mock.transport);
    const sceneId = 'scene-default';

    // Valid GB_UPPER direct address
    const upperDirect = await client.executeAndWait('createPeer', {
      pathParams: { sceneId },
      body: { name: '直连外部上级', source: 'EXTERNAL', role: 'GB_UPPER', address: { ip: '127.0.0.5', port: 5060 } },
    });
    expect(upperDirect.state).toBe('SUCCEEDED');
    const detail = await client.invoke<DS2Peer>('peer', { pathParams: { sceneId, peerId: upperDirect.peerId! } });
    expect(detail.active).toMatchObject({ address: { ip: '127.0.0.5', port: 5060 } });
    expect(validateAgainstSchema({ DS2Peer: detail })).toEqual([]);

    // Valid passive GB_LOWER
    const passiveLower = await client.executeAndWait('createPeer', {
      pathParams: { sceneId },
      body: {
        name: '被动外部下级',
        source: 'EXTERNAL',
        role: 'GB_LOWER',
        upperPeerId: 'peer-gb-upper-local',
        gbId: '34020000002000000099',
      },
    });
    expect(passiveLower.state).toBe('SUCCEEDED');

    // Reject 0.0.0.0, invalid IPv4, mixed branches, passive GB_UPPER
    await expect(client.executeAndWait('createPeer', {
      pathParams: { sceneId },
      body: { name: '零地址', source: 'EXTERNAL', role: 'GB_DEVICE', address: { ip: '0.0.0.0', port: 5060 } },
    })).rejects.toMatchObject({ status: 403, code: 'TARGET_DENIED' });

    await expect(client.executeAndWait('createPeer', {
      pathParams: { sceneId },
      body: { name: '非法IP', source: 'EXTERNAL', role: 'GB_DEVICE', address: { ip: '300.1.1.1', port: 5060 } },
    })).rejects.toMatchObject({ status: 400, code: 'INVALID_INPUT' });

    await expect(client.executeAndWait('createPeer', {
      pathParams: { sceneId },
      body: {
        name: '混合字段',
        source: 'EXTERNAL',
        role: 'GB_DEVICE',
        address: { ip: '127.0.0.5', port: 5060 },
        upperPeerId: 'peer-gb-upper-local',
        gbId: '34020000001320000099',
      },
    })).rejects.toMatchObject({ status: 400, code: 'INVALID_INPUT' });

    await expect(client.executeAndWait('createPeer', {
      pathParams: { sceneId },
      body: {
        name: '被动上级非法',
        source: 'EXTERNAL',
        role: 'GB_UPPER',
        upperPeerId: 'peer-gb-upper-local',
        gbId: '34020000002000000098',
      },
    })).rejects.toMatchObject({ status: 400, code: 'INVALID_INPUT' });
  });
});

// ============================================================================
// 2. 上级详情“注册客户端”页签动态注册交互（角色待确认、锁定上级、幂等保存）
// ============================================================================

describe('上级详情动态外部注册交互与生命周期', () => {
  it('展示来源徽标与目录完整性；角色待确认不自动猜测，选角色后锁定上级进 C3/C6 并幂等保存为外部引用', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    const mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
    useInstanceStore().offlineMock = true;
    useInstanceStore().viewId = 'view-dyn';
    useSceneStore().currentSceneId = 'scene-default';

    // Register a dynamic external client whose GB ID uses 132 prefix — UI must STILL NOT auto-guess GB_DEVICE!
    const dyn = mock.registerExternalDynamic({
      sceneId: 'scene-default',
      upperPeerId: 'peer-gb-upper-local',
      deviceGbId: '34020000001320000888',
      remoteAddress: { ip: '127.0.0.44', port: 15088 },
      transport: 'UDP',
      catalogComplete: true,
      catalogChannels: [
        {
          target: { kind: 'CHANNEL', id: 'ext-ch-1', channelId: 'ext-ch-1', sceneId: 'scene-default', peerId: 'dyn-peer-888' },
          name: '东门外部枪机',
          sharedCode: '34020000001310000888',
          online: true,
        },
      ],
      targetId: 'dyn-peer-888',
    });

    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/peers', component: PeersView },
        { path: '/lab', component: ProtocolLabView },
      ],
    });
    await router.push('/peers');
    const wrapper = mount(RouterView, {
      attachTo: document.body,
      global: { plugins: [pinia, router, Antd], stubs: { PreviewPlayer: true } },
    });
    await flushPromises();

    // Open upper details drawer
    await wrapper.get('[data-testid="peer-details-peer-gb-upper-local"]').trigger('click');
    await flushPromises();

    const drawerText = document.body.textContent || '';
    expect(drawerText).toContain('本地设备');
    expect(drawerText).toContain('动态注册');
    expect(drawerText).toContain('角色待确认');
    expect(drawerText).toContain('127.0.0.44:15088');
    expect(drawerText).toContain('34020000001320000888');
    expect(drawerText).toContain(dyn.leaseId);
    expect(drawerText).toContain('完整');

    // Before role selection, both enter-lab and save-external-ref MUST be disabled
    const enterBtn = el<HTMLButtonElement>(`[data-testid="registration-lab-${dyn.bindingId}"]`);
    const saveBtn = el<HTMLButtonElement>(`[data-testid="registration-save-${dyn.bindingId}"]`);
    expect(enterBtn.disabled).toBe(true);
    expect(saveBtn.disabled).toBe(true);

    // Explicitly pick GB_LOWER (even though ID has 132!)
    const roleRadio = document.querySelector<HTMLInputElement>(`[data-testid="registration-role-${dyn.bindingId}"] input[value="GB_LOWER"]`)!;
    expect(roleRadio).not.toBeNull();
    roleRadio.click();
    await flushPromises();

    expect(enterBtn.disabled).toBe(false);
    expect(saveBtn.disabled).toBe(false);

    // Click "进入实验室" — must navigate with dynamic target, upperPeerId, leaseId, upperGeneration, managedRole=GB_LOWER
    enterBtn.click();
    await flushPromises();
    await flushPromises();
    expect(router.currentRoute.value.path).toBe('/lab');
    expect(router.currentRoute.value.query).toMatchObject({
      managedPeerId: 'dyn-peer-888',
      controllerPeerId: 'peer-gb-upper-local',
      leaseId: dyn.leaseId,
      managedRole: 'GB_LOWER',
      origin: 'DYNAMIC_EXTERNAL',
    });
    const openLabReq = mock.requestLog.find(r => r.operationId === 'openLab');
    expect(openLabReq?.body).toMatchObject({
      viewId: 'view-dyn',
      pair: {
        protocol: 'GB28181',
        initiator: { kind: 'PEER', id: 'dyn-peer-888', sceneId: 'scene-default' },
        responder: { kind: 'PEER', id: 'peer-gb-upper-local', sceneId: 'scene-default' },
        managedRole: 'GB_LOWER',
        leaseId: dyn.leaseId,
      },
    });
    expect(validateAgainstSchema({ DS2Lab: useLabStore().activeTab!.lab })).toEqual([]);

    // Go back to /peers and save as external reference (idempotently)
    await router.push('/peers');
    await flushPromises();
    await wrapper.get('[data-testid="peer-details-peer-gb-upper-local"]').trigger('click');
    await flushPromises();

    document.querySelector<HTMLInputElement>(`[data-testid="registration-role-${dyn.bindingId}"] input[value="GB_LOWER"]`)!.click();
    await flushPromises();
    el<HTMLButtonElement>(`[data-testid="registration-save-${dyn.bindingId}"]`).click();
    await flushPromises();
    await flushPromises();

    const createReq = mock.requestLog.find(r => r.operationId === 'createPeer');
    expect(createReq).toBeDefined();
    expect(createReq!.body).toMatchObject({
      source: 'EXTERNAL',
      role: 'GB_LOWER',
      upperPeerId: 'peer-gb-upper-local',
      gbId: '34020000001320000888',
      registrationRef: {
        target: { kind: 'PEER', id: 'dyn-peer-888', sceneId: 'scene-default' },
        leaseId: dyn.leaseId,
      },
    });
    expect(validateAgainstSchema({ DS2PeerCreate: createReq!.body })).toEqual([]);

    // After saving, registration row refreshes to EXTERNAL_PEER ("外部引用"), while historical Case retains DYNAMIC_EXTERNAL
    const refreshedRegs = await ds2Client.invoke<{ items: DS2Registration[] }>('registrations', {
      pathParams: { sceneId: 'scene-default', peerId: 'peer-gb-upper-local' },
    });
    const savedRow = refreshedRegs.items.find(r => r.deviceGbId === '34020000001320000888');
    expect(savedRow?.origin).toBe('EXTERNAL_PEER');
    expect(savedRow?.resolvedRole).toBe('GB_LOWER');
    expect(document.body.textContent).toContain('外部引用');

    const cases = await ds2Client.invoke<{ items: Array<Record<string, unknown>> }>('timeline', {
      pathParams: { sceneId: 'scene-default' },
      query: { peerId: 'peer-gb-upper-local' },
    });
    expect(cases.items.some(ev => ev.leaseId === dyn.leaseId && ev.origin === 'DYNAMIC_EXTERNAL')).toBe(true);
  });

  it('保存外部引用支持幂等关联已有档案，角色冲突或租约过期时明确报错不重复建档', async () => {
    const mock = createOfflineMockTransport();
    const client = new DS2Client();
    client.setTransport(mock.transport);
    const sceneId = 'scene-default';
    const upperPeerId = 'peer-gb-upper-local';

    // Existing saved passive external peer with GB_DEVICE
    const existing = await client.executeAndWait('createPeer', {
      pathParams: { sceneId },
      body: { name: '已有外部设备', source: 'EXTERNAL', role: 'GB_DEVICE', upperPeerId, gbId: '34020000001320000777' },
    });
    const dyn = mock.registerExternalDynamic({
      sceneId,
      upperPeerId,
      deviceGbId: '34020000001320000777',
      targetId: 'dyn-777',
      remoteAddress: { ip: '127.0.0.45', port: 15077 },
    });
    const peersBefore = (await client.invoke<{ items: unknown[] }>('peers', { pathParams: { sceneId } })).items.length;

    // Role conflict (GB_LOWER vs existing GB_DEVICE) -> 422 ROLE_MISMATCH
    await expect(client.executeAndWait('createPeer', {
      pathParams: { sceneId },
      body: {
        name: '冲突保存',
        source: 'EXTERNAL',
        role: 'GB_LOWER',
        upperPeerId,
        gbId: '34020000001320000777',
        registrationRef: {
          target: { kind: 'PEER', id: 'dyn-777', sceneId, protocol: 'GB28181' },
          runId: dyn.runId,
          upperGeneration: dyn.upperGeneration,
          leaseId: dyn.leaseId,
        },
      },
    })).rejects.toMatchObject({ code: 'ROLE_MISMATCH' });

    // Matching role -> idempotent association, reuses existing peerId without duplicating
    const linked = await client.executeAndWait('createPeer', {
      pathParams: { sceneId },
      body: {
        name: '关联已有设备',
        source: 'EXTERNAL',
        role: 'GB_DEVICE',
        upperPeerId,
        gbId: '34020000001320000777',
        registrationRef: {
          target: { kind: 'PEER', id: 'dyn-777', sceneId, protocol: 'GB28181' },
          runId: dyn.runId,
          upperGeneration: dyn.upperGeneration,
          leaseId: dyn.leaseId,
        },
      },
    });
    expect(linked.peerId).toBe(existing.peerId);
    const peersAfter = (await client.invoke<{ items: unknown[] }>('peers', { pathParams: { sceneId } })).items.length;
    expect(peersAfter).toBe(peersBefore);

    // Expired dynamic lease -> 410 EXPIRED
    const dyn2 = mock.registerExternalDynamic({
      sceneId,
      upperPeerId,
      deviceGbId: '34020000001320000666',
      targetId: 'dyn-666',
      remoteAddress: { ip: '127.0.0.46', port: 15066 },
    });
    mock.expireExternalDynamic(sceneId, dyn2.leaseId);
    await expect(client.executeAndWait('createPeer', {
      pathParams: { sceneId },
      body: {
        name: '已过期租约',
        source: 'EXTERNAL',
        role: 'GB_DEVICE',
        upperPeerId,
        gbId: '34020000001320000666',
        registrationRef: {
          target: { kind: 'PEER', id: 'dyn-666', sceneId, protocol: 'GB28181' },
          runId: dyn2.runId,
          upperGeneration: dyn2.upperGeneration,
          leaseId: dyn2.leaseId,
        },
      },
    })).rejects.toMatchObject({ status: 410, code: 'EXPIRED' });
  });

  it('动态注册链接篡改到另一本地上级时被严格拒绝，禁止跨上级复用租约', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    const mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
    useInstanceStore().offlineMock = true;
    useInstanceStore().viewId = 'view-lock';
    useSceneStore().currentSceneId = 'scene-default';

    const otherUpper = await ds2Client.executeAndWait('createPeer', {
      pathParams: { sceneId: 'scene-default' },
      body: { name: '另一本地上级', source: 'LOCAL', role: 'GB_UPPER' },
    });
    await ds2Client.executeAndWait('peerPower', {
      pathParams: { sceneId: 'scene-default', peerId: otherUpper.peerId! },
      body: { action: 'START' },
    });
    const dyn = mock.registerExternalDynamic({
      sceneId: 'scene-default',
      upperPeerId: 'peer-gb-upper-local',
      deviceGbId: '34020000001320000444',
      targetId: 'dyn-lock-444',
      resolvedRole: 'GB_DEVICE',
    });

    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/lab', component: ProtocolLabView }],
    });
    await router.push(
      `/lab?sceneId=scene-default&protocol=GB28181&managedPeerId=dyn-lock-444&controllerPeerId=${otherUpper.peerId}&bindingId=${dyn.bindingId}&leaseId=${dyn.leaseId}&upperGeneration=${dyn.upperGeneration}&managedRole=GB_DEVICE&origin=DYNAMIC_EXTERNAL`,
    );
    mount(RouterView, {
      attachTo: document.body,
      global: { plugins: [pinia, router, Antd], stubs: { PreviewPlayer: true } },
    });
    await flushPromises();
    await flushPromises();

    expect(useLabStore().activeTab).toBeNull();
    expect(mock.requestLog.some(r => r.operationId === 'openLab')).toBe(false);
  });
});

// ============================================================================
// 3. 新建配对弹窗 4 组左栏分组、9 条合法路径过滤、非法组合屏蔽与动态锁上级
// ============================================================================

describe('新建配对弹窗 4 组分组与 9 条合法路径过滤', () => {
  function mkPeer(peerId: string, role: string, source: 'LOCAL' | 'EXTERNAL', extra: Record<string, unknown> = {}): DS2Peer {
    const cfg = { name: '端-' + peerId, role, source, ...(source === 'EXTERNAL' && !extra.upperPeerId && !extra.address ? { targetRef: peerId } : {}), ...extra };
    return {
      revision: 1, activeRevision: 1, applyState: 'ACTIVE', saved: cfg, active: structuredClone(cfg),
      status: { peerId, sceneId: 'S1', name: cfg.name, role, source, state: source === 'EXTERNAL' ? 'EXTERNAL' : 'READY', generation: 1, associations: [] },
    };
  }

  it('校验 9 条合法路径全部通过且所有非法组合被屏蔽', () => {
    const dev = structuredClone(deviceSample);
    const upperLocal = mkPeer('U1', 'GB_UPPER', 'LOCAL');
    const upperLocal2 = mkPeer('U2', 'GB_UPPER', 'LOCAL');
    const upperExt = mkPeer('UE', 'GB_UPPER', 'EXTERNAL');
    const lowerLocal = mkPeer('L1', 'GB_LOWER', 'LOCAL');
    const devExt = mkPeer('DE', 'GB_DEVICE', 'EXTERNAL');
    const lowerExt = mkPeer('LE', 'GB_LOWER', 'EXTERNAL');
    const clientLocal = mkPeer('OC', 'ONVIF_CLIENT', 'LOCAL');
    const clientExt = mkPeer('OE', 'ONVIF_CLIENT', 'EXTERNAL');
    const onvifExt = mkPeer('OD', 'ONVIF_DEVICE', 'EXTERNAL');
    const dynReg: DS2Registration = {
      target: { kind: 'PEER', id: 'DYN1', sceneId: 'S1' },
      origin: 'DYNAMIC_EXTERNAL',
      upperPeerId: 'U1',
      deviceGbId: '34020000001320000555',
      leaseId: 'lease-555',
      upperGeneration: 1,
      authenticated: true,
      channelCount: 1,
      state: { bindingId: 'B-DYN1', peerId: 'U1', generation: 1, gbId: '34020000001320000555', state: 'REGISTERED', heartbeat: 'FRESH', sharedChannels: [] },
    };

    const dir = labDirectory('S1', [dev], [upperLocal, upperLocal2, upperExt, lowerLocal, devExt, lowerExt, clientLocal, clientExt, onvifExt], [dynReg]);
    const mDev = dir.managed.get('DEVICE:D7')!;
    const mLower = dir.managed.get('PEER:L1')!;
    const mDevExt = dir.managed.get('PEER:DE')!;
    const mLowerExt = dir.managed.get('PEER:LE')!;
    const mOnvifExt = dir.managed.get('PEER:OD')!;
    const mDyn = [...dir.managed.values()].find(m => m.group === 'DYNAMIC_EXTERNAL')!;

    expect(mDev.group).toBe('LOCAL_DEVICE');
    expect(mLower.group).toBe('LOCAL_LOWER');
    expect(mDevExt.group).toBe('EXTERNAL_MANAGED');
    expect(mDyn.group).toBe('DYNAMIC_EXTERNAL');

    // 9 legal paths
    expect(legalSides({ protocol: 'GB28181', managed: mDev, controller: upperLocal })).toBe(true);       // C1
    expect(legalSides({ protocol: 'GB28181', managed: mDev, controller: upperExt })).toBe(true);         // C2
    expect(legalSides({ protocol: 'GB28181', managed: mDevExt, controller: upperLocal })).toBe(true);    // C3 (saved)
    expect(legalSides({ protocol: 'GB28181', managed: mDyn, controller: upperLocal })).toBe(true);       // C3/C6 (dynamic)
    expect(legalSides({ protocol: 'GB28181', managed: mLower, controller: upperLocal })).toBe(true);     // C4
    expect(legalSides({ protocol: 'GB28181', managed: mLower, controller: upperExt })).toBe(true);       // C5
    expect(legalSides({ protocol: 'GB28181', managed: mLowerExt, controller: upperLocal })).toBe(true);  // C6
    expect(legalSides({ protocol: 'ONVIF', managed: mDev, controller: clientLocal })).toBe(true);        // C7a
    expect(legalSides({ protocol: 'ONVIF', managed: mOnvifExt, controller: clientLocal })).toBe(true);   // C7b
    expect(legalSides({ protocol: 'ONVIF', managed: mDev, controller: clientExt })).toBe(true);          // C8

    // Illegal combinations blocked
    expect(legalSides({ protocol: 'GB28181', managed: mDevExt, controller: upperExt })).toBe(false);     // double external
    expect(legalSides({ protocol: 'GB28181', managed: mLowerExt, controller: upperExt })).toBe(false);   // double external
    expect(legalSides({ protocol: 'ONVIF', managed: mOnvifExt, controller: clientExt })).toBe(false);    // double external
    expect(legalSides({ protocol: 'GB28181', managed: mDyn, controller: upperExt })).toBe(false);        // dynamic -> external
    expect(legalSides({ protocol: 'GB28181', managed: mDyn, controller: upperLocal2 })).toBe(false);     // dynamic -> WRONG local upper!
    expect(legalSides({ protocol: 'GB28181', managed: mDev, controller: clientLocal })).toBe(false);     // cross-protocol
    expect(legalSides({ protocol: 'ONVIF', managed: mLower, controller: clientLocal })).toBe(false);     // GB lower in ONVIF
    expect(legalSides({ protocol: 'GB28181', managed: mOnvifExt, controller: upperLocal })).toBe(false); // ONVIF device in GB
  });

  it('新建配对弹窗按 4 组分组列出左栏候选，选中动态注册项自动锁定所属上级且要求确认角色', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    const mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
    useInstanceStore().offlineMock = true;
    useInstanceStore().viewId = 'view-modal';
    useSceneStore().currentSceneId = 'scene-default';

    // Add a local lower, external GB device, second local upper, and a dynamic registration on peer-gb-upper-local
    await ds2Client.executeAndWait('createPeer', {
      pathParams: { sceneId: 'scene-default' },
      body: { name: '本地测试下级', source: 'LOCAL', role: 'GB_LOWER' },
    });
    await ds2Client.executeAndWait('createPeer', {
      pathParams: { sceneId: 'scene-default' },
      body: { name: '外部固定枪机', source: 'EXTERNAL', role: 'GB_DEVICE', targetRef: 'camera-test' },
    });
    await ds2Client.executeAndWait('createPeer', {
      pathParams: { sceneId: 'scene-default' },
      body: { name: '本地测试上级丙', source: 'LOCAL', role: 'GB_UPPER' },
    });
    mock.registerExternalDynamic({
      sceneId: 'scene-default',
      upperPeerId: 'peer-gb-upper-local',
      deviceGbId: '34020000001320000333',
      targetId: 'dyn-modal-333',
      remoteAddress: { ip: '127.0.0.33', port: 15033 },
    });

    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/lab', component: ProtocolLabView }, { path: '/peers', component: { template: '<div/>' } }],
    });
    await router.push('/lab');
    const wrapper = mount(RouterView, {
      attachTo: document.body,
      global: { plugins: [pinia, router, Antd], stubs: { PreviewPlayer: true } },
    });
    await flushPromises();

    await wrapper.get('[data-testid="lab-new-tab-btn"]').trigger('click');
    await flushPromises();

    const selectors = document.querySelectorAll<HTMLElement>('.ant-modal .ant-select-selector');
    selectors[0].dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    await flushPromises();

    const groupTitles = [...document.querySelectorAll('.ant-select-item-group')].map(n => n.textContent?.trim());
    expect(groupTitles).toEqual(['本地模拟设备', '本地国标下级', '外部设备或下级', '动态注册项']);

    // Select the dynamic registration item
    const dynOption = [...document.querySelectorAll<HTMLElement>('.ant-select-item-option')]
      .find(o => o.textContent?.includes('34020000001320000333'))!;
    expect(dynOption).toBeDefined();
    dynOption.click();
    await flushPromises();

    // Controller must be auto-locked to peer-gb-upper-local (disabled!)
    expect(document.querySelector('[data-testid="pair-modal-controller-select"] .ant-select-disabled, [data-testid="pair-modal-controller-select"].ant-select-disabled')).not.toBeNull();
    expect(document.body.textContent).toContain('动态注册租约已锁定所属上级');

    // Submit disabled until role explicitly chosen
    const okBtn = el<HTMLButtonElement>('.ant-modal-footer .ant-btn-primary');
    expect(okBtn.disabled).toBe(true);

    // Choose GB_DEVICE role
    document.querySelector<HTMLInputElement>('[data-testid="pair-modal-managed-role"] input[value="GB_DEVICE"]')!.click();
    await flushPromises();
    expect(okBtn.disabled).toBe(false);

    okBtn.click();
    await flushPromises();
    await flushPromises();
    expect(useLabStore().activeTab?.lab.pair).toMatchObject({
      protocol: 'GB28181',
      initiator: { kind: 'PEER', id: 'dyn-modal-333' },
      responder: { kind: 'PEER', id: 'peer-gb-upper-local' },
      managedRole: 'GB_DEVICE',
    });
  });
});

// ============================================================================
// 4. 双栏自适应（C1 / C2 / C5 / C8 / C3 / C6 / C7b）与入站观测
// ============================================================================

describe('双栏自适应实验室：外部主控入站观测与外部被管只读', () => {
  it('C2 外部主控端隐藏所有代查/代播/代控/伪造超时操作，并展示 EXTERNAL_INBOUND 会话、本地发送证据、诊断视图与手工标注', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    const mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
    useInstanceStore().offlineMock = true;
    useInstanceStore().viewId = 'view-c2';
    useSceneStore().currentSceneId = 'scene-default';

    // Record a real EXTERNAL_INBOUND session WITHOUT labId (matching C2 device + external upper)
    const inbound = mock.recordExternalInboundSession({
      sceneId: 'scene-default',
      deviceId: 'dev-ipc-001',
      channelId: 'ch-dev-ipc-001-01',
      peerId: 'peer-ext-voglander',
      protocol: 'GB28181',
      sender: { packets: 420, bytes: 512000, kbps: 2048, firstPacketAt: '2026-12-26T10:00:01Z' },
    });

    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/lab', component: ProtocolLabView }],
    });
    await router.push('/lab?deviceId=dev-ipc-001&controllerPeerId=peer-ext-voglander&channelId=ch-dev-ipc-001-01');
    const wrapper = mount(RouterView, {
      attachTo: document.body,
      global: { plugins: [pinia, router, Antd], stubs: { PreviewPlayer: true } },
    });
    await flushPromises();
    await flushPromises();

    const right = wrapper.get('[data-testid="lab-right-pane"]');
    const rightText = right.text();
    // Guidance to operate in external system
    expect(right.find('[data-testid="lab-external-guidance"]').exists()).toBe(true);
    expect(rightText).toContain('外部系统');
    // Completely hide remote query, play, PTZ, subscribe, fake first-packet timeout, and stopSession for EXTERNAL_INBOUND
    expect(right.find('[data-testid="lab-play-btn"]').exists()).toBe(false);
    expect(right.find('[data-testid="lab-stop-session-btn"]').exists()).toBe(false);
    expect(rightText).not.toMatch(/目录\/能力查询|媒体配置查询|发起点播|验证首包超时|停播释放/);
    // Show EXTERNAL_INBOUND session & local sender evidence & receiverObservation=UNAVAILABLE
    expect(right.find('[data-testid="lab-inbound-sessions"]').exists()).toBe(true);
    expect(rightText).toContain('EXTERNAL_INBOUND');
    expect(rightText).toContain(inbound.sessionId);
    expect(rightText).toContain('420');
    expect(rightText).toContain('UNAVAILABLE');
    // Diagnostic view status & manual step annotation present
    expect(right.find('[data-testid="lab-external-diagnostic-view"]').exists()).toBe(true);
  });

  it('C3/C6 动态外部被管端左栏只读（无本地启停/故障），允许选目录通道与手工标注，右栏本地主控按能力显示查询与点播', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    const mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
    useInstanceStore().offlineMock = true;
    useInstanceStore().viewId = 'view-c3';
    useSceneStore().currentSceneId = 'scene-default';

    const dyn = mock.registerExternalDynamic({
      sceneId: 'scene-default',
      upperPeerId: 'peer-gb-upper-local',
      deviceGbId: '34020000001320000901',
      targetId: 'dyn-c3-901',
      resolvedRole: 'GB_DEVICE',
      remoteAddress: { ip: '127.0.0.91', port: 15091 },
      catalogComplete: true,
      catalogChannels: [
        {
          target: { kind: 'CHANNEL', id: 'ext-cam-1', channelId: 'ext-cam-1', sceneId: 'scene-default', peerId: 'dyn-c3-901' },
          name: '外部大门枪机',
          sharedCode: '34020000001310000901',
          online: true,
        },
      ],
    });

    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/lab', component: ProtocolLabView }],
    });
    await router.push(
      `/lab?sceneId=scene-default&protocol=GB28181&managedPeerId=dyn-c3-901&controllerPeerId=peer-gb-upper-local&bindingId=${dyn.bindingId}&leaseId=${dyn.leaseId}&upperGeneration=${dyn.upperGeneration}&managedRole=GB_DEVICE&origin=DYNAMIC_EXTERNAL`,
    );
    const wrapper = mount(RouterView, {
      attachTo: document.body,
      global: { plugins: [pinia, router, Antd], stubs: { PreviewPlayer: true } },
    });
    await flushPromises();
    await flushPromises();

    const left = wrapper.get('[data-testid="lab-left-pane"]');
    const right = wrapper.get('[data-testid="lab-right-pane"]');

    // Left pane is read-only: NO local power/fault/alarm/registration buttons
    expect(left.text()).toContain('只读');
    expect(left.text()).not.toMatch(/发送注册|触发报警|模拟断流|设备停机/);
    expect(left.find('[data-testid="lab-external-channel-select"]').exists()).toBe(true);

    // Right pane local controller can query catalog
    const queryBtn = right.findAll('button').find(b => b.text().includes('目录/能力查询'))!;
    expect(queryBtn).toBeDefined();
    expect(queryBtn.attributes('disabled')).toBeUndefined();
    await queryBtn.trigger('click');
    await flushPromises();
    await flushPromises();
    expect(mock.requestLog.some(r => r.operationId === 'query')).toBe(true);

    // Select approved catalog channel from left pane selector -> opens channel-scoped lab and enables play!
    left.get('[data-testid="lab-external-channel-select"] .ant-select-selector').element
      .dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    await flushPromises();
    const chOpt = [...document.querySelectorAll<HTMLElement>('.ant-select-item-option')].find(o => o.textContent?.includes('外部大门枪机'))!;
    expect(chOpt).toBeDefined();
    chOpt.click();
    await flushPromises();
    await flushPromises();

    expect(useLabStore().activeTab?.lab.pair.channelId).toBe('ext-cam-1');
    expect(right.get('[data-testid="lab-play-btn"]').attributes('disabled')).toBeUndefined();
  });

  it('C5 本地下级↔外部上级与 C8 本地 ONVIF↔外部客户端均隐藏代发操作并展示 EXTERNAL_INBOUND 入站会话', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    const mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
    useInstanceStore().offlineMock = true;
    useInstanceStore().viewId = 'view-c5-c8';
    useSceneStore().currentSceneId = 'scene-default';

    // C8: create external ONVIF client + record inbound RTSP session
    const extOnvif = await ds2Client.executeAndWait('createPeer', {
      pathParams: { sceneId: 'scene-default' },
      body: { name: '外部 ONVIF 观察端', source: 'EXTERNAL', role: 'ONVIF_CLIENT', targetRef: 'client-test' },
    });
    const inbOnvif = mock.recordExternalInboundSession({
      sceneId: 'scene-default',
      deviceId: 'dev-ipc-001',
      channelId: 'ch-dev-ipc-001-01',
      peerId: extOnvif.peerId!,
      protocol: 'ONVIF',
      sender: { packets: 88, bytes: 96000, kbps: 1024 },
    });

    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/lab', component: ProtocolLabView }],
    });
    await router.push(`/lab?protocol=ONVIF&deviceId=dev-ipc-001&controllerPeerId=${extOnvif.peerId}&channelId=ch-dev-ipc-001-01`);
    const wrapper = mount(RouterView, {
      attachTo: document.body,
      global: { plugins: [pinia, router, Antd], stubs: { PreviewPlayer: true } },
    });
    await flushPromises();
    await flushPromises();

    const rightC8 = wrapper.get('[data-testid="lab-right-pane"]');
    expect(rightC8.find('[data-testid="lab-external-guidance"]').exists()).toBe(true);
    expect(rightC8.find('[data-testid="lab-play-btn"]').exists()).toBe(false);
    expect(rightC8.text()).toContain('EXTERNAL_INBOUND');
    expect(rightC8.text()).toContain(inbOnvif.sessionId);
    expect(rightC8.text()).toContain('88');
    expect(rightC8.text()).toContain('UNAVAILABLE');
    expect(rightC8.text()).not.toMatch(/媒体配置查询|发起点播|验证首包超时/);

    // C5: create local lower bound to external upper + record inbound session
    const lowerOp = await ds2Client.executeAndWait('createPeer', {
      pathParams: { sceneId: 'scene-default' },
      body: {
        name: '本地级联下级',
        source: 'LOCAL',
        role: 'GB_LOWER',
        sharedSources: [{ channelId: 'L-CH1', deviceId: 'dev-ipc-001', sourceChannelId: 'ch-dev-ipc-001-01' }],
        uppers: [{ peerId: 'peer-ext-voglander' }],
      },
    });
    await ds2Client.executeAndWait('peerPower', {
      pathParams: { sceneId: 'scene-default', peerId: lowerOp.peerId! },
      body: { action: 'START' },
    });
    const inbC5 = mock.recordExternalInboundSession({
      sceneId: 'scene-default',
      managedPeerId: lowerOp.peerId!,
      channelId: 'L-CH1',
      peerId: 'peer-ext-voglander',
      protocol: 'GB28181',
      sender: { packets: 310, bytes: 380000, kbps: 1800 },
    });

    await router.push(`/lab?protocol=GB28181&managedPeerId=${lowerOp.peerId}&controllerPeerId=peer-ext-voglander&channelId=L-CH1`);
    await flushPromises();
    await flushPromises();

    const leftC5 = wrapper.get('[data-testid="lab-left-pane"]');
    const rightC5 = wrapper.get('[data-testid="lab-right-pane"]');
    expect(leftC5.text()).toContain('本地下级');
    expect(leftC5.text()).toContain('发送注册');
    expect(rightC5.find('[data-testid="lab-play-btn"]').exists()).toBe(false);
    expect(rightC5.text()).toContain('EXTERNAL_INBOUND');
    expect(rightC5.text()).toContain(inbC5.sessionId);
    expect(rightC5.text()).toContain('310');
  });

  it('C7b 外部 ONVIF 设备左栏只读、允许选 Profile，右栏本地 ONVIF 客户端按能力展示查询与点播', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    useSceneStore().currentSceneId = 'S1';
    useInstanceStore().viewId = 'V1';
    const extOnvifDev: DS2Peer = {
      revision: 1, activeRevision: 1, applyState: 'ACTIVE',
      saved: { name: '外部ONVIF球机', source: 'EXTERNAL', role: 'ONVIF_DEVICE', address: { ip: '127.0.0.8', port: 18080, scheme: 'HTTP' } },
      active: { name: '外部ONVIF球机', source: 'EXTERNAL', role: 'ONVIF_DEVICE', address: { ip: '127.0.0.8', port: 18080, scheme: 'HTTP' } },
      status: { peerId: 'EXT-OD', sceneId: 'S1', name: '外部ONVIF球机', source: 'EXTERNAL', role: 'ONVIF_DEVICE', state: 'EXTERNAL', associations: [] },
    };
    const localClient: DS2Peer = {
      revision: 1, activeRevision: 1, applyState: 'ACTIVE',
      saved: { name: '本地ONVIF客户端', source: 'LOCAL', role: 'ONVIF_CLIENT' },
      active: { name: '本地ONVIF客户端', source: 'LOCAL', role: 'ONVIF_CLIENT' },
      status: { peerId: 'LOC-OC', sceneId: 'S1', name: '本地ONVIF客户端', source: 'LOCAL', role: 'ONVIF_CLIENT', state: 'READY', associations: [] },
    };
    const labC7b: DS2Lab = {
      labId: 'LAB-C7B', sceneId: 'S1', viewId: 'V1', openedAt: '2026-12-26T10:00:00Z',
      pair: { protocol: 'ONVIF', initiator: { kind: 'PEER', id: 'LOC-OC', sceneId: 'S1' }, responder: { kind: 'PEER', id: 'EXT-OD', sceneId: 'S1' }, channelId: 'P-CH1', profileToken: 'Profile_1' },
      sessionIds: [], activeFaultIds: [], captureIds: [], externalView: 'NOT_APPLICABLE' as unknown as Record<string, unknown>,
    };
    ds2Client.setTransport(async req => {
      const op = req.operation.operationId;
      if (op === 'devices') return page();
      if (op === 'peers') return page(extOnvifDev.status, localClient.status);
      if (op === 'peer') return reply(req.url.endsWith('/EXT-OD') ? extOnvifDev : localClient);
      if (op === 'labs') return page(labC7b);
      if (op === 'sessions') return page();
      if (op === 'timeline') return reply({ items: [], earliestSeq: 0, lastSeq: 0, nextAfter: 0 });
      if (op === 'capabilities') {
        return page(...['query', 'play', 'remotePtz', 'subscribe', 'stopSession', 'openPreview']
          .map(action => ({ action, available: true, support: 'CONDITIONAL' })));
      }
      return page();
    });

    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/lab', component: ProtocolLabView }],
    });
    await router.push('/lab?labId=LAB-C7B');
    const wrapper = mount(RouterView, {
      attachTo: document.body,
      global: { plugins: [pinia, router, Antd], stubs: { PreviewPlayer: true } },
    });
    await flushPromises();

    const left = wrapper.get('[data-testid="lab-left-pane"]');
    const right = wrapper.get('[data-testid="lab-right-pane"]');
    expect(left.text()).toContain('外部只读');
    expect(left.text()).not.toMatch(/发送注册|触发报警|模拟断流|设备停机/);
    expect(left.find('[data-testid="lab-external-channel-select"]').exists()).toBe(true);
    expect(right.get('[data-testid="lab-play-btn"]').attributes('disabled')).toBeUndefined();
    expect(right.find('[data-testid="ptz-control-panel"]').exists()).toBe(true);
  });
});

// ============================================================================
// 5. 媒体页精确 sessionId 回读、分层证据与切标签/切通道竞态防护 + 独立释放动作
// ============================================================================

describe('媒体页精确 sessionId 回读、竞态防护与独立释放动作', () => {
  it('按精确 sessionId 回读并区分发送、接收、解复用(DEMUX)、解码、呈现与 receiverObservation=UNAVAILABLE，切换标签取消旧请求防止覆盖', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    useSceneStore().currentSceneId = 'S1';
    useInstanceStore().viewId = 'V1';

    const dev = structuredClone(deviceSample);
    const upper: DS2Peer = {
      revision: 1, activeRevision: 1, applyState: 'ACTIVE',
      saved: { name: '本地上级甲', source: 'LOCAL', role: 'GB_UPPER' },
      active: { name: '本地上级甲', source: 'LOCAL', role: 'GB_UPPER' },
      status: { peerId: 'P1', sceneId: 'S1', name: '本地上级甲', source: 'LOCAL', role: 'GB_UPPER', state: 'READY', generation: 1, associations: [] },
    };
    const extUpper: DS2Peer = {
      revision: 1, activeRevision: 1, applyState: 'ACTIVE',
      saved: { name: '外部上级乙', source: 'EXTERNAL', role: 'GB_UPPER', targetRef: 'voglander' },
      active: { name: '外部上级乙', source: 'EXTERNAL', role: 'GB_UPPER', targetRef: 'voglander' },
      status: { peerId: 'P-EXT', sceneId: 'S1', name: '外部上级乙', source: 'EXTERNAL', role: 'GB_UPPER', state: 'EXTERNAL', associations: [] },
    };
    const labA: DS2Lab = {
      labId: 'LAB-A', sceneId: 'S1', viewId: 'V1', openedAt: '2026-12-26T10:00:00Z',
      pair: { protocol: 'GB28181', initiator: { kind: 'DEVICE', id: 'D7', sceneId: 'S1' }, responder: { kind: 'PEER', id: 'P1', sceneId: 'S1' }, channelId: 'C1' },
      sessionIds: ['SESS-A'], activeFaultIds: [], captureIds: [], externalView: 'NOT_APPLICABLE' as unknown as Record<string, unknown>,
    };
    const labB: DS2Lab = {
      labId: 'LAB-B', sceneId: 'S1', viewId: 'V1', openedAt: '2026-12-26T10:00:01Z',
      pair: { protocol: 'GB28181', initiator: { kind: 'DEVICE', id: 'D7', sceneId: 'S1' }, responder: { kind: 'PEER', id: 'P-EXT', sceneId: 'S1' }, channelId: 'C1' },
      sessionIds: ['SESS-B'], activeFaultIds: [], captureIds: [], externalView: 'UNSELECTED' as unknown as Record<string, unknown>,
    };
    const sessA: DS2Session = {
      runId: 'R1', sessionId: 'SESS-A', operationId: 'OP-A', sceneId: 'S1', generation: 1, labId: 'LAB-A',
      target: { kind: 'CHANNEL', id: 'C1', sceneId: 'S1', deviceId: 'D7' }, peerId: 'P1',
      type: 'LIVE', protocol: 'GB28181', transport: 'UDP', state: 'ACTIVE', startedAt: '2026-12-26T10:00:02Z',
      initiatedBy: 'LOCAL_CONTROLLER', receiverObservation: 'OBSERVED',
      sender: { packets: 120, bytes: 150000, kbps: 1200 },
      receiver: { packets: 118, bytes: 147500, kbps: 1180, decodedFrames: 30, firstFrameAt: '2026-12-26T10:00:03Z' },
      stages: [
        { phase: 'SIGNAL', name: 'SIGNAL', state: 'SUCCEEDED' },
        { phase: 'SEND', name: 'SEND', state: 'SUCCEEDED' },
        { phase: 'FIRST_PACKET', name: 'FIRST_PACKET', state: 'SUCCEEDED' },
        { phase: 'DECODE', name: 'DECODE', state: 'SUCCEEDED' },
        { phase: 'PRESENT', name: 'PRESENT', state: 'UNCONFIRMED' },
      ],
    };
    const sessB: DS2Session = {
      runId: 'R1', sessionId: 'SESS-B', operationId: 'OP-B', sceneId: 'S1', generation: 1, labId: 'LAB-B',
      target: { kind: 'CHANNEL', id: 'C1', sceneId: 'S1', deviceId: 'D7' }, peerId: 'P-EXT',
      type: 'LIVE', protocol: 'GB28181', transport: 'UDP', state: 'ACTIVE', startedAt: '2026-12-26T10:00:05Z',
      initiatedBy: 'EXTERNAL_INBOUND', receiverObservation: 'UNAVAILABLE',
      sender: { packets: 256, bytes: 320000, kbps: 2048 },
      stages: [
        { phase: 'SIGNAL', name: 'SIGNAL', state: 'SUCCEEDED' },
        { phase: 'SEND', name: 'SEND', state: 'SUCCEEDED' },
        { phase: 'FIRST_PACKET', name: 'FIRST_PACKET', state: 'UNCONFIRMED' },
        { phase: 'DECODE', name: 'DECODE', state: 'UNCONFIRMED' },
        { phase: 'PRESENT', name: 'PRESENT', state: 'UNCONFIRMED' },
      ],
    };

    const sessADeferred = deferred<DS2TransportResponse>();
    let sessASignal: AbortSignal | undefined;
    let sessAFetchCount = 0;
    const sessionCalls: string[] = [];

    ds2Client.setTransport(async req => {
      const op = req.operation.operationId;
      if (op === 'devices') return page(dev.status);
      if (op === 'device') return reply(dev);
      if (op === 'peers') return page(upper.status, extUpper.status);
      if (op === 'peer') return reply(req.url.endsWith('/P1') ? upper : extUpper);
      if (op === 'labs') return page(labA, labB);
      if (op === 'sessions') return page(sessA, sessB);
      if (op === 'session') {
        const sid = req.url.split('/').pop()!;
        sessionCalls.push(sid);
        if (sid === 'SESS-A') {
          sessAFetchCount += 1;
          if (sessAFetchCount === 1) {
            sessASignal = req.signal;
            return sessADeferred.promise;
          }
          return reply(sessA);
        }
        return reply(sessB);
      }
      if (op === 'timeline') {
        if (req.url.includes('labId=LAB-A')) {
          return reply({
            items: [
              {
                evidenceId: 'EV-DEMUX-A', seq: 1, runId: 'R1', sceneId: 'S1', labId: 'LAB-A', sessionId: 'SESS-A',
                at: '2026-12-26T10:00:02Z', elapsedMs: 12, protocol: 'RTP', observation: 'CONFIRMED', phase: 'FIRST_PACKET',
                checkpoint: 'DEMUX', decoder: 'H264/PS-Demuxer', message: 'PS 解复用确认 H264 IDR',
                actor: { kind: 'DEVICE', id: 'D7', sceneId: 'S1' }, recipient: { kind: 'PEER', id: 'P1', sceneId: 'S1' },
                fields: [{ key: 'codec', value: 'H264' }],
              },
            ],
            earliestSeq: 1, lastSeq: 1, nextAfter: 1, history: 'COMPLETE',
          });
        }
        return reply({ items: [], earliestSeq: 0, lastSeq: 0, nextAfter: 0, history: 'COMPLETE' });
      }
      if (op === 'capabilities') {
        return page(...['query', 'play', 'remotePtz', 'stopSession', 'power', 'recoverFault', 'openPreview']
          .map(action => ({ action, available: true, support: 'SUPPORTED' })));
      }
      return page();
    });

    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/lab', component: ProtocolLabView }],
    });
    await router.push('/lab?labId=LAB-A');
    const wrapper = mount(RouterView, {
      attachTo: document.body,
      global: { plugins: [pinia, router, Antd], stubs: { PreviewPlayer: true } },
    });
    await flushPromises();

    // SESS-A exact sessionId read is in flight!
    expect(sessionCalls).toContain('SESS-A');
    expect(sessASignal).toBeDefined();
    expect(sessASignal?.aborted).toBe(false);

    // Switch tab to LAB-B BEFORE SESS-A resolves!
    await useLabStore().selectTab('LAB-B');
    await flushPromises();

    // Old SESS-A request MUST be aborted via AbortController!
    expect(sessASignal?.aborted).toBe(true);
    expect(sessionCalls).toContain('SESS-B');

    // Now resolve the stale SESS-A response late — it MUST NOT overwrite LAB-B's SESS-B media panel!
    sessADeferred.resolve(reply(sessA));
    await flushPromises();

    const mediaPanelB = wrapper.get('[data-testid="lab-media-evidence"]');
    expect(mediaPanelB.text()).toContain('SESS-B');
    expect(mediaPanelB.text()).toContain('256');
    expect(mediaPanelB.text()).toContain('UNAVAILABLE');
    expect(mediaPanelB.text()).not.toContain('SESS-A');
    expect(mediaPanelB.text()).not.toContain('147500');

    // Switch back to LAB-A and verify fresh SESS-A read shows SEND, RECEIVER, DEMUX, DECODE, PRESENT distinctly
    await useLabStore().selectTab('LAB-A');
    await flushPromises();
    const mediaPanelA = wrapper.get('[data-testid="lab-media-evidence"]');
    expect(mediaPanelA.text()).toContain('SESS-A');
    expect(mediaPanelA.text()).toContain('120');
    expect(mediaPanelA.text()).toContain('118');
    expect(mediaPanelA.text()).toContain('DEMUX');
    expect(mediaPanelA.text()).toContain('H264/PS-Demuxer');
    expect(mediaPanelA.text()).toContain('30');
    expect(mediaPanelA.text()).toContain('未确认');
  });

  it('closeLab、stopSession、recoverFault、设备停机保持各自独立按钮与独立请求', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    const mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
    useInstanceStore().offlineMock = true;
    useInstanceStore().viewId = 'view-indep';
    useSceneStore().currentSceneId = 'scene-default';

    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/lab', component: ProtocolLabView }],
    });
    await router.push('/lab?deviceId=dev-ptz-002&controllerPeerId=peer-gb-upper-local&channelId=ch-dev-ptz-002-01');
    const wrapper = mount(RouterView, {
      attachTo: document.body,
      global: { plugins: [pinia, router, Antd], stubs: { PreviewPlayer: true } },
    });
    await flushPromises();
    await flushPromises();

    // Verify independent device stop button sends power(STOP) only (not closeLab / stopSession)
    const stopDevBtn = wrapper.get('[data-testid="lab-device-stop-btn"]');
    const before = mock.requestLog.length;
    await stopDevBtn.trigger('click');
    await flushPromises();
    await flushPromises();
    const afterStopDev = mock.requestLog.slice(before).filter(r => r.method === 'POST');
    expect(afterStopDev.map(r => r.operationId)).toEqual(['power']);
    expect(afterStopDev[0].body).toEqual({ action: 'STOP' });
    // Tab is still open after stopping device!
    expect(useLabStore().tabs).toHaveLength(1);

    // Independent closeLab only closes view without calling stopSession or power
    const beforeClose = mock.requestLog.length;
    await wrapper.get('button[aria-label="关闭标签"]').trigger('click');
    await flushPromises();
    await flushPromises();
    const afterClose = mock.requestLog.slice(beforeClose).filter(r => r.method === 'POST');
    expect(afterClose.map(r => r.operationId)).toEqual(['closeLab']);
  });
});
