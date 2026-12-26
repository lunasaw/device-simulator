import type { DS2Device, DS2Peer, DS2UpperBindingConfig } from './types';

export type Json = Record<string, any>;
export class Refusal extends Error {
  constructor(readonly status: number, readonly code: string, message: string, readonly field?: string,
    readonly extra: Json = {}) {
    super(message);
  }
}

export function check(condition: unknown, field: string): asserts condition {
  if (!condition) throw new Refusal(400, 'INVALID_INPUT', '请核对字段及其适用条件', field);
}
export function requireRole(condition: unknown): asserts condition {
  if (!condition) throw new Refusal(422, 'ROLE_MISMATCH', '协议方向、角色或来源不匹配');
}
export function ready(condition: unknown, reason: string): asserts condition {
  if (!condition) throw new Refusal(422, 'PRECONDITION', reason);
}
export function allowed(condition: unknown, field?: string): asserts condition {
  if (!condition) throw new Refusal(403, 'TARGET_DENIED', '目标不在授权范围内', field);
}
export function supported(condition: unknown): asserts condition {
  if (!condition) throw new Refusal(422, 'UNSUPPORTED', '离线环境不支持此动作或传输');
}
export function found<T>(value: T | undefined): T {
  if (!value) throw new Refusal(404, 'NOT_FOUND', '未找到本场景中的对象');
  return value;
}
export function fields(value: unknown, keys: string[], path = ''): asserts value is Json {
  check(value && typeof value === 'object' && !Array.isArray(value), path || '/');
  check(Object.keys(value).every(k => keys.includes(k)), path || '/');
}
export function isId(value: unknown): value is string {
  return typeof value === 'string' && /^[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,95}$/.test(value);
}
const isGb = (value: unknown) => typeof value === 'string' && /^\d{20}$/.test(value);
const port = (p: number) => Number.isInteger(p) && p > 0 && p <= 65535;

export const endpoints = [
  ['voglander-dev-sip', 'GB_UPPER', '外部上级乙', 5060],
  ['camera-test', 'GB_DEVICE', '外部国标设备', 5062],
  ['cascade-test', 'GB_LOWER', '外部下级', 5064],
  ['client-test', 'ONVIF_CLIENT', '外部客户端', 9080],
  ['loopback', 'ONVIF_DEVICE', '本机', 9090],
].map(([targetRef, role, alias, port]) => ({ targetRef, role, alias, address: '127.0.0.1:' + port, credentialReady: true }));
export const credentials = ['gb-upper-a', 'owner', 'cred-gb-upper-b', 'onvif-local'].map(credentialRef => ({
  credentialRef, alias: credentialRef, protocol: credentialRef === 'onvif-local' ? 'ONVIF' : 'GB28181',
  scope: 'ANY', ready: true,
}));

function credential(ref: unknown, protocol: string, path: string) {
  if (ref === undefined) return;
  check(isId(ref), path);
  if (!credentials.some(c => c.credentialRef === ref && c.protocol === protocol && c.ready)) {
    throw new Refusal(422, 'MISSING_REFERENCE', '凭据别名不可用', path);
  }
}

// Offline deployment permits only synthetic loopback endpoints. No resolution or socket I/O.
function loopback(ip: unknown, path: string) {
  check(typeof ip === 'string' && ip.split('.').length === 4 &&
    ip.split('.').every(n => /^([1-9]\d{0,2}|0)$/.test(n) && Number(n) <= 255), path);
  allowed(ip.startsWith('127.'), path);
}

export function validateNetwork(n: Json, path: string) {
  fields(n, ['mode', 'bindIp', 'advertisedIp', 'listenerId', 'transport', 'sipPort', 'soapPort', 'rtspPort', 'discoveryPort'], path);
  check(['SHARED_IP', 'DEDICATED_IP', 'SHARED_LISTENER'].includes(n.mode), path + '/mode');
  check(n.mode !== 'DEDICATED_IP' || n.bindIp, path + '/bindIp');
  check(n.mode === 'SHARED_LISTENER' ? isId(n.listenerId) : n.listenerId === undefined, path + '/listenerId');
  if (n.bindIp !== undefined) loopback(n.bindIp, path + '/bindIp');
  if (n.advertisedIp !== undefined) loopback(n.advertisedIp, path + '/advertisedIp');
  for (const key of ['sipPort', 'soapPort', 'rtspPort', 'discoveryPort']) {
    if (n[key] !== undefined) check(port(n[key]), path + '/' + key);
  }
  supported(!n.transport || n.transport === 'UDP');
}

