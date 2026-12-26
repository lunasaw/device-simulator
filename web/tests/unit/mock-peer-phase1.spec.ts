import { execFileSync } from 'node:child_process';
import { resolve } from 'node:path';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { DS2Client, type DS2InvokeOptions } from '@/api/client';
import type { DS2OperationId } from '@/api/catalog';
import { createOfflineMockTransport } from '@/api/mock-transport';

const sceneId = 'scene-default';
const upper = 'peer-gb-upper-local';
const external = 'peer-ext-voglander';
const clientId = 'peer-onvif-client-local';
const deviceId = 'dev-ptz-002';
const channelId = 'ch-dev-ptz-002-01';
const local = { source: 'LOCAL', role: 'GB_UPPER', name: '上级' };
const controller = { kind: 'PEER', id: upper, sceneId };
const target = { kind: 'DEVICE', id: deviceId, sceneId };
const gb = { initiator: target, responder: controller, protocol: 'GB28181' };
const onvif = { initiator: { ...controller, id: clientId }, responder: target, protocol: 'ONVIF' };
const path = (peerId: string) => ({ sceneId, peerId });
const client = new DS2Client();
let mock: ReturnType<typeof createOfflineMockTransport>;
beforeEach(() => {
  mock = createOfflineMockTransport();
  client.configure({ token: 'mock-private-token' });
  client.setTransport(mock.transport);
});

const read = (action: DS2OperationId, ids: Record<string, string> = {}, query?: DS2InvokeOptions['query']) =>
  client.invoke<any>(action, { pathParams: { sceneId, ...ids }, query });
const write = (action: DS2OperationId, body: object, ids: Record<string, string> = {}, opts: DS2InvokeOptions = {}) =>
  client.executeAndWait(action, { pathParams: { sceneId, ...ids }, body, ...opts });
const create = async (config: object) => {
  const op = await write('createPeer', config);
  expect(op.results[0]).toMatchObject({ target: { kind: 'PEER', sceneId, id: expect.any(String) } });
  return op.peerId!;
};
const open = async (pair: object, viewId = 'test') => (await write('openLab', { viewId, pair })).labId!;
async function planned(action: DS2OperationId, body: object, ids: Record<string, string>, revision?: number) {
  const options = { pathParams: { sceneId, ...ids }, body, revision };
  const plan = await client.preview(action, options);
  expect(plan.executable).toBe(true);
  return client.executeAndWait(action, { ...options, planId: plan.planId, confirm: plan.requiresConfirmation ? 'YES' : undefined });
}

