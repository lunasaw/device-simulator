import type { DS2Peer } from '@/api/types';
import { IPV4_PATTERN, validAdvertisedIp } from '@/components/deviceCreateContract';

export const roles = {
  GB_UPPER: '国标上级平台', GB_LOWER: '国标下级平台', ONVIF_CLIENT: 'ONVIF 客户端',
  GB_DEVICE: '国标设备', ONVIF_DEVICE: 'ONVIF 设备',
};
export type Role = keyof typeof roles;
export type Source = 'LOCAL' | 'EXTERNAL';
export interface Credential {
  credentialRef: string; alias: string; protocol: 'GB28181' | 'ONVIF' | 'ANY'; scope: Source | 'ANY'; ready: boolean;
}
export interface Endpoint { targetRef: string; role: Role; alias: string }
export interface Address { ip: string; port?: number; scheme?: string; path?: string }
interface Network {
  mode: string; bindIp?: string; advertisedIp?: string; sipPort?: number; transport?: string;
  listenerId?: string; discoveryPort?: number; rtspPort?: number; soapPort?: number;
}
interface Grant { channelId: string; gbId?: string }
interface SharedSource extends Grant { deviceId: string; sourceChannelId: string }
export interface Upper {
  peerId: string; gbId?: string; grants?: Grant[]; credentialRef?: string; version?: string;
  expiresSeconds?: number; heartbeatSeconds?: number; reconnect?: boolean; transport?: string; realm?: string;
}
export interface PeerConfig {
  name: string; source: Source; role: Role; network?: Network; autoStart?: boolean; gbId?: string;
  version?: string; realm?: string; responsePolicy?: string; authMode?: string; registrationPolicy?: string;
  allowlistRef?: string; credentialRef?: string; profiles?: string[]; targetRef?: string; address?: Address;
  transport?: string; upperPeerId?: string; uppers?: Upper[]; sharedSources?: SharedSource[];
  passwordConfigured?: boolean; credentialReady?: boolean;
}
export type PeerDraft = Omit<PeerConfig, 'passwordConfigured' | 'credentialReady' | 'uppers' | 'sharedSources'> & {
  network: Network; address: Address; targetMode: 'ALIAS' | 'ADDRESS' | 'PASSIVE';
  password: string; passwordAction: 'KEEP' | 'REPLACE' | 'CLEAR';
  uppers: Upper[]; sharedSources: SharedSource[];
};

export function clearExclusiveTargets(d: PeerDraft) {
  const onvifDevice = d.role === 'ONVIF_DEVICE';
  if (d.targetMode === 'ALIAS') {
    d.address = onvifDevice ? { scheme: 'HTTP', ip: '' } : { ip: '' };
    d.upperPeerId = undefined;
  } else if (d.targetMode === 'ADDRESS') {
    d.targetRef = undefined;
    d.upperPeerId = undefined;
    d.address = onvifDevice
      ? { scheme: d.address.scheme || 'HTTP', ip: d.address.ip || '', port: d.address.port, path: d.address.path }
      : { ip: d.address.ip || '', port: d.address.port };
  } else {
    d.targetRef = undefined;
    d.address = { ip: '' };
  }
}

export function draftFor(peer?: DS2Peer, source: Source = 'LOCAL', role: Role = 'GB_UPPER'): PeerDraft {
  const s = peer?.saved as unknown as PeerConfig | undefined;
  const resolvedRole = s?.role || role;
  // Project read fields explicitly. No read-back secret or mask ever becomes an input.
  return {
    name: s?.name || '', source: s?.source || source, role: resolvedRole,
    network: { mode: 'SHARED_IP', ...(!s && resolvedRole === 'GB_UPPER' && { sipPort: 15061 }), ...s?.network },
    gbId: s?.gbId, realm: s?.realm, version: s?.version, responsePolicy: s?.responsePolicy || 'STANDARD',
    autoStart: s?.autoStart ?? false, profiles: s?.profiles ? [...s.profiles] : undefined,
    registrationPolicy: s?.registrationPolicy || 'OPEN', authMode: s?.authMode || 'DIGEST',
    allowlistRef: s?.allowlistRef, credentialRef: s?.credentialRef, password: '', passwordAction: s ? 'KEEP' : 'REPLACE',
    targetMode: s?.address ? 'ADDRESS' : s?.upperPeerId ? 'PASSIVE' : 'ALIAS',
    address: resolvedRole === 'ONVIF_DEVICE' ? { scheme: 'HTTP', ip: '', ...s?.address } : { ip: '', ...s?.address },
    targetRef: s?.targetRef, transport: s?.transport,
    upperPeerId: s?.upperPeerId, sharedSources: (s?.sharedSources || []).map(row => ({ ...row })),
    uppers: (s?.uppers || []).map(u => ({ ...u, grants: u.grants?.map(g => ({ ...g })) })),
  };
}

