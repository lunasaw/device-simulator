import type { DS2Device, DS2Lab, DS2Peer, DS2Target, DS2UpperBindingStatus } from './types';
import { allowed, check, fields, found, isId, ready, Refusal, requireRole, supported, type Json } from './mock-peer-config';

export interface DynamicRegistrationEntry {
  targetId: string;
  sceneId: string;
  upperPeerId: string;
  deviceGbId: string;
  bindingId: string;
  leaseId: string;
  runId: string;
  upperGeneration: number;
  origin: 'DYNAMIC_EXTERNAL' | 'EXTERNAL_PEER';
  resolvedRole?: 'GB_DEVICE' | 'GB_LOWER';
  linkedPeerId?: string;
  authenticated: boolean;
  state: 'REGISTERED' | 'EXPIRED' | 'REJECTED' | 'MANUAL_OFF';
  heartbeat: 'FRESH' | 'STALE' | 'PAUSED' | 'NONE';
  remoteAddress: { ip: string; port: number };
  transport: 'UDP' | 'TCP';
  expiresAt: string;
  lastHeartbeatAt?: string;
  lastAckAt?: string;
  alarmCount: number;
  catalogComplete?: boolean;
  catalogChannels: Array<{
    target: DS2Target;
    name: string;
    sharedCode: string;
    online?: boolean;
  }>;
}

export type Scene = {
  sceneId: string;
  peers: DS2Peer[];
  devices: DS2Device[];
  labs: DS2Lab[];
  dynamicRegistrations?: DynamicRegistrationEntry[];
};
export type Binding = DS2UpperBindingStatus & { sharedChannels: Json[]; gbId: string; generation: number;
  expiresAt?: string; upperGeneration?: number; leaseId?: string };
export const bindings = (owner: DS2Peer | DS2Device) => (owner.status.bindings ?? []) as Binding[];
export const managedActions = ['registration', 'lowerRegistration'];
export const controllerActions = ['query', 'remotePtz', 'remoteDevice', 'play', 'subscribe', 'playbackControl', 'subscriptionControl', 'stopSession'];
export const deviceTarget = (sceneId: string, id: string) => ({ kind: 'DEVICE', id, sceneId });
export const peerTarget = (sceneId: string, id: string) => ({ kind: 'PEER', id, sceneId });
export const findPeer = (s: Scene, id?: string) => found(s.peers.find(p => p.status.peerId === id));
export const findDevice = (s: Scene, id?: string) => found(s.devices.find(d => d.status.deviceId === id));
export function labOf(s: Scene, labId: string, active = true) {
  const lab = found(s.labs.find(l => l.labId === labId));
  if (active && lab.closedAt) throw new Refusal(410, 'EXPIRED', '观察视图已经关闭');
  if (active && lab.bindingId) {
    const { binding } = resolvePair(s, lab.pair);
    if (binding && binding.bindingId !== lab.bindingId) throw new Refusal(410, 'EXPIRED', '视图所属绑定已更换');
  }
  return lab;
}
export function directions(pair: DS2Lab['pair']) {
  const gb = pair.protocol === 'GB28181';
  return { gb, managed: (gb ? pair.initiator : pair.responder)!, controller: (gb ? pair.responder : pair.initiator)! };
}

function verifyEndpoint(t: DS2Target, s: Scene, protocol: string) {
  fields(t, ['kind', 'id', 'sceneId', 'protocol', 'bindingId', 'generation', 'peerId', 'deviceId', 'channelId']);
  check(isId(t.id), '/pair');
  allowed(t.sceneId === s.sceneId);
  requireRole(!t.protocol || t.protocol === protocol);
  requireRole(t.kind === 'DEVICE' || t.kind === 'PEER');
}

function dynamicBinding(entry: DynamicRegistrationEntry): Binding {
  return {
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
    leaseId: entry.state === 'REGISTERED' ? entry.leaseId : undefined,
    transport: entry.transport,
    sharedChannels: entry.catalogChannels.map(c => ({ channelId: String(c.target.id), gbId: c.sharedCode })),
  };
}