describe('rc.4 peer configuration in isolated DS2 transports', () => {
  it('returns flat PeerState rows, separate snapshots and no secret in any read or request log', async () => {
    const config = { ...local, password: 'mock-write-only', gbId: '34020000002000000017' };
    const op = await write('createPeer', config, {}, { idempotencyKey: 'create-one' });
    const rows = await read('peers', {}, { source: 'LOCAL', role: 'GB_UPPER', name: '上级' });
    const detail = await read('peer', path(op.peerId!));
    expect(JSON.stringify([op, rows, detail, mock.requestLog])).not.toMatch(/mock-write-only|mock-private-token/);
    expect(rows.items).toContainEqual(expect.objectContaining({ peerId: op.peerId, ...local, state: 'STOPPED' }));
    expect(rows.items.every((row: any) => !row.saved && !row.status && row.role === 'GB_UPPER')).toBe(true);
    expect(detail.active).toMatchObject({ authMode: 'DIGEST', registrationPolicy: 'OPEN', realm: '3402000000',
      passwordConfigured: true, credentialReady: true });
    detail.active.name = 'mutated';
    expect((await read('peer', path(op.peerId!))).active.name).toBe(local.name);
    expect((await read('byRequest', { requestId: 'create-one' })).operationId).toBe(op.operationId);
    expect((await write('createPeer', config, {}, { idempotencyKey: 'create-one' })).operationId).toBe(op.operationId);
    await expect(write('createPeer', { ...config, password: 'changed-secret' }, {}, { idempotencyKey: 'create-one' }))
      .rejects.toMatchObject({ status: 409, code: 'IDEMPOTENCY_CONFLICT' });
    expect(JSON.stringify(mock.requestLog)).not.toContain('changed-secret');
    mock.reset();
    await expect(read('peer', path(op.peerId!))).rejects.toMatchObject({ status: 404 });
  });

  it.each([
    [{ ...local, role: 'GB_DEVICE' }, 'ROLE_MISMATCH'],
    [{ ...local, role: 'ONVIF_DEVICE' }, 'ROLE_MISMATCH'],
    [{ ...local, registrationPolicy: 'ALLOWLIST' }, 'INVALID_INPUT'],
    [{ ...local, registrationPolicy: 'ALLOWLIST', allowlistRef: 'missing' }, 'MISSING_REFERENCE'],
    [{ ...local, password: 'x', authMode: 'NONE' }, 'INVALID_INPUT'],
    [{ ...local, password: 'x', credentialRef: 'missing' }, 'MISSING_REFERENCE'],
    [{ ...local, passwordConfigured: true }, 'INVALID_INPUT'],
    [{ ...local, network: { mode: 'SHARED_IP', advertisedIp: '0.0.0.0' } }, 'TARGET_DENIED'],
    [{ ...local, network: { mode: 'SHARED_IP', transport: 'TCP' } }, 'UNSUPPORTED'],
    [{ ...local, source: 'EXTERNAL', targetRef: 'unknown' }, 'TARGET_DENIED'],
    [{ ...local, source: 'EXTERNAL', role: 'GB_LOWER', upperPeerId: clientId, gbId: '34020000001320000008' }, 'ROLE_MISMATCH'],
    [{ ...local, source: 'EXTERNAL', targetRef: 'voglander-dev-sip', address: { ip: '127.0.0.1', port: 5090 } }, 'INVALID_INPUT'],
    [{ ...local, source: 'EXTERNAL', role: 'ONVIF_CLIENT', address: { ip: '127.0.0.1', port: 80, scheme: 'HTTP' } }, 'INVALID_INPUT'],
  ] as const)('rejects %j before writing', async (config, code) => {
    const before = await read('peers');
    await expect(write('createPeer', config)).rejects.toMatchObject({ code });
    expect((await read('peers')).items).toEqual(before.items);
    expect((await read('operations')).items).toHaveLength(0);
  });

  it('checks address.ip on create and replacement, and cannot power or discover an external ONVIF device', async () => {
    const address = { ip: '127.0.0.7', port: 8080, scheme: 'HTTP', path: '/onvif/device_service' };
    const config = { name: '外部 IPC', role: 'ONVIF_DEVICE', source: 'EXTERNAL', address };
    for (const ip of ['0.0.0.0', '10.0.0.1']) {
      await expect(write('createPeer', { ...config, address: { ...address, ip } })).rejects.toMatchObject({
        status: 403, code: 'TARGET_DENIED', payload: { error: { field: '/address/ip' } },
      });
    }
    const ids = path(await create(config));
    await expect(write('peerPower', { action: 'START' }, ids)).rejects.toMatchObject({ status: 403, code: 'TARGET_DENIED' });
    await expect(write('discover', { targetRef: 'loopback', timeoutMs: 1000 }, ids)).rejects.toMatchObject({ status: 422 });
    await planned('configurePeer', { config: { ...config, address: { ...address, port: 9090 } }, apply: 'NOW' }, ids, 1);
    expect(await read('peer', ids)).toMatchObject({ active: { address: { ip: address.ip, port: 9090 } }, status: { state: 'EXTERNAL' } });
    await expect(client.preview('configurePeer', { pathParams: ids, revision: 2,
      body: { config: { ...config, address: { ...address, ip: '192.168.1.2' } }, apply: 'NOW' } }))
      .rejects.toMatchObject({ status: 403, payload: { error: { field: '/config/address/ip' } } });
    expect((await read('peer', ids)).revision).toBe(2);
  });

  it('binds preview to the replacement including password, keeps pending config separate, applies and discards', async () => {
    const ids = path(await create({ ...local, password: 'first-secret' }));
    await write('peerPower', { action: 'START' }, ids);
    const config = { ...local, name: '新名称', password: 'second-secret' };
    const body = { config, apply: 'LATER' };
    const opts = { pathParams: ids, revision: 1, body };
    await expect(client.preview('configurePeer', { ...opts, body: { ...body, config: { ...config, role: 'GB_LOWER' } } }))
      .rejects.toMatchObject({ code: 'ROLE_MISMATCH' });
    await expect(client.preview('configurePeer', { ...opts, body: { ...body, config: { ...config, clearPassword: true } } }))
      .rejects.toMatchObject({ code: 'INVALID_INPUT' });
    const plan = await client.preview('configurePeer', opts);
    await expect(write('configurePeer', body, ids, { revision: 1 })).rejects.toMatchObject({ status: 428 });
    await expect(write('configurePeer', { ...body, config: { ...config, password: 'third-secret' } }, ids,
      { revision: 1, planId: plan.planId })).rejects.toMatchObject({ code: 'STALE_PLAN' });
    expect((await read('peer', ids)).revision).toBe(1);
    await write('configurePeer', body, ids, { revision: 1, planId: plan.planId });
    const pending = await read('peer', ids);
    expect(pending).toMatchObject({ revision: 2, activeRevision: 1, applyState: 'PENDING',
      active: { name: local.name }, saved: { name: config.name, passwordConfigured: true } });
    const stale = await client.preview('configurePeer', opts).catch((e) => e);
    expect(stale).toMatchObject({ status: 412, code: 'STALE_REVISION', currentRevision: 2 });
    expect(JSON.stringify([plan, stale, pending, mock.requestLog])).not.toMatch(/(first|second|third)-secret/);
    await planned('applyPeer', { action: 'DISCARD', revision: 2 }, ids, 2);
    const current = await read('peer', ids);
    expect(current.saved).toEqual(current.active);
    expect(current.saved).toMatchObject({ name: local.name, passwordConfigured: true });
    await planned('configurePeer', { config: { ...local, name: '保留' }, apply: 'NOW' }, ids, current.revision);
    const saved = await read('peer', ids);
    expect(saved.active.passwordConfigured).toBe(true);
    await planned('configurePeer', { config: { ...local, clearPassword: true, credentialRef: 'owner' }, apply: 'LATER' }, ids, saved.revision);
    const cleared = await read('peer', ids);
    expect(cleared.active.passwordConfigured).toBe(true);
    expect(cleared.saved.passwordConfigured).toBe(false);
    await planned('applyPeer', { revision: cleared.revision, action: 'APPLY' }, ids, cleared.revision);
    expect((await read('peer', ids)).active).toMatchObject({ passwordConfigured: false, credentialReady: true });
  });

  it('refuses port conflicts and preserves active listener and revision', async () => {
    const network = { mode: 'SHARED_IP', sipPort: 15555, advertisedIp: '127.0.0.2' };
    const ids = path(await create({ ...local, network }));
    await write('peerPower', { action: 'START' }, ids);
    expect((await read('peer', ids)).status).toMatchObject({ state: 'READY', listenAddress: { port: 15555 },
      advertisedAddress: { ip: '127.0.0.2', port: 15555 } });
    await expect(client.preview('configurePeer', { pathParams: ids, revision: 1, body: {
      config: { ...local, network: { ...network, sipPort: 15060 } }, apply: 'NOW' } }))
      .rejects.toMatchObject({ code: 'RESOURCE_CONFLICT' });
    expect(await read('peer', ids)).toMatchObject({ revision: 1, status: { listenAddress: { port: 15555 } } });
  });

  it('protects referenced uppers and deletes only after matching plan and explicit confirmation', async () => {
    const body = { confirm: 'DELETE' };
    await expect(client.preview('deletePeer', { pathParams: path(upper), body, revision: 1 })).rejects.toMatchObject({ status: 409 });
    const ids = path(await create({ ...local, source: 'EXTERNAL', targetRef: 'voglander-dev-sip' }));
    const plan = await client.preview('deletePeer', { pathParams: ids, revision: 1, body });
    expect(plan.requiresConfirmation).toBe(true);
    await expect(write('deletePeer', body, ids, { revision: 1, planId: plan.planId })).rejects.toMatchObject({ status: 428 });
    await write('deletePeer', body, ids, { revision: 1, planId: plan.planId, confirm: 'YES' });
    await expect(read('peer', ids)).rejects.toMatchObject({ status: 404 });
  });
});