export function rebaseDraft(draft: PeerDraft, before: DS2Peer, latest: DS2Peer): PeerDraft {
  const original = draftFor(before);
  const next = draftFor(latest);
  const merge = <T extends object>(old: T, local: T, fresh: T) => {
    for (const key of Object.keys(local) as (keyof T)[]) {
      if (JSON.stringify(local[key]) !== JSON.stringify(old[key])) fresh[key] = local[key];
    }
  };
  const net = next.network;
  merge(original, draft, next);
  merge(original.network, draft.network, net);
  next.network = net;
  return next;
}

const identifier = /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,95}$/;
const gb = /^\d{20}$/;
const port = (v?: number) => !!v && Number.isInteger(v) && v >= 1 && v <= 65535;
const clean = (s?: string) => s?.trim() || undefined;

function lowerConfig(d: PeerDraft) {
  const ids = new Set<string>();
  const sourceCodes = new Map<string, string | undefined>();
  const sharedSources = d.sharedSources.map(row => {
    const channelId = row.channelId.trim();
    if (!identifier.test(channelId) || !row.deviceId || !row.sourceChannelId || ids.has(channelId))
      throw new Error('请选定源设备和通道，并填写唯一的下级通道 ID');
    ids.add(channelId);
    const gbId = clean(row.gbId);
    if (gbId && !gb.test(gbId)) throw new Error('共享编码须为 20 位数字');
    sourceCodes.set(channelId, gbId);
    return { channelId, deviceId: row.deviceId, sourceChannelId: row.sourceChannelId, gbId };
  });
  const uppers = d.uppers.map(u => {
    const codes = new Set<string>();
    const allowed = new Set<string>();
    const grants = (u.grants ?? sharedSources.map(row => ({ channelId: row.channelId, gbId: undefined }))).map(g => {
      if (!ids.has(g.channelId) || allowed.has(g.channelId)) throw new Error('授权通道不存在或重复，请检查共享源');
      allowed.add(g.channelId);
      const gbId = clean(g.gbId);
      const code = gbId || sourceCodes.get(g.channelId);
      if (code && (!gb.test(code) || codes.has(code))) throw new Error('每个上级下的共享编码须为唯一的 20 位数字');
      if (code) codes.add(code);
      return { channelId: g.channelId, gbId };
    });
    const { peerId, gbId, version, credentialRef, expiresSeconds, heartbeatSeconds, reconnect, realm, transport } = u;
    return { peerId, gbId, version, credentialRef, expiresSeconds, heartbeatSeconds, reconnect, realm, transport,
      grants: u.grants === undefined ? undefined : grants };
  });
  if (new Set(uppers.map(u => u.peerId)).size !== uppers.length) throw new Error('同一上级不能重复绑定');
  return { sharedSources, uppers };
}