export function validateBindings(uppers: DS2UpperBindingConfig[], channels: Json[], peers: DS2Peer[], path: string) {
  check(Array.isArray(uppers), path);
  const seen = new Set<string>();
  for (const [i, up] of uppers.entries()) {
    const p = path + '/' + i;
    fields(up, ['peerId', 'gbId', 'grants', 'credentialRef', 'version', 'expiresSeconds', 'heartbeatSeconds', 'reconnect', 'transport', 'realm'], p);
    check(isId(up.peerId) && !seen.has(up.peerId), p + '/peerId');
    seen.add(up.peerId);
    const upper = peers.find(peer => peer.status.peerId === up.peerId);
    requireRole(found(upper).active.role === 'GB_UPPER');
    validateGb(up, p);
    credential(up.credentialRef, 'GB28181', p + '/credentialRef');
    for (const key of ['expiresSeconds', 'heartbeatSeconds']) {
      if (up[key] !== undefined) check(Number.isInteger(up[key]) && Number(up[key]) > 0 && Number(up[key]) <= 2147483647, p + '/' + key);
    }
    check(up.reconnect === undefined || typeof up.reconnect === 'boolean', p + '/reconnect');
    if (up.grants !== undefined) check(Array.isArray(up.grants), p + '/grants');
    const shared = new Set<string>();
    const codes = new Set<string>();
    for (const grant of up.grants ?? channels.map<Json>(({ channelId }) => ({ channelId }))) {
      fields(grant, ['channelId', 'gbId'], p + '/grants');
      const source = channels.find(c => c.channelId === grant.channelId);
      check(source && !shared.has(grant.channelId), p + '/grants');
      shared.add(grant.channelId);
      const code = grant.gbId ?? source.gbId ?? source.code;
      if (code !== undefined) {
        check(isGb(code) && !codes.has(code), p + '/grants');
        codes.add(code);
      }
    }
  }
}

function validateGb(c: Json, path: string) {
  if (c.gbId !== undefined) check(isGb(c.gbId), path + '/gbId');
  if (c.realm !== undefined) check(typeof c.realm === 'string' && c.realm.trim() && c.realm.length <= 64, path + '/realm');
  if (c.version !== undefined) check(['2011', '2016', '2022'].includes(c.version), path + '/version');
  supported(c.transport === undefined || c.transport === 'UDP');
}

// Only old loopback configs can use the implicit Digest fixture. Read models
// project the defaults, so an unmodified projection can also be saved again.
function legacyDigest(input: Json, old?: Json) {
  const security = ['realm', 'registrationPolicy', 'authMode'];
  if (input.clearPassword || (old && (!old.credentialReady || old.passwordConfigured || old.credentialRef))) return false;
  if (security.every(key => input[key] === undefined)) return true;
  return !!old && (input.gbId ?? old.gbId) === old.gbId && security.every(key => input[key] === old[key]);
}