describe('pair identity and permission checks', () => {
  it.each([
    { ...gb, initiator: controller, responder: target },
    { ...gb, responder: { ...controller, id: clientId } },
    { ...gb, responder: { ...target, id: 'dev-ipc-001' } },
    { ...gb, managedRole: 'GB_LOWER' },
    { ...onvif, responder: controller },
  ])('does not open an invalid combination %j', async (pair) => {
    await expect(open(pair)).rejects.toMatchObject({ status: 422, code: 'ROLE_MISMATCH' });
    expect((await read('labs')).items).toEqual([]);
    expect((await read('operations')).items).toEqual([]);
  });

  it('rejects cross-scene and missing targets, two external parties and spoofed binding ownership', async () => {
    await expect(open({ ...gb, initiator: { ...target, sceneId: 'scene-empty' } })).rejects.toMatchObject({ status: 403 });
    await expect(open({ ...gb, responder: { ...controller, id: 'gone' } })).rejects.toMatchObject({ status: 404 });
    const camera = await create({ ...local, source: 'EXTERNAL', role: 'GB_DEVICE', upperPeerId: upper, gbId: '34020000001320000009' });
    await expect(open({ ...gb, initiator: { ...controller, id: camera }, responder: { ...controller, id: external } }))
      .rejects.toMatchObject({ code: 'ROLE_MISMATCH' });
    await expect(open({ ...gb, initiator: { ...target, bindingId: 'bind-ipc-1' } })).rejects.toMatchObject({ status: 403 });
    await expect(open({ ...gb, leaseId: 'expired' })).rejects.toMatchObject({ status: 410 });
    expect((await read('labs')).items).toHaveLength(0);
  });

  it('shares role checks with quickPair and never silently adds a channel or alters a binding', async () => {
    const body = { viewId: 'view', protocol: 'GB28181', target, role: 'GB_UPPER' };
    for (const role of ['GB_DEVICE', 'GB_LOWER', 'ONVIF_CLIENT']) {
      await expect(write('quickPair', { ...body, role })).rejects.toMatchObject({ code: 'ROLE_MISMATCH' });
    }
    await expect(write('quickPair', { ...body, target: controller })).rejects.toMatchObject({ code: 'ROLE_MISMATCH' });
    expect((await read('peers')).total).toBe(3);
    const op = await write('quickPair', body);
    expect((await read('labView', { labId: op.labId! })).pair).toEqual(gb);
    expect(await open(gb, 'view')).toBe(op.labId);
    expect((await read('labs', {}, { viewId: 'another' })).items).toHaveLength(0);
    const old = await open({ ...gb, channelId: 'ch-01' });
    await expect(write('play', { media: { type: 'LIVE' } }, { labId: old })).rejects.toMatchObject({ code: 'PRECONDITION' });
  });

  it('uses enabled protocols and active configuration at execution, including explicit empty grants', async () => {
    const labId = await open({ ...gb, channelId });
    const command = () => write('play', { media: { type: 'LIVE' } }, { labId });
    await planned('configureDevice', { patch: { uppers: [{ peerId: upper, grants: [] }] }, apply: 'NOW' }, { deviceId }, 1);
    await expect(command()).rejects.toMatchObject({ status: 403, code: 'NOT_SHARED' });
    expect((await read('capabilities', {}, { sceneId, labId, action: 'play' })).items[0]).toMatchObject({ available: false, code: 'NOT_SHARED' });
    await planned('configureDevice', { patch: { uppers: [] }, apply: 'NOW' }, { deviceId }, 2);
    await expect(command()).rejects.toMatchObject({ code: 'PRECONDITION' });
    await planned('configureDevice', { patch: { protocols: ['ONVIF'] }, apply: 'NOW' }, { deviceId }, 3);
    await expect(open(gb)).rejects.toMatchObject({ code: 'ROLE_MISMATCH' });
    await expect(write('quickPair', { viewId: 'view', protocol: 'GB28181', target, role: 'GB_UPPER' }))
      .rejects.toMatchObject({ code: 'ROLE_MISMATCH' });
    await expect(command()).rejects.toMatchObject({ code: 'ROLE_MISMATCH' });
    expect((await read('sessions')).items).toEqual([]);
  });

  it('filters target actions without a lab, explains disabled capabilities and blocks external control', async () => {
    const pair = { ...gb, responder: { ...controller, id: external }, channelId };
    const labId = await open(pair);
    const generic = await read('capabilities', {}, { action: 'play' });
    expect(generic.items).toHaveLength(1);
    for (const filters of [{ labId }, { deviceId, peerId: external, channelId }]) {
      expect((await read('capabilities', {}, { sceneId, ...filters, action: 'play' })).items).toMatchObject([
        { action: 'play', available: false, reason: expect.any(String), code: 'ROLE_MISMATCH' },
      ]);
    }
    for (const action of ['query', 'play', 'remotePtz', 'remoteDevice', 'subscribe'] as const) {
      await expect(write(action, {}, { labId })).rejects.toMatchObject({ code: 'ROLE_MISMATCH' });
    }
    expect((await read('timeline', {}, { labId })).items).toEqual([]);
    expect((await read('sessions')).items).toEqual([]);
    expect((await read('extract', { labId })).steps).toEqual([]);
  });

  it('requires a channel only for channel actions and scopes catalog results to the actual binding and lab', async () => {
    const labId = await open(gb);
    const selected = await open({ ...gb, channelId });
    const op = await write('query', { type: 'CATALOG' }, { labId });
    const operationId = op.operationId;
    const result = await read('queryResult', { labId, operationId });
    expect(result.entries).toMatchObject([{ target: { kind: 'CHANNEL', deviceId, id: channelId }, sharedCode: expect.stringMatching(/^\d{20}$/) }]);
    await expect(read('queryResult', { labId: selected, operationId })).rejects.toMatchObject({ status: 404 });
    await expect(write('remotePtz', { action: 'STOP' }, { labId })).rejects.toMatchObject({ code: 'PRECONDITION' });
    await expect(write('play', { media: { type: 'LIVE' } }, { labId })).rejects.toMatchObject({ code: 'PRECONDITION' });
    expect((await read('capabilities', {}, { sceneId, labId: selected, action: 'play' })).items[0].available).toBe(true);
    await expect(write('play', { media: { type: 'LIVE' }, transport: 'TCP' }, { labId: selected }))
      .rejects.toMatchObject({ code: 'UNSUPPORTED' });
    const play = await write('play', { media: { type: 'LIVE' } }, { labId: selected });
    const session = await read('session', { sessionId: play.sessionId! });
    expect(session).toMatchObject({ peerId: upper, target: { deviceId, id: channelId }, initiatedBy: 'LOCAL_CONTROLLER' });
    expect(session.receiver).toBeUndefined();
    expect(session.stages).toContainEqual(expect.objectContaining({ phase: 'DECODE', state: 'UNCONFIRMED' }));
    await write('stopSession', { action: 'STOP' }, { sessionId: play.sessionId! });
    expect((await read('session', { sessionId: play.sessionId! })).state).toBe('RELEASED');
    await expect(write('stopSession', { action: 'STOP' }, { sessionId: 'gone' })).rejects.toMatchObject({ status: 404 });
  });

  it('enforces ONVIF direction and scoped profile tokens without GB registration', async () => {
    const labId = await open(onvif);
    const op = await write('query', { type: 'PROFILES' }, { labId });
    const profiles = await read('queryResult', { labId, operationId: op.operationId });
    const token = profiles.entries[0].profileToken;
    expect(token).toBeTruthy();
    await expect(write('query', { type: 'CATALOG' }, { labId })).rejects.toMatchObject({ status: 422 });
    const selected = await open({ ...onvif, channelId, profileToken: token });
    const other = await open({ ...onvif, responder: { ...target, id: 'dev-ipc-001' }, channelId: 'ch-dev-ipc-001-01' });
    await expect(write('play', { media: { type: 'LIVE', profileToken: token } }, { labId: other }))
      .rejects.toMatchObject({ code: 'PRECONDITION' });
    await expect(write('registration', { action: 'REGISTER', labId }, { deviceId, bindingId: 'bind-dev-ptz-002-1' }))
      .rejects.toMatchObject({ code: 'ROLE_MISMATCH' });
    expect((await read('capabilities', {}, { sceneId, labId, action: 'query', profile: 'M' })).items[0])
      .toMatchObject({ support: 'UNVERIFIED', available: false });
    const sub = await write('subscribe', { type: 'EVENTS', leaseSeconds: 60 }, { labId: selected });
    expect((await read('subscriptions', {}, { labId: selected })).items).toMatchObject([{ subscriptionId: sub.subscriptionId, state: 'ACTIVE' }]);
    await write('subscriptionControl', { action: 'CANCEL' }, { subscriptionId: sub.subscriptionId! });
    expect((await read('timeline', {}, { labId })).items[0]).toMatchObject({ actor: onvif.initiator, recipient: target, observation: 'LOCAL' });
    await write('closeLab', { viewId: 'test' }, { labId });
    await expect(write('query', { type: 'PROFILES' }, { labId })).rejects.toMatchObject({ status: 410 });
  });

  it('requires a local controller and an actual ONVIF route, never fills an external query from the first IPC', async () => {
    const observer = await create({ ...local, role: 'ONVIF_CLIENT', source: 'EXTERNAL', targetRef: 'client-test' });
    const remote = await create({ ...local, role: 'ONVIF_DEVICE', source: 'EXTERNAL', targetRef: 'loopback' });
    const labId = await open({ ...onvif, initiator: { ...controller, id: observer } });
    await expect(write('query', { type: 'PROFILES' }, { labId })).rejects.toMatchObject({ code: 'ROLE_MISMATCH' });
    const remoteLab = await open({ ...onvif, responder: { ...controller, id: remote } });
    await expect(write('query', { type: 'PROFILES' }, { labId: remoteLab })).rejects.toMatchObject({ code: 'PRECONDITION' });
    await expect(read('registrations', path(clientId))).rejects.toMatchObject({ code: 'ROLE_MISMATCH' });
  });
});

