import type { DS2Device, DS2Peer, DS2Target, DS2UpperBindingConfig } from './types';
import { bindings, deviceTarget, peerTarget, type Binding, type Scene } from './mock-lab-access';
import { Refusal, type Json } from './mock-peer-config';

type Owner = DS2Device | DS2Peer;
const isOn = (o: Owner) => o.status.deviceId ? o.status.gb === 'READY' : o.status.state === 'READY';
const now = () => new Date().toISOString();
const origin = (o: Owner) => o.status.deviceId ? 'LOCAL_DEVICE' : 'LOCAL_LOWER';
export function bindingOwner(o: Owner): DS2Target {
  const sceneId = String(o.status.sceneId);
  return o.status.deviceId ? deviceTarget(sceneId, String(o.status.deviceId)) : peerTarget(sceneId, String(o.status.peerId));
}

export function updateDeviceStatus(d: DS2Device, power = d.status.power) {
  const on = power === 'RUNNING' || power === 'ON';
  const enabled = (protocol: string) => on && d.active.protocols.includes(protocol) ? 'READY' : 'STOPPED';
  Object.assign(d.status, {
    name: d.active.name, kind: d.active.kind, power: on ? 'ON' : 'OFF', online: on, network: 'UP',
    generation: d.status.generation ?? (on ? 1 : 0), gb: enabled('GB28181'), onvif: enabled('ONVIF'),
    onvifState: enabled('ONVIF'),
    channels: d.active.channels.map(ch => {
      const old = d.status.channels?.find(c => c.channelId === ch.channelId);
      return { ...old, channelId: ch.channelId, name: ch.name, capabilities: ch.capabilities ?? [],
        source: typeof ch.source === 'object' ? (ch.source as Json).type : ch.source,
        activeStreams: on ? old?.activeStreams ?? 0 : 0, recording: on && !!old?.recording,
        online: on && ch.enabled !== false && !old?.issue };
    }),
  });
}

export function checkListener(cfg: Json, peers: DS2Peer[], devices: DS2Device[], self?: DS2Peer) {
  if (cfg.source !== 'LOCAL' || cfg.role === 'ONVIF_CLIENT') return;
  const net = cfg.network ?? {};
  const ip = net.bindIp ?? '127.0.0.1';
  const taken = new Set<number>();
  for (const p of peers) {
    if (p === self) continue;
    const address = p.status.listenAddress as Json | undefined;
    if (address?.ip === ip) taken.add(address!.port);
  }
  for (const d of devices) {
    const n = d.active.network;
    if (d.status.gb === 'READY' && (n.bindIp ?? '127.0.0.1') === ip) taken.add(Number(n.sipPort));
  }
  let port = net.sipPort ?? 15060;
  if (net.sipPort !== undefined && taken.has(port)) {
    throw new Refusal(409, 'RESOURCE_CONFLICT', '信令监听端口已占用', '/network/sipPort');
  }
  while (taken.has(port)) port++;
  return { listenAddress: { ip, port }, advertisedAddress: { ip: net.advertisedIp ?? ip, port }, transport: 'UDP' };
}

export function setPower(peer: DS2Peer, running: boolean, peers: DS2Peer[], devices: DS2Device[]) {
  if (peer.active.source !== 'LOCAL') return;
  const addresses = running ? checkListener(peer.active, peers, devices, peer) : undefined;
  const state = peer.status;
  if (running) state.generation = Number(state.generation ?? 0) + 1;
  state.state = running ? 'READY' : 'STOPPED';
  delete state.listenAddress;
  delete state.advertisedAddress;
  delete state.transport;
  Object.assign(state, addresses);
}

function expire(b: Binding, state = 'EXPIRED') {
  b.state = state;
  b.heartbeat = state === 'EXPIRED' ? 'STALE' : 'NONE';
  delete b.leaseId;
  delete b.expiresAt;
}