export function resolvePair(s: Scene, pair: DS2Lab['pair']) {
  fields(pair, ['initiator', 'responder', 'protocol', 'channelId', 'leaseId', 'managedRole', 'profileToken'], '/pair');
  const { gb, managed, controller } = directions(pair);
  requireRole(gb || pair.protocol === 'ONVIF');
  verifyEndpoint(managed, s, pair.protocol);
  verifyEndpoint(controller, s, pair.protocol);
  requireRole(controller.kind === 'PEER');
  const master = findPeer(s, controller.id);
  requireRole(master.active.role === (gb ? 'GB_UPPER' : 'ONVIF_CLIENT'));
  const device = managed.kind === 'DEVICE' ? findDevice(s, managed.id) : undefined;
  const savedPeer = !device ? s.peers.find(p => p.status.peerId === managed.id) : undefined;
  const dynamic = !device && gb ? (s.dynamicRegistrations || []).find(entry =>
    entry.upperPeerId === controller.id &&
    (savedPeer
      ? (entry.linkedPeerId === savedPeer.status.peerId || (savedPeer.active.gbId && entry.deviceGbId === savedPeer.active.gbId))
      : (entry.targetId === managed.id || entry.linkedPeerId === managed.id)) &&
    (!pair.leaseId || entry.leaseId === pair.leaseId)
  ) : undefined;
  const peer = !device ? (savedPeer ?? (dynamic ? undefined : findPeer(s, managed.id))) : undefined;
  const role = peer?.active.role ?? (dynamic ? (dynamic.resolvedRole ?? pair.managedRole) : (gb ? 'GB_DEVICE' : 'ONVIF_DEVICE'));
  if (device) requireRole(device.active.protocols.includes(pair.protocol));
  requireRole(gb ? role === 'GB_DEVICE' || role === 'GB_LOWER' : role === 'ONVIF_DEVICE');
  requireRole(pair.managedRole === undefined || (gb && pair.managedRole === role && (!dynamic?.resolvedRole || dynamic.resolvedRole === pair.managedRole)));
  requireRole(master.active.source === 'LOCAL' || (peer?.active.source !== 'EXTERNAL' && !dynamic));
  requireRole(gb ? pair.profileToken === undefined : pair.leaseId === undefined);
  if (pair.profileToken !== undefined) check(isId(pair.profileToken), '/pair/profileToken');
  if (pair.channelId !== undefined) check(isId(pair.channelId), '/pair/channelId');
  if (peer?.active.upperPeerId) allowed(peer.active.upperPeerId === controller.id);
  const owner = device ?? peer;
  const binding = gb ? (owner ? bindings(owner).find(b => b.peerId === controller.id) : undefined) ?? (dynamic ? dynamicBinding(dynamic) : undefined) : undefined;
  for (const side of [managed, controller]) {
    if (side.bindingId !== undefined) allowed(side.bindingId === binding?.bindingId);
    if (side.deviceId !== undefined) allowed(!!device && side.deviceId === managed.id);
    if (side.peerId !== undefined) allowed(side.peerId === controller.id || ((!!peer || !!dynamic) && side.peerId === managed.id));
    if (side.channelId !== undefined) allowed(side.channelId === pair.channelId);
    if (side.generation !== undefined) {
      const targetGen = side === managed ? (owner?.status.generation ?? 1) : master.status.generation;
      if (side.generation !== targetGen) throw new Refusal(410, 'EXPIRED', '已选择的运行代次失效');
    }
  }
  if (!owner && dynamic) {
    if (!pair.leaseId || dynamic.leaseId !== pair.leaseId || dynamic.state !== 'REGISTERED' ||
        dynamic.upperGeneration !== master.status.generation || Date.parse(dynamic.expiresAt) <= Date.now()) {
      throw new Refusal(410, 'EXPIRED', '动态注册租约已失效');
    }
  } else if (pair.leaseId !== undefined && (!binding || binding.leaseId !== pair.leaseId || binding.state !== 'REGISTERED' ||
      (binding.expiresAt && Date.parse(binding.expiresAt) <= Date.now()))) {
    throw new Refusal(410, 'EXPIRED', '注册租约已失效');
  }
  return { pair, managed, controller, master, device, peer, dynamic, owner, binding, gb, role: String(role) };
}
export type Resolved = ReturnType<typeof resolvePair>;