describe('per-binding registration and Case readback', () => {
  it('rechecks the same authorized binding after unregister, pause, resume and re-registration', async () => {
    const labId = await open({ ...gb, channelId });
    const bindingId = 'bind-dev-ptz-002-1';
    const reg = (action: string) => write('registration', { action, labId }, { deviceId, bindingId });
    await reg('UNREGISTER');
    await expect(write('play', { media: { type: 'LIVE' } }, { labId })).rejects.toMatchObject({ code: 'PRECONDITION' });
    expect((await read('peer', path(upper))).status.registeredCount).toBe(2);
    await reg('REGISTER');
    await reg('PAUSE_HEARTBEAT');
    const rows = () => read('registrations', path(upper), { bindingId });
    expect((await rows()).items).toMatchObject([{ target, authenticated: true, origin: 'LOCAL_DEVICE',
      state: { heartbeat: 'PAUSED', state: 'REGISTERED' } }]);
    await reg('RESUME_HEARTBEAT');
    expect((await rows()).items[0].state.heartbeat).toBe('FRESH');
    const first = await read('timeline', {}, { peerId: upper, bindingId, limit: 1 });
    expect(first.items).toHaveLength(1);
    const next = await read('timeline', {}, { peerId: upper, bindingId, after: first.nextAfter });
    expect(next.items.length).toBeGreaterThan(0);
    expect(next.items.every((e: any) => e.seq > first.nextAfter && e.bindingId === bindingId && e.observation === 'LOCAL')).toBe(true);
    expect((await read('evidence', { evidenceId: first.items[0].evidenceId })).bindingId).toBe(bindingId);
  });

  it.each([['REJECT_BUSY', '486'], ['REJECT_AUTH', '403'], ['ALLOWLIST', '403']])('keeps %s visible in the upper Case list and offline', async (policy, status) => {
    const config = policy === 'ALLOWLIST' ? { ...local, registrationPolicy: policy, allowlistRef: 'office', credentialRef: 'owner' } :
      { ...local, responsePolicy: policy };
    await planned('configurePeer', { config, apply: 'NOW' }, path(upper), 1);
    const op = await write('registration', { action: 'REGISTER' }, { deviceId, bindingId: 'bind-dev-ptz-002-1' });
    expect(op.state).toBe('FAILED');
    expect((await read('peer', path(upper))).status.registeredCount).toBe(0);
    const cases = await read('timeline', {}, { peerId: upper, operationId: op.operationId });
    expect(cases.items.some((e: any) => e.message.includes(status))).toBe(true);
    expect(JSON.stringify(cases)).not.toMatch(/Authorization|Authenticate/);
  });

  it('registers a local lower on its own binding and expires a NONE lease without claiming authentication', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      const peerId = await create({ ...local, authMode: 'NONE' });
      await write('peerPower', { action: 'START' }, path(peerId));
      const lower = await create({ ...local, name: '下级', role: 'GB_LOWER',
        sharedSources: [{ channelId: 'hall', deviceId, sourceChannelId: channelId }],
        uppers: [{ peerId, expiresSeconds: 60 }] });
      await write('peerPower', { action: 'START' }, path(lower));
      const bindingId = (await read('peer', path(lower))).status.bindings[0].bindingId;
      await write('lowerRegistration', { action: 'REGISTER' }, { peerId: lower, bindingId });
      expect((await read('registrations', path(peerId))).items).toMatchObject([
        { origin: 'LOCAL_LOWER', authenticated: false, channelCount: 1, state: { state: 'REGISTERED' } },
      ]);
      vi.advanceTimersByTime(61_000);
      expect((await read('registrations', path(peerId))).items[0].state.state).toBe('EXPIRED');
      expect((await read('peer', path(peerId))).status.registeredCount).toBe(0);
    } finally {
      vi.useRealTimers();
    }
  });
});