export function peerConfig(
  input: Json,
  peers: DS2Peer[],
  devices: DS2Device[],
  ordinal: number,
  old?: Json,
  opts?: { allowRegistrationRef?: boolean },
): Json {
  const p = old ? '/config' : '';
  check(input && typeof input === 'object', p || '/');
  const { role, source, name, password, clearPassword, ...rest } = input;
  const local = source === 'LOCAL';
  const gb = ['GB_UPPER', 'GB_LOWER', 'GB_DEVICE'].includes(role);
  check(local || source === 'EXTERNAL', p + '/source');
  check(typeof name === 'string' && name.trim() && name.length <= 96, p + '/name');
  requireRole(!old || (old.role === role && old.source === source));
  requireRole(gb || role === 'ONVIF_CLIENT' || role === 'ONVIF_DEVICE');
  requireRole(!local || !['GB_DEVICE', 'ONVIF_DEVICE'].includes(role));

  const keys = ['credentialRef'];
  if (local) keys.push('network', 'autoStart');
  else keys.push('targetRef', 'address');
  if (gb) {
    keys.push('gbId', 'version', 'realm');
    if (!local) keys.push('transport', 'upperPeerId', 'registrationRef');
    else if (role === 'GB_UPPER') keys.push('authMode', 'responsePolicy', 'registrationPolicy', 'allowlistRef');
    else keys.push('uppers', 'sharedSources', 'responsePolicy');
  } else keys.push('profiles');
  fields(rest, keys, p);
  credential(rest.credentialRef, gb ? 'GB28181' : 'ONVIF', p + '/credentialRef');
  const cfg: Json = { name, role, source, ...rest };
  if (cfg.network !== undefined) validateNetwork(cfg.network, p + '/network');
  if (cfg.autoStart !== undefined) check(typeof cfg.autoStart === 'boolean', p + '/autoStart');
  if (cfg.profiles !== undefined) {
    check(Array.isArray(cfg.profiles) && cfg.profiles.every((v: string) => ['S', 'T', 'G', 'M'].includes(v)) &&
      new Set(cfg.profiles).size === cfg.profiles.length, p + '/profiles');
  }
  if (!local) {
    check([cfg.address, cfg.targetRef, cfg.upperPeerId].filter(v => v !== undefined).length === 1, p + '/targetRef');
    if (cfg.registrationRef !== undefined) {
      check(!old && cfg.upperPeerId !== undefined && ['GB_DEVICE', 'GB_LOWER'].includes(role), p + '/registrationRef');
      const ref = cfg.registrationRef;
      fields(ref, ['target', 'runId', 'upperGeneration', 'leaseId'], p + '/registrationRef');
      fields(ref.target, ['kind', 'id', 'sceneId', 'generation', 'bindingId', 'peerId', 'protocol'], p + '/registrationRef/target');
      check(ref.target.kind === 'PEER' && isId(ref.target.id) && isId(ref.target.sceneId), p + '/registrationRef/target');
      if (ref.target.protocol !== undefined) check(ref.target.protocol === 'GB28181', p + '/registrationRef/target/protocol');
      if (ref.target.generation !== undefined) check(Number.isInteger(ref.target.generation) && ref.target.generation >= 1, p + '/registrationRef/target/generation');
      check(isId(ref.runId) && Number.isInteger(ref.upperGeneration) && ref.upperGeneration >= 1 && isId(ref.leaseId), p + '/registrationRef');
      if (!opts?.allowRegistrationRef) throw new Refusal(410, 'EXPIRED', '本次离线运行没有对应的动态租约');
      delete cfg.registrationRef;
    }
    if (cfg.upperPeerId !== undefined) {
      check(['GB_DEVICE', 'GB_LOWER'].includes(role) && isGb(cfg.gbId), p + '/upperPeerId');
      const owner = found(peers.find(item => item.status.peerId === cfg.upperPeerId));
      requireRole(owner.active.role === 'GB_UPPER' && owner.active.source === 'LOCAL');
    } else if (cfg.targetRef !== undefined) {
      allowed(endpoints.some(e => e.targetRef === cfg.targetRef && e.role === role), p + '/targetRef');
    } else {
      const addr = cfg.address;
      check(role !== 'ONVIF_CLIENT' && addr, p + '/address');
      fields(addr, gb ? ['ip', 'port'] : ['ip', 'port', 'scheme', 'path'], p + '/address');
      loopback(addr.ip, p + '/address/ip');
      check(port(addr.port), p + '/address/port');
      if (!gb) {
        check(['HTTP', 'HTTPS'].includes(addr.scheme), p + '/address/scheme');
        check(addr.path === undefined || (typeof addr.path === 'string' && /^\/[A-Za-z0-9_./-]+$/.test(addr.path)), p + '/address/path');
      }
    }
  }

  if (password !== undefined) check(gb && typeof password === 'string' && password.trim() && password.length <= 512 &&
    !/^[*•]+$/.test(password), p + '/password');
  if (clearPassword !== undefined) check(gb && old && clearPassword === true && password === undefined, p + '/clearPassword');
  if (!gb) return cfg;
  validateGb(cfg, p);
  supported(cfg.version !== '2011');
  cfg.passwordConfigured = clearPassword ? false : password !== undefined || !!old?.passwordConfigured;
  if (local) {
    supported(cfg.network?.mode !== 'SHARED_LISTENER');
    cfg.gbId ??= old?.gbId ?? '340200000020' + String(ordinal).padStart(8, '0');
    cfg.realm ??= cfg.gbId.slice(0, 10);
    cfg.responsePolicy ??= 'STANDARD';
    check(['STANDARD', 'REJECT_AUTH', 'REJECT_BUSY'].includes(cfg.responsePolicy), p + '/responsePolicy');
    if (role === 'GB_UPPER') {
      cfg.authMode ??= 'DIGEST';
      cfg.registrationPolicy ??= 'OPEN';
      check(['DIGEST', 'NONE'].includes(cfg.authMode) &&
        !(cfg.authMode === 'NONE' && (cfg.passwordConfigured || cfg.credentialRef)), p + '/authMode');
      if (cfg.registrationPolicy === 'ALLOWLIST') {
        check(isId(cfg.allowlistRef), p + '/allowlistRef');
        if (cfg.allowlistRef !== 'office') throw new Refusal(422, 'MISSING_REFERENCE', '准入清单不可用', p + '/allowlistRef');
      } else check(cfg.registrationPolicy === 'OPEN' && cfg.allowlistRef === undefined, p + '/registrationPolicy');
    } else {
      const sources = cfg.sharedSources ?? [];
      check(Array.isArray(sources), p + '/sharedSources');
      const seen = new Set<string>();
      for (const item of sources) {
        fields(item, ['deviceId', 'sourceChannelId', 'channelId', 'gbId'], p + '/sharedSources');
        check(isId(item.channelId) && !seen.has(item.channelId) && (item.gbId === undefined || isGb(item.gbId)), p + '/sharedSources');
        seen.add(item.channelId);
        const dev = found(devices.find(d => d.status.deviceId === item.deviceId));
        check(dev.active.channels.some(c => c.channelId === item.sourceChannelId), p + '/sharedSources');
      }
      validateBindings(cfg.uppers ?? [], sources, peers, p + '/uppers');
      supported(!cfg.uppers?.some((up: DS2UpperBindingConfig) => up.version === '2011'));
    }
    if (cfg.authMode !== 'NONE' && !cfg.passwordConfigured && !cfg.credentialRef && !legacyDigest(input, old)) {
      throw new Refusal(422, 'MISSING_REFERENCE', '国标凭据缺失，请提供口令或有效的部署凭据别名');
    }
  }
  // Local loopback has a legacy Digest fixture. Anonymous registrations remain unauthenticated.
  cfg.credentialReady = !!(cfg.passwordConfigured || cfg.credentialRef || (local && cfg.authMode !== 'NONE'));
  return cfg;
}