export function registration(owner: Owner, b: Binding, master: DS2Peer, action: string, nextId: () => string) {
  const options = (owner.active.uppers as DS2UpperBindingConfig[]).find(u => u.peerId === b.peerId)!;
  if (action === 'UNREGISTER') {
    expire(b, 'MANUAL_OFF');
    return;
  }
  if (action !== 'REGISTER') {
    b.heartbeat = action === 'PAUSE_HEARTBEAT' ? 'PAUSED' : 'FRESH';
    if (b.heartbeat === 'FRESH') b.lastHeartbeatAt = now();
    return;
  }
  const config = master.active;
  let issue;
  if (config.source !== 'LOCAL' || master.status.state !== 'READY') {
    issue = { code: 'UNREACHABLE', message: '离线环境没有该上级的注册应答' };
  } else if (config.responsePolicy === 'REJECT_BUSY') {
    issue = { code: 'PEER_REJECTED', message: '模拟注册拒绝 486 Busy' };
  } else if (config.responsePolicy === 'REJECT_AUTH' ||
      (config.registrationPolicy === 'ALLOWLIST' && b.gbId !== '34020000001320000007')) {
    issue = { code: 'AUTH_FAILED', message: '模拟注册拒绝 403 Forbidden' };
  }
  if (issue) {
    expire(b, 'REJECTED');
    b.issue = { ...issue, phase: 'REGISTER', retryable: false, next: '核对离线上级及准入策略' };
    return b.issue;
  }
  delete b.issue;
  const timestamp = now();
  Object.assign(b, {
    state: 'REGISTERED', heartbeat: 'FRESH', lastAckAt: timestamp, lastHeartbeatAt: timestamp,
    upperGeneration: master.status.generation, leaseId: b.leaseId ?? nextId(),
    expiresAt: new Date(Date.now() + Number(options.expiresSeconds ?? 3600) * 1000).toISOString(),
  });
}

// Reconcile only by owner and peerId. An empty grant list is intentionally distinct from omission.
export function syncBindings(s: Scene, owner: Owner, nextId: () => string, start = false) {
  const cfg = owner.active as Json;
  const sources: Json[] = (cfg.channels ?? cfg.sharedSources ?? []).filter((c: Json) => c.enabled !== false);
  const previous = bindings(owner);
  const next = (cfg.uppers ?? []).map((u: DS2UpperBindingConfig) => {
    const master = s.peers.find(p => p.status.peerId === u.peerId);
    const prior = previous.find(b => b.peerId === u.peerId);
    const seed = (owner.status.uppers as Json[] | undefined)?.find(o => o.peerId === u.peerId);
    const b: Binding = prior ?? {
      bindingId: seed?.bindingId ?? nextId(), peerId: u.peerId, generation: 0, sharedChannels: [], gbId: '',
      state: 'IDLE', heartbeat: 'NONE',
    };
    const gbId = u.gbId ?? cfg.identity?.gbId ?? cfg.gbId;
    if (prior && (b.gbId !== gbId || b.generation !== owner.status.generation)) expire(b, 'IDLE');
    Object.assign(b, {
      generation: Number(owner.status.generation ?? 0), gbId, transport: 'UDP',
      sharedChannels: sources.flatMap((ch, i) => {
        const grant = u.grants?.find(g => g.channelId === ch.channelId);
        return u.grants && !grant ? [] : [{ channelId: ch.channelId,
          gbId: grant?.gbId ?? ch.gbId ?? ch.code ?? '340200000013' + String(i + 1).padStart(8, '0') }];
      }),
    });
    if (!isOn(owner)) expire(b, 'IDLE');
    else if (master && (start || !prior)) registration(owner, b, master, 'REGISTER', nextId);
    return b;
  });
  owner.status.bindings = next;
  if (owner.status.deviceId) owner.status.uppers = next;
}