describe('offline control plane boundaries', () => {
  it('replays each peer resource and lab response against the frozen rc.4 schemas', async () => {
    const labId = await open({ ...gb, channelId });
    const operation = await write('query', { type: 'CATALOG' }, { labId });
    const session = await write('play', { media: { type: 'LIVE' } }, { labId });
    const peer = await create({ ...local, password: 'test-only' });
    const preview = await client.preview('configurePeer', { pathParams: path(peer), revision: 1, body: { config: local, apply: 'NOW' } });
    const instances = {
      DS2Device: await read('device', { deviceId }), DS2ChannelState: await read('channel', { deviceId, channelId }),
      DS2PeersPage: await read('peers'), DS2Peer: await read('peer', path(peer)),
      DS2RegistrationsPage: await read('registrations', path(upper)), DS2RelationsPage: await read('relations'),
      DS2CapabilitiesPage: await read('capabilities', {}, { sceneId, labId }), DS2EventPage: await read('timeline'),
      DS2Operation: operation, DS2Lab: await read('labView', { labId }), DS2Plan: preview,
      DS2QueryResult: await read('queryResult', { labId, operationId: operation.operationId }),
      DS2Session: await read('session', { sessionId: session.sessionId! }),
      DS2CredentialsPage: await read('credentials'), DS2EndpointsPage: await read('endpoints'),
      DS2PortsPage: await read('ports', {}, { sceneId }),
    };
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
    const output = execFileSync('python3', ['-c', script, resolve(__dirname, '../../../docs/contracts/product-v1/openapi.json')],
      { input: JSON.stringify(instances), encoding: 'utf8' });
    expect(JSON.parse(output)).toEqual([]);
  });

  it('never accepts a forged lab context, including registration, faults and local previews', async () => {
    const labId = await open({ ...gb, channelId });
    const wrongId = 'dev-ipc-001';
    await expect(client.preview('injectFault', { pathParams: { sceneId, deviceId: wrongId }, body: {
      labId, target: { scope: 'CHANNEL', channelId: 'ch-dev-ipc-001-01' },
      rule: { type: 'STREAM_LOSS', schedule: { trigger: 'MANUAL' } },
    } })).rejects.toMatchObject({ status: 403 });
    await expect(write('openPreview', { labId, viewId: 'another', source: { source: 'LOCAL', deviceId, channelId } }))
      .rejects.toMatchObject({ status: 403 });
    await expect(write('registration', { action: 'REGISTER', labId }, { deviceId: wrongId, bindingId: 'bind-ipc-1' }))
      .rejects.toMatchObject({ status: 403 });
    await expect(write('remotePtz', { action: 'STOP', deviceId: wrongId }, { labId }))
      .rejects.toMatchObject({ status: 400 });
  });

  it('reads the live port owner, drops it on stop, and rejects stale generation claims', async () => {
    const ids = path(upper);
    const ports = async () => (await read('ports', {}, { sceneId })).items.filter((p: any) => p.port === 15060);
    expect(await ports()).toMatchObject([{ owners: [controller], state: 'LISTENING' }]);
    const generation = (await read('peer', ids)).status.generation;
    await write('peerPower', { action: 'STOP' }, ids);
    expect(await ports()).toHaveLength(0);
    await write('peerPower', { action: 'START' }, ids);
    await expect(open({ ...gb, responder: { ...controller, generation } })).rejects.toMatchObject({ status: 410 });
    expect((await read('peer', ids)).status.registeredCount).toBe(0);
  });

  it('rejects invalid device changes, stale plans and accidental channel grants without partial writes', async () => {
    const pathParams = { sceneId, deviceId };
    const invalid = [
      { uppers: [{ peerId: clientId }] },
      { uppers: [{ peerId: upper, grants: [{ channelId: 'unknown' }] }] },
      { uppers: [{ peerId: upper }, { peerId: upper }] },
      { network: { mode: 'SHARED_IP', advertisedIp: '0.0.0.0' } },
      { protocols: [] }, { channels: [] },
    ];
    for (const patch of invalid) {
      await expect(client.preview('configureDevice', { pathParams, revision: 1, body: { patch, apply: 'NOW' } }))
        .rejects.toMatchObject({ payload: { effect: 'NONE' } });
    }
    const plan = await client.preview('configureDevice', { pathParams, revision: 1, body: { patch: { name: '预览' }, apply: 'NOW' } });
    await expect(write('configureDevice', { patch: { uppers: [] }, apply: 'NOW' }, { deviceId }, { revision: 1, planId: plan.planId }))
      .rejects.toMatchObject({ code: 'STALE_PLAN' });
    expect((await read('device', { deviceId })).revision).toBe(1);
  });

  it('keeps configured device channel ids, filters grants by upper and supports exact shared code lookup', async () => {
    const sharedCode = '34020000001310000555';
    const channels = ['front', 'rear'].map(id => ({ channelId: id, name: id, enabled: true, source: { type: 'BUILTIN' }, capabilities: ['PTZ'] }));
    const op = await planned('createDevice', { templateId: 'nvr-4', overrides: {
      channels, uppers: [{ peerId: upper, grants: [{ channelId: 'rear', gbId: sharedCode }] }],
    } }, {});
    const actual = await read('device', { deviceId: op.deviceId! });
    expect(actual.active.channels.map((c: any) => c.channelId)).toEqual(['front', 'rear']);
    const pair = { ...gb, initiator: { ...target, id: op.deviceId } };
    const labId = await open(pair);
    const query = await write('query', { type: 'CATALOG' }, { labId });
    expect((await read('queryResult', { labId, operationId: query.operationId })).entries)
      .toMatchObject([{ target: { id: 'rear' }, sharedCode }]);
    const hidden = await open({ ...pair, channelId: 'front' });
    await expect(write('remotePtz', { action: 'STOP' }, { labId: hidden })).rejects.toMatchObject({ code: 'NOT_SHARED' });
    const selected = await open({ ...pair, channelId: sharedCode });
    expect((await write('remotePtz', { action: 'STOP' }, { labId: selected })).targets[0].id).toBe('rear');
  });

  it('rejects device deletes while the lower references it and old previews after changed associations', async () => {
    const ids = { sceneId, deviceId };
    const opts = { pathParams: ids, revision: 1, body: { confirm: 'DELETE' } };
    const plan = await client.preview('deleteDevice', opts);
    await create({ ...local, role: 'GB_LOWER', sharedSources: [{ channelId: 'LC', deviceId, sourceChannelId: channelId }] });
    await expect(client.executeAndWait('deleteDevice', { ...opts, confirm: 'YES', planId: plan.planId }))
      .rejects.toMatchObject({ status: 409 });
    await expect(client.preview('deleteDevice', opts)).rejects.toMatchObject({ status: 409 });
    expect((await read('device', ids)).status.deviceId).toBe(deviceId);
  });

  it('offers no play control for unsupported modes and does not infer discovery from an arbitrary client', async () => {
    const labId = await open({ ...gb, channelId });
    const rows = async (action: string) => (await read('capabilities', {}, { sceneId, labId, action })).items[0];
    expect(await rows('playbackControl')).toMatchObject({ available: false, code: 'UNSUPPORTED' });
    await expect(write('discover', { targetRef: 'loopback', timeoutMs: 100, labId }, path(clientId)))
      .rejects.toMatchObject({ code: 'ROLE_MISMATCH' });
    const before = (await read('peer', path(upper))).status;
    await expect(write('createPeer', { ...local, gbId: (await read('peer', path(upper))).active.gbId }))
      .rejects.toMatchObject({ status: 409 });
    expect((await read('peer', path(upper))).status).toEqual(before);
  });
});