export function writeConfig(d: PeerDraft, peer?: DS2Peer): Record<string, unknown> {
  const { role, source } = d;
  const name = d.name.trim();
  const credentialRef = clean(d.credentialRef);
  if (!name || name.length > 96) throw new Error('请输入不超过 96 字的测试端名称');
  if (peer && (peer.saved.source !== source || peer.saved.role !== role)) throw new Error('不能修改来源或角色');
  const local = source === 'LOCAL';
  const isGb = role.startsWith('GB_');
  const out: Record<string, unknown> = { name, source, role, ...(credentialRef && { credentialRef }) };
  if (local) {
    if (role === 'GB_DEVICE' || role === 'ONVIF_DEVICE') throw new Error('请从设备管理创建本地设备');
    const { mode, listenerId, sipPort, transport, soapPort, rtspPort, discoveryPort } = d.network;
    const bindIp = clean(d.network.bindIp);
    const advertisedIp = clean(d.network.advertisedIp);
    if (mode === 'DEDICATED_IP' && !bindIp) throw new Error('请填写独立监听地址');
    if (mode === 'SHARED_LISTENER' && !identifier.test(listenerId || '')) throw new Error('请填写有效的共享监听 ID');
    if (bindIp && !IPV4_PATTERN.test(bindIp)) throw new Error('监听地址须为 IPv4');
    if (advertisedIp && !validAdvertisedIp(advertisedIp)) throw new Error('请填写可达的 IPv4，不能通告 0.0.0.0');
    if (sipPort != null && !port(sipPort)) throw new Error('本地监听端口必须为 1–65535 的整数');
    if (isGb || peer?.saved.network || bindIp || advertisedIp || mode !== 'SHARED_IP')
      out.network = { mode, bindIp, advertisedIp, sipPort, transport, soapPort, rtspPort, discoveryPort,
        listenerId: mode === 'SHARED_LISTENER' ? listenerId : undefined };
    if (d.autoStart || peer) out.autoStart = !!d.autoStart;
  } else if (d.targetMode === 'ALIAS') {
    const targetRef = clean(d.targetRef);
    if (!targetRef || !identifier.test(targetRef)) throw new Error('请输入已批准的目标别名（targetRef）');
    out.targetRef = targetRef;
  } else if (d.targetMode === 'ADDRESS') {
    if (role === 'ONVIF_DEVICE') {
      const { ip, port: servicePort, scheme } = d.address;
      const path = clean(d.address.path);
      if (!validAdvertisedIp(ip.trim()) || !port(servicePort)) throw new Error('请检查目标地址 /address/ip 和端口');
      if (path && !/^\/[A-Za-z0-9_./-]+$/.test(path)) throw new Error('请填写不含凭据的 ONVIF 服务路径');
      out.address = { ip: ip.trim(), port: servicePort, scheme, ...(path && { path }) };
    } else if (isGb) {
      const ip = (d.address.ip || '').trim();
      const servicePort = d.address.port;
      if (!validAdvertisedIp(ip) || !port(servicePort)) {
        throw new Error('请填写合法可达的 IPv4（禁止 0.0.0.0）与 1–65535 端口');
      }
      out.address = { ip, port: servicePort };
    } else {
      throw new Error('该角色仅支持获准目标别名（targetRef）');
    }
  } else if (d.targetMode === 'PASSIVE') {
    if (role !== 'GB_DEVICE' && role !== 'GB_LOWER') {
      throw new Error('仅外部国标设备或国标下级平台支持被动注册引用');
    }
    const upperPeerId = clean(d.upperPeerId);
    if (!upperPeerId || !identifier.test(upperPeerId)) throw new Error('请选择所属本地国标上级');
    const passiveGbId = clean(d.gbId);
    if (!passiveGbId || !gb.test(passiveGbId)) throw new Error('被动注册必须填写 20 位国标编码');
    out.upperPeerId = upperPeerId;
  } else {
    throw new Error('请选择有效的外部目标配置方式');
  }
  if (!isGb) return { ...out, ...(d.profiles !== undefined && { profiles: d.profiles }) };
  if ((local ? d.network.transport : d.transport) === 'TCP') throw new Error('当前阶段不支持 SIP TCP');
  const gbId = clean(d.gbId);
  if (gbId && !gb.test(gbId)) throw new Error('国标编码须为 20 位数字');
  if (gbId) out.gbId = gbId;
  const realm = clean(d.realm);
  if (realm) out.realm = realm;
  if (d.version) out.version = d.version;
  if (!local) {
    if (d.transport) out.transport = d.transport;
  } else if (peer || d.responsePolicy !== 'STANDARD') out.responsePolicy = d.responsePolicy;
  if (d.passwordAction === 'CLEAR' && peer) out.clearPassword = true;
  if (d.passwordAction === 'REPLACE' && d.password) {
    if (!d.password.trim() || /^[*•●·]+$/.test(d.password.trim()) || d.password.length > 512)
      throw new Error('请填写有效口令，不能使用掩码或空白字符');
    out.password = d.password;
  }
  if (local && role === 'GB_UPPER') {
    if (d.registrationPolicy === 'ALLOWLIST') {
      const ref = clean(d.allowlistRef);
      if (!ref || !identifier.test(ref)) throw new Error('ALLOWLIST 必须填写有效的准入清单别名');
      out.allowlistRef = ref;
    }
    const retaining = peer?.saved.passwordConfigured && !out.clearPassword;
    if (d.authMode === 'NONE' && (credentialRef || out.password || retaining))
      throw new Error('免鉴权与密码或凭据别名冲突，请先明确清除');
    // Preserve the minimal legacy create payload when both defaults are untouched.
    if (peer || d.authMode !== 'DIGEST' || d.registrationPolicy !== 'OPEN' || out.password || credentialRef) {
      out.authMode = d.authMode;
      out.registrationPolicy = d.registrationPolicy;
    }
  }
  if (local && role === 'GB_LOWER') Object.assign(out, lowerConfig(d));
  return out;
}