export function makePeer(sceneId: string, peerId: string, cfg: Json, running = false): DS2Peer {
  return {
    saved: structuredClone(cfg), active: structuredClone(cfg), revision: 1, activeRevision: 1, applyState: 'ACTIVE',
    status: { sceneId, peerId, name: cfg.name, role: cfg.role, source: cfg.source, associations: [],
      state: cfg.source === 'EXTERNAL' ? 'EXTERNAL' : running ? 'READY' : 'STOPPED', generation: running ? 1 : 0 },
  };
}

export function validateDeviceLinks(changes: Json, existing: Json, peers: DS2Peer[], devices: DS2Device[], path: string) {
  const cfg = { ...existing, ...changes };
  check(Array.isArray(cfg.protocols) && cfg.protocols.length && new Set(cfg.protocols).size === cfg.protocols.length &&
    cfg.protocols.every((v: string) => ['ONVIF', 'GB28181'].includes(v)), path + '/protocols');
  check(!cfg.protocols.includes('ONVIF') || (Array.isArray(cfg.profiles) && cfg.profiles.length &&
    cfg.profiles.every((v: string) => ['S', 'T', 'G', 'M'].includes(v))), path + '/profiles');
  check(cfg.protocols.includes('GB28181') || (Array.isArray(cfg.uppers) && !cfg.uppers.length), path + '/uppers');
  credential(cfg.onvifCredentialRef, 'ONVIF', path + '/onvifCredentialRef');
  if (changes.identity !== undefined) {
    const id = changes.identity;
    fields(id, ['gbId', 'onvifUuid', 'serial', 'mac', 'manufacturer', 'hardware', 'model', 'firmware'], path + '/identity');
    check(Object.keys(id).length > 0 && (!('gbId' in id) || isGb(id.gbId)), path + '/identity/gbId');
    if (id.gbId && devices.some(d => d.active.identity.gbId === id.gbId)) {
      throw new Refusal(409, 'RESOURCE_CONFLICT', '国标身份已被使用', path + '/identity/gbId');
    }
  }
  if (changes.network !== undefined) validateNetwork(changes.network, path + '/network');
  if (changes.name !== undefined) check(typeof changes.name === 'string' && changes.name.trim(), path + '/name');
  if (changes.channels !== undefined) {
    const ids = new Set<string>();
    check(Array.isArray(cfg.channels) && cfg.channels.length, path + '/channels');
    for (const c of cfg.channels) {
      fields(c, ['channelId', 'gbId', 'name', 'enabled', 'source', 'capabilities'], path + '/channels');
      check(isId(c.channelId) && !ids.has(c.channelId) && typeof c.name === 'string' && c.name.trim() &&
        typeof c.enabled === 'boolean' && ['BUILTIN', 'IPC'].includes(c.source?.type) &&
        (!c.gbId || isGb(c.gbId)), path + '/channels');
      if (c.capabilities !== undefined) check(Array.isArray(c.capabilities) && c.capabilities.every((key: string) =>
        ['PTZ', 'PRESET', 'CRUISE', 'SCAN', 'AUDIO', 'EVENTS', 'POSITION', 'REPLAY'].includes(key)), path + '/channels');
      ids.add(c.channelId);
      if (c.source.type === 'IPC') {
        fields(c.source, ['type', 'ipcId', 'access'], path + '/channels');
        check(c.source.access === undefined || ['DIRECT', 'ONVIF_RTSP'].includes(c.source.access), path + '/channels');
        const source = found(devices.find(d => d.status.deviceId === c.source.ipcId));
        requireRole(cfg.kind === 'NVR' && source.active.kind !== 'NVR');
      } else fields(c.source, ['type'], path + '/channels');
    }
  }
  if (changes.uppers !== undefined || changes.channels !== undefined) {
    validateBindings(cfg.uppers, cfg.channels, peers, path + '/uppers');
  }
}