describe('readback after authorization changes', () => {
  it('reuses the same bound lower, requires a channel for controls, and preserves external observation only', async () => {
    const lower = await create({ ...local, role: 'GB_LOWER', name: '双上级下级',
      sharedSources: [{ channelId: 'hall', deviceId, sourceChannelId: channelId }],
      uppers: [{ peerId: upper }, { peerId: external, grants: [] }] });
    const ids = path(lower);
    await write('peerPower', { action: 'START' }, ids);
    const managed = { ...controller, id: lower };
    const quick = await write('quickPair', { target: managed, protocol: 'GB28181', role: 'GB_UPPER', viewId: 'v' });
    expect((await read('labView', { labId: quick.labId! })).pair).toEqual({ ...gb, initiator: managed });
    const labId = await open({ ...gb, initiator: managed, responder: { ...controller, id: external }, channelId: 'hall' });
    await expect(write('remotePtz', { action: 'STOP' }, { labId })).rejects.toMatchObject({ code: 'ROLE_MISMATCH' });
    const status = (await read('peer', ids)).status;
    expect(status.bindings[1].sharedChannels).toEqual([]);
    const changed = await read('capabilities', {}, { sceneId, labId, action: 'lowerRegistration', role: 'GB_LOWER', source: 'LOCAL' });
    expect(changed.items[0].available).toBe(true);
    await expect(write('lowerRegistration', { labId, action: 'UNREGISTER' }, { ...ids, bindingId: status.bindings[0].bindingId }))
      .rejects.toMatchObject({ status: 403 });
  });

  it('does not reuse an old authorization after a binding has been removed and recreated', async () => {
    const labId = await open({ ...gb, channelId });
    await planned('configureDevice', { apply: 'NOW', patch: { uppers: [] } }, { deviceId }, 1);
    await planned('configureDevice', { apply: 'NOW', patch: { uppers: [{ peerId: upper }] } }, { deviceId }, 2);
    await expect(write('play', { media: { type: 'LIVE' } }, { labId })).rejects.toMatchObject({ code: 'EXPIRED' });
    const fresh = await open({ ...gb, channelId });
    expect(fresh).not.toBe(labId);
    expect((await read('capabilities', {}, { sceneId, labId: fresh, action: 'play' })).items[0].available).toBe(true);
  });

  it('maps local alarm readback to the right channel and refuses ownership changes', async () => {
    const labId = await open({ ...gb, channelId });
    const trigger = { labId, action: 'TRIGGER', type: 'MOTION' };
    await expect(write('alarm', trigger, { deviceId: 'dev-ipc-001', channelId: 'ch-dev-ipc-001-01' }))
      .rejects.toMatchObject({ status: 403 });
    const op = await write('alarm', trigger, { deviceId, channelId });
    expect((await read('alarms', { deviceId, channelId })).items).toMatchObject([{ alarmId: op.alarmId, state: 'ACTIVE', deliveries: [] }]);
    expect((await read('peer', path(upper))).status.alarmCount).toBe(1);
    await write('alarm', { action: 'CLEAR', alarmId: op.alarmId }, { deviceId, channelId });
    expect((await read('alarms', { deviceId, channelId })).items[0].state).toBe('CLEARED');
  });

  it('only simulates timeout for a selected channel under manual stream loss for the entire observation window', async () => {
    const labId = await open({ ...gb, channelId });
    const fault = { labId, target: { scope: 'CHANNEL', channelId },
      rule: { type: 'STREAM_LOSS', schedule: { trigger: 'MANUAL' }, durationSeconds: 1 } };
    await planned('injectFault', fault, { deviceId });
    const media = { type: 'LIVE' };
    await expect(write('play', { media, observationMs: 0 }, { labId })).rejects.toMatchObject({ code: 'INVALID_INPUT' });
    const long = await write('play', { media, observationMs: 2000 }, { labId });
    const session = await read('session', { sessionId: long.sessionId! });
    expect(session.receiverObservation).toBe('UNAVAILABLE');
    expect(session.receiver).toBeUndefined();
    expect(session.stages).toContainEqual({ phase: 'FIRST_PACKET', state: 'UNCONFIRMED' });
    const time = vi.spyOn(Date, 'now').mockReturnValue(Date.now() + 2000);
    try {
      const after = await write('play', { media, observationMs: 100 }, { labId });
      expect(after.state).toBe('UNCONFIRMED');
      expect((await read('labView', { labId })).activeFaultIds).toEqual([]);
    } finally {
      time.mockRestore();
    }
  });

  it('keeps local channel and receiver preview ownership independent of external control', async () => {
    const labId = await open({ ...gb, channelId });
    const source = { source: 'LOCAL', deviceId, channelId };
    const ticket = await write('openPreview', { source, labId, viewId: 'test' });
    const previewId = ticket.previewId!;
    await expect(read('preview', { previewId }, { viewId: 'wrong' })).rejects.toMatchObject({ status: 403 });
    expect((await read('preview', { previewId }, { viewId: 'test' })).state).toBe('UNAVAILABLE');
    await write('channelPower', { online: false, labId }, { deviceId, channelId });
    expect((await read('capabilities', {}, { sceneId, labId, action: 'play' })).items[0].available).toBe(false);
    await write('closeLab', { viewId: 'test' }, { labId });
    expect((await read('preview', { previewId }, { viewId: 'test' })).state).toBe('RELEASED');
  });

  it('rechecks permissions for remoteDevice plans and fails after the original lease has changed', async () => {
    const labId = await open({ ...gb, channelId });
    const body = { action: 'RESTART' };
    const pathParams = { sceneId, labId };
    const plan = await client.preview('remoteDevice', { pathParams, body });
    const options = { planId: plan.planId };
    await expect(write('remoteDevice', body, { labId }, options)).rejects.toMatchObject({ code: 'PLAN_REQUIRED' });
    const binding = { deviceId, bindingId: 'bind-dev-ptz-002-1' };
    await write('registration', { action: 'UNREGISTER' }, binding);
    await write('registration', { action: 'REGISTER' }, binding);
    await expect(write('remoteDevice', body, { labId }, { ...options, confirm: 'YES' })).rejects.toMatchObject({ code: 'STALE_PLAN' });
    await expect(write('remoteDevice', { action: 'RESTART', deviceId: 'dev-ipc-001' }, { labId })).rejects.toMatchObject({ status: 400 });
  });

  it('does not mutate pending settings when an invalid binding change is submitted', async () => {
    const ids = path(await create(local));
    await planned('configurePeer', { apply: 'LATER', config: { ...local, name: '待生效' } }, ids, 1);
    const before = await read('peer', ids);
    await expect(client.preview('configurePeer', { pathParams: ids, revision: 2, body: {
      apply: 'NOW', config: { ...local, network: { mode: 'SHARED_IP', sipPort: 15060 } },
    } })).rejects.toMatchObject({ status: 409 });
    expect(await read('peer', ids)).toEqual(before);
  });

  it('resolves a permitted office identity and applies the user-provided device id', async () => {
    const id = await create({ ...local, registrationPolicy: 'ALLOWLIST', allowlistRef: 'office', credentialRef: 'owner' });
    await write('peerPower', { action: 'START' }, path(id));
    const gbId = '34020000001320000007';
    const created = await planned('createDevice', { templateId: 'ptz', overrides: { identity: { gbId }, uppers: [{ peerId: id }] } }, {});
    const dev = await read('device', { deviceId: created.deviceId! });
    expect(dev.active.identity.gbId).toBe(gbId);
    expect((await read('registrations', path(id))).items).toMatchObject([{ deviceGbId: gbId, state: { state: 'REGISTERED' } }]);
  });

  it('uses only scene-local copies of active identities and never inherits live registrations', async () => {
    const id = (await planned('copyScene', { name: '副本', identity: 'REALLOCATE' }, {}, 1)).sceneId!;
    const rows = await read('peers', { sceneId: id });
    expect(rows.items.every((r: any) => r.sceneId === id && ['EXTERNAL', 'STOPPED'].includes(r.state))).toBe(true);
    const localUpper = rows.items.find((row: any) => row.source === 'LOCAL' && row.role === 'GB_UPPER');
    expect(localUpper.registeredCount).toBe(0);
    expect((await read('relations', { sceneId: id })).items.every((r: any) => r.state !== 'READY')).toBe(true);
  });
});