export function registrations(s: Scene, master: DS2Peer, runId: string) {
  const owners: Owner[] = [...s.devices, ...s.peers.filter(p => p.active.role === 'GB_LOWER' && p.active.source === 'LOCAL')];
  const localRows = owners.flatMap(o => bindings(o).filter(b => b.peerId === master.status.peerId).map(b => {
    const active = b.state === 'REGISTERED';
    return {
      runId, target: bindingOwner(o), state: b, origin: origin(o), resolvedRole: o.status.deviceId ? 'GB_DEVICE' : 'GB_LOWER',
      authenticated: active && master.active.authMode === 'DIGEST', channelCount: active ? b.sharedChannels.length : 0,
      upperPeerId: b.peerId, deviceGbId: b.gbId, upperGeneration: b.upperGeneration, leaseId: b.leaseId,
      transport: b.transport, lastHeartbeatAt: b.lastHeartbeatAt, expiresAt: b.expiresAt, catalogComplete: false,
    };
  }));
  const dynamicRows = (s.dynamicRegistrations || [])
    .filter(entry => entry.upperPeerId === master.status.peerId)
    .map(entry => {
      const active = entry.state === 'REGISTERED';
      const targetId = entry.linkedPeerId || entry.targetId;
      return {
        runId: entry.runId,
        target: peerTarget(s.sceneId, targetId),
        state: {
          bindingId: entry.bindingId,
          peerId: entry.upperPeerId,
          generation: 1,
          gbId: entry.deviceGbId,
          state: entry.state,
          heartbeat: entry.heartbeat,
          lastAckAt: entry.lastAckAt,
          lastHeartbeatAt: entry.lastHeartbeatAt,
          expiresAt: entry.expiresAt,
          upperGeneration: entry.upperGeneration,
          leaseId: active ? entry.leaseId : undefined,
          transport: entry.transport,
          sharedChannels: entry.catalogChannels.map(ch => ({ channelId: String(ch.target.id), gbId: ch.sharedCode })),
        },
        origin: entry.origin,
        ...(entry.resolvedRole ? { resolvedRole: entry.resolvedRole } : {}),
        authenticated: entry.authenticated,
        channelCount: active ? entry.catalogChannels.length : 0,
        upperPeerId: entry.upperPeerId,
        deviceGbId: entry.deviceGbId,
        remoteAddress: entry.remoteAddress,
        transport: entry.transport,
        upperGeneration: entry.upperGeneration,
        leaseId: active ? entry.leaseId : undefined,
        expiresAt: entry.expiresAt,
        lastHeartbeatAt: entry.lastHeartbeatAt,
        alarmCount: entry.alarmCount,
        ...(entry.catalogComplete !== undefined ? { catalogComplete: entry.catalogComplete } : {}),
        ...(entry.catalogChannels.length ? { catalogChannels: entry.catalogChannels } : {}),
      };
    });
  return [...localRows, ...dynamicRows];
}

export function refresh(s: Scene, runId: string, onTimeout?: (owner: Owner, binding: Binding) => void) {
  for (const o of [...s.devices, ...s.peers]) {
    for (const b of bindings(o)) {
      if (b.state !== 'REGISTERED') continue;
      const master = s.peers.find(p => p.status.peerId === b.peerId);
      if (!isOn(o) || master?.status.state !== 'READY' || master.status.generation !== b.upperGeneration) expire(b);
      else if (b.expiresAt && Date.parse(b.expiresAt) <= Date.now()) {
        onTimeout?.(o, b);
        expire(b);
      }
    }
  }
  for (const entry of s.dynamicRegistrations || []) {
    if (entry.state !== 'REGISTERED') continue;
    const master = s.peers.find(p => p.status.peerId === entry.upperPeerId);
    if (master?.status.state !== 'READY' || master.status.generation !== entry.upperGeneration ||
        Date.parse(entry.expiresAt) <= Date.now()) {
      entry.state = 'EXPIRED';
      entry.heartbeat = 'STALE';
    }
  }
  for (const p of s.peers) {
    const { name, passwordConfigured, credentialReady } = p.active;
    Object.assign(p.status, { name, passwordConfigured, credentialReady });
    if (p.active.role === 'GB_UPPER') {
      const rows = registrations(s, p, runId);
      const active = rows.filter(r => r.state.state === 'REGISTERED');
      p.status.associations = rows.map(r => r.target);
      if (p.active.source !== 'LOCAL') continue;
      p.status.registeredCount = active.length;
      p.status.channelCount = active.reduce((n, row) => n + row.channelCount, 0);
      p.status.lastHeartbeatAt = active.map(row => row.lastHeartbeatAt).filter(Boolean).sort().at(-1);
    }
  }
}