export function profiles(res: Resolved) {
  const selected = res.master.active.profiles as string[] | undefined;
  return res.device?.active.profiles.filter(p => p !== 'M' && (!selected?.length || selected.includes(p))) ?? [];
}
export function channelEntries(res: Resolved): Array<Json & { target: DS2Target }> {
  const { device, dynamic, managed, gb, binding } = res;
  if (!device && dynamic) {
    return dynamic.catalogChannels.map(ch => ({
      target: ch.target,
      name: ch.name || String(ch.target.id),
      online: ch.online ?? true,
      sharedCode: ch.sharedCode,
    }));
  }
  const rows = device?.active.channels ?? [];
  return rows.flatMap<Json & { target: DS2Target }>((ch, index) => {
    const id = ch.channelId!;
    const grant = binding?.sharedChannels.find(g => g.channelId === id);
    if (ch.enabled === false || (gb && !grant)) return [];
    const state = device!.status.channels?.find(c => c.channelId === id);
    const target = { kind: 'CHANNEL', id, channelId: id, sceneId: managed.sceneId, deviceId: managed.id };
    const entry = { target, name: ch.name || id, online: state?.online ?? false };
    return gb ? [{ ...entry, sharedCode: grant?.gbId || ch.gbId || ch.code ||
      '340200000013' + String(index + 1).padStart(8, '0') }] :
      [{ ...entry, profileToken: managed.id + ':' + id + ':main' }];
  });
}

export function authorize(res: Resolved, action: string, input: Json = {}) {
  const { pair, master, peer, owner, device, dynamic, binding, gb } = res;
  if (managedActions.includes(action)) {
    requireRole(gb && (action === 'registration' ? !!device : peer?.active.source === 'LOCAL'));
    ready(binding, '请先绑定选中的上级');
    ready(device ? device.status.gb === 'READY' : peer?.status.state === 'READY', '被管对象未启动');
    return;
  }
  requireRole(master.active.source === 'LOCAL');
  if (action === 'remoteDevice') requireRole(!!device);
  ready(master.status.state === 'READY', '本地主控端未启动');
  if (gb) {
    ready(binding?.state === 'REGISTERED' && binding.upperGeneration === master.status.generation &&
      (!binding.expiresAt || Date.parse(binding.expiresAt) > Date.now()), '没有有效的国标注册绑定');
    supported(binding.transport === 'UDP' && master.active.version !== '2011' &&
      !(owner?.active.uppers as Json[] | undefined)?.some(u => u.peerId === master.status.peerId && u.version === '2011'));
  }
  ready(device || dynamic, '当前没有可重放的被管端协议响应');
  if (device) {
    ready(device.status.network !== 'DOWN' && (gb ? device.status.gb : device.status.onvif) === 'READY', '设备协议未就绪');
  }
  if (!gb) supported(profiles(res).length > 0);
  if (action === 'play') {
    supported((input.mediaEngine ?? 'BUILTIN') === 'BUILTIN' && !input.tcpMode &&
      (gb ? (input.transport ?? 'UDP') === 'UDP' : ['RTSP_TCP', 'RTSP_UDP'].includes(input.transport ?? 'RTSP_TCP')));
  }
  if (action === 'query' && input.type) {
    requireRole(gb ? !['PROFILES', 'STREAM_URI', 'SERVICES', 'CAPABILITIES', 'SNAPSHOT_URI', 'EVENTS'].includes(input.type) :
      !['CATALOG', 'POSITION'].includes(input.type));
  }
  const needsChannel = ['play', 'remotePtz', 'playbackControl'].includes(action) ||
    ['RECORDINGS', 'PTZ_STATUS', 'PRESETS', 'STREAM_URI', 'SNAPSHOT_URI'].includes(input.type);
  if (needsChannel) ready(pair.channelId, '请明确选择通道');
  const entries = channelEntries(res);
  const token = input.media?.profileToken ?? input.profileToken ?? pair.profileToken;
  const entry = entries.find(e => e.target.id === pair.channelId || (gb && e.sharedCode === pair.channelId));
  if (pair.channelId && !entry && gb && device) {
    if (device.active.channels.some(c => c.channelId === pair.channelId || (c.gbId ?? c.code) === pair.channelId)) {
      throw new Refusal(403, 'NOT_SHARED', '上级未获该通道授权');
    }
  }
  if (pair.channelId) ready(entry, '所选通道不存在或映射尚未就绪');
  if (token !== undefined) {
    requireRole(!gb);
    ready(token && (!pair.profileToken || token === pair.profileToken) &&
      (entry ? entry.profileToken === token : entries.some(e => e.profileToken === token)), 'Profile token 不属于当前设备或通道');
  }
  if (needsChannel) {
    ready(entry?.online, '所选通道已离线');
    if (action === 'remotePtz' && device) {
      supported(device.status.channels?.find(c => c.channelId === entry.target.id)?.capabilities.includes('PTZ'));
    }
  }
  return entry;
}