describe('permissions across entrypoints', () => {
  it.each(['GB28181', 'ONVIF'])('resolves %s demo objects through the same active identity checks', async protocol => {
    const demo = await write('demo', { protocol, viewId: 'view' });
    const ids = { sceneId: demo.sceneId!, labId: demo.labId! };
    const lab = await read('labView', ids);
    const managed = protocol === 'ONVIF' ? lab.pair.responder : lab.pair.initiator;
    expect(managed).toEqual({ kind: 'DEVICE', id: demo.deviceId, sceneId: demo.sceneId });
    const caps = await read('capabilities', {}, { ...ids, action: 'query' });
    expect(caps.items[0].available).toBe(true);
  });

  it('advertises local peer and channel controls only for their own target', async () => {
    const labId = await open({ ...gb, responder: { ...controller, id: external } });
    for (const action of ['peerPower', 'ptz', 'alarm']) {
      const caps = await read('capabilities', {}, { sceneId, labId, action });
      expect(caps.items[0].available, action).toBe(false);
    }
    const caps = await read('capabilities', {}, { sceneId, deviceId, protocol: 'GB28181', role: 'GB_UPPER', action: 'quickPair' });
    expect(caps.items[0].available).toBe(true);
  });

  it('prevents readback from mutating future operations and refuses cross-run device changes', async () => {
    const labId = await open(gb);
    const op = await write('query', { type: 'CATALOG' }, { labId });
    const rows = await read('operations', {}, { sceneId, action: 'query' });
    expect(rows.items).toHaveLength(1);
    rows.items[0].state = 'FAILED';
    expect((await read('operation', { operationId: op.operationId })).state).toBe('SUCCEEDED');
    const stale = new DS2Client();
    stale.setTransport(mock.transport);
    stale.configure({ runId: 'stale-run' });
    await expect(stale.preview('configureDevice', { pathParams: { sceneId, deviceId }, revision: 1,
      body: { patch: { name: 'stale' }, apply: 'NOW' } })).rejects.toMatchObject({ code: 'INSTANCE_MISMATCH' });
  });
});

describe('rc.4 validation before mutation', () => {
  it('rejects unknown links even when an empty scene has no candidate uppers', async () => {
    const empty = { sceneId: 'scene-empty' };
    await expect(client.preview('createDevice', { pathParams: empty, body: {
      templateId: 'ptz', overrides: { uppers: [{ peerId: upper }] },
    } })).rejects.toMatchObject({ status: 404 });
    expect((await read('devices', empty)).items).toHaveLength(0);
  });

  it('resolves the legacy injected upper only as a configuration reference without runtime ownership', async () => {
    const empty = { sceneId: 'scene-empty' };
    const op = await planned('createDevice', { templateId: 'ptz', templateRevision: 1, overrides: {
      name: '离线测试设备', uppers: [{ peerId: 'P9', version: '2016' }],
    }, startNow: true }, empty);
    const d = await read('device', { ...empty, deviceId: op.deviceId! });
    expect(d.status.bindings[0]).toMatchObject({ peerId: 'P9', state: 'IDLE' });
    await expect(write('registration', { action: 'REGISTER' }, { ...empty, deviceId: op.deviceId!, bindingId: d.status.bindings[0].bindingId }))
      .rejects.toMatchObject({ status: 404 });
  });

  it('rejects forged owner fields before opening a subscription or changing device power', async () => {
    const labId = await open(gb);
    await expect(write('subscribe', { type: 'ALARM', leaseSeconds: 60, peerId: external }, { labId }))
      .rejects.toMatchObject({ code: 'INVALID_INPUT' });
    await expect(write('power', { action: 'STOP', labId }, { deviceId })).rejects.toMatchObject({ code: 'INVALID_INPUT' });
    expect((await read('subscriptions', {}, { labId })).items).toEqual([]);
    expect((await read('device', { deviceId })).status.power).toBe('ON');
  });

  it('checks device listener occupancy before activation and rejects already applied revisions', async () => {
    const pathParams = { sceneId, deviceId };
    const patch = { network: { mode: 'SHARED_IP', sipPort: 15060 } };
    await expect(client.preview('configureDevice', { pathParams, revision: 1, body: { patch, apply: 'NOW' } }))
      .rejects.toMatchObject({ code: 'RESOURCE_CONFLICT' });
    await expect(client.preview('applyDevice', { pathParams, revision: 1, body: { action: 'APPLY', revision: 1 } }))
      .rejects.toMatchObject({ code: 'PRECONDITION' });
    expect((await read('device', { deviceId })).revision).toBe(1);
  });

  it('validates and persists the ONVIF credential alias independently of GB credentials', async () => {
    for (const ref of ['owner', 'unknown']) {
      await expect(client.preview('createDevice', { pathParams: { sceneId }, body: {
        templateId: 'ptz', overrides: { onvifCredentialRef: ref },
      } })).rejects.toMatchObject({ code: 'MISSING_REFERENCE' });
    }
    const op = await planned('createDevice', { templateId: 'ptz', overrides: { onvifCredentialRef: 'onvif-local' } }, {});
    expect((await read('device', { deviceId: op.deviceId! })).active.onvifCredentialRef).toBe('onvif-local');
  });
});

describe('registration Case transitions', () => {
  it('reports one expiry for the original lease without attaching it to unrelated lab traffic', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      const bindingId = 'bind-dev-ptz-002-1';
      const labId = await open(gb);
      const reg = (action: string) => write('registration', { action, labId }, { deviceId, bindingId });
      await reg('UNREGISTER');
      const registered = await reg('REGISTER');
      const { leaseId } = (await read('registrations', path(upper), { bindingId })).items[0];
      const registration = await read('timeline', {}, { peerId: upper, operationId: registered.operationId });
      expect(registration.items).toMatchObject([
        { actor: target, recipient: controller, phase: 'REGISTER' },
        { actor: controller, recipient: target, message: expect.stringContaining('401') },
        { actor: controller, recipient: target, message: expect.stringContaining('200'), leaseId },
      ]);
      vi.advanceTimersByTime(3_601_000);
      const cases = () => read('timeline', {}, { peerId: upper, bindingId });
      expect((await cases()).items.some((e: any) => e.message.includes('Expires=0'))).toBe(true);
      const expired = (await cases()).items.filter((e: any) => e.message.includes('EXPIRED'));
      expect(expired).toMatchObject([{ actor: controller, recipient: target, leaseId, bindingId, protocol: 'CONTROL' }]);
      expect(expired[0].labId).toBeUndefined();
      expect((await read('peer', path(upper))).status.registeredCount).toBe(0);
    } finally {
      vi.useRealTimers();
    }
  });

  it('requires an explicit openLab choice for multiple local controllers even when a candidate is already bound', async () => {
    await create(local);
    const filters = { sceneId, deviceId, peerId: upper, action: 'quickPair', protocol: 'GB28181', role: 'GB_UPPER' };
    expect((await read('capabilities', {}, filters)).items[0]).toMatchObject({ available: false, code: 'AMBIGUOUS' });
    await expect(write('quickPair', { target, role: 'GB_UPPER', protocol: 'GB28181', viewId: 'v' }))
      .rejects.toMatchObject({ status: 409, code: 'AMBIGUOUS' });
    expect((await read('labs')).items).toHaveLength(0);
    expect(await open(gb, 'v')).toBeTruthy();
  });

  it('rejects ambiguous quickPair candidates both in capabilities and at execution', async () => {
    await create(local);
    const op = await planned('createDevice', { templateId: 'ptz', overrides: { uppers: [] } }, {});
    const id = op.deviceId!;
    const filters = { sceneId, deviceId: id, action: 'quickPair', protocol: 'GB28181', role: 'GB_UPPER' };
    const caps = await read('capabilities', {}, filters);
    expect(caps.items[0]).toMatchObject({ available: false, code: 'AMBIGUOUS' });
    await expect(write('quickPair', { target: { ...target, id }, role: 'GB_UPPER', protocol: 'GB28181', viewId: 'v' }))
      .rejects.toMatchObject({ code: 'AMBIGUOUS' });
    expect((await read('labs')).items).toHaveLength(0);
  });
});

it('projects the local lease on the relation row and never onto the openLab pair', async () => {
  const rows = () => read('relations', {}, { peerId: upper, deviceId });
  const bindingId = 'bind-dev-ptz-002-1';
  const registration = (await read('registrations', path(upper), { bindingId })).items[0];
  expect(registration.leaseId).toBeTruthy();
  expect((await rows()).items).toMatchObject([{ eligible: true, bindingId, origin: 'LOCAL_DEVICE', resolvedRole: 'GB_DEVICE',
    runId: registration.runId, upperGeneration: registration.upperGeneration, leaseId: registration.leaseId }]);
  expect((await rows()).items[0].pair).toEqual(gb);
  await write('registration', { action: 'UNREGISTER' }, { deviceId, bindingId });
  const offline = (await rows()).items[0];
  expect(offline).toMatchObject({ state: 'OFFLINE', eligible: false });
  expect(offline.leaseId).toBeUndefined();
});

describe('peer version and Digest validation parity', () => {
  it.each([
    [{ version: '2011' }, 'UNSUPPORTED'],
    [{ role: 'GB_LOWER', uppers: [{ peerId: upper, version: '2011' }] }, 'UNSUPPORTED'],
    [{ network: { mode: 'SHARED_LISTENER', listenerId: 'u1' } }, 'UNSUPPORTED'],
    [{ realm: '3402000000' }, 'MISSING_REFERENCE'],
    [{ role: 'GB_LOWER', realm: '3402000000' }, 'MISSING_REFERENCE'],
    [{ authMode: 'DIGEST' }, 'MISSING_REFERENCE'],
    [{ registrationPolicy: 'OPEN' }, 'MISSING_REFERENCE'],
    [{ registrationPolicy: 'ALLOWLIST', allowlistRef: 'office' }, 'MISSING_REFERENCE'],
  ] as const)('rejects %j before accepting a write', async (config, code) => {
    const before = await read('peers');
    await expect(write('createPeer', { ...local, ...config })).rejects.toMatchObject({ status: 422, code });
    expect((await read('peers')).items).toEqual(before.items);
    expect((await read('operations')).items).toEqual([]);
  });

  it.each([
    { registrationPolicy: 'ALLOWLIST', allowlistRef: 'office' },
    { authMode: 'DIGEST' }, { realm: 'another' },
  ])('rejects an explicit policy without a credential at preview, preserving the original upper %j', async config => {
    const pathParams = path(upper);
    const before = await read('peer', pathParams);
    await expect(client.preview('configurePeer', { pathParams, revision: 1, body: {
      apply: 'NOW', config: { ...local, ...config },
    } })).rejects.toMatchObject({ status: 422, code: 'MISSING_REFERENCE' });
    expect(await read('peer', pathParams)).toEqual(before);
  });

  it('accepts a projected legacy peer when only its name changed and does not downgrade an alias to defaults', async () => {
    const ids = path(await create(local));
    const { passwordConfigured, credentialReady, ...config } = (await read('peer', ids)).saved;
    expect({ passwordConfigured, credentialReady }).toEqual({ passwordConfigured: false, credentialReady: true });
    await planned('configurePeer', { apply: 'NOW', config: { ...config, name: '保留旧回环配置' } }, ids, 1);
    expect((await read('peer', ids)).active).toMatchObject({ name: '保留旧回环配置', authMode: 'DIGEST' });
    const protectedIds = path(await create({ ...local, credentialRef: 'owner' }));
    await expect(client.preview('configurePeer', { pathParams: protectedIds, revision: 1, body: {
      apply: 'NOW', config: local,
    } })).rejects.toMatchObject({ code: 'MISSING_REFERENCE' });
  });

  it('does not treat a cleared lower password as a legacy credential', async () => {
    const lower = { ...local, role: 'GB_LOWER' };
    const ids = path(await create({ ...lower, password: 'fixture-only' }));
    await expect(client.preview('configurePeer', { pathParams: ids, revision: 1, body: {
      apply: 'LATER', config: { ...lower, clearPassword: true },
    } })).rejects.toMatchObject({ code: 'MISSING_REFERENCE' });
    expect((await read('peer', ids)).saved).toMatchObject({ passwordConfigured: true, credentialReady: true });
  });
});
