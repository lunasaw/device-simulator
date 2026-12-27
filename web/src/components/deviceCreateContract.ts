import type { DS2Peer, DS2Template } from '@/api/types';

export type DS2DeviceKind = 'IPC' | 'NVR';
export type DS2OnvifProfile = 'S' | 'T' | 'G' | 'M';
export type DS2GbVersion = '2011' | '2016' | '2022';
export type DS2NetworkMode = 'SHARED_IP' | 'DEDICATED_IP' | 'SHARED_LISTENER';

export const ONVIF_PROFILE_OPTIONS: ReadonlyArray<DS2OnvifProfile> = ['S', 'T', 'G', 'M'];
export const DEFAULT_ONVIF_PROFILES: ReadonlyArray<DS2OnvifProfile> = ['S'];
const VALID_ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9_.:-]*$/;
export const IPV4_PATTERN = /^(?:25[0-5]|2[0-4]\d|1?\d?\d)(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){3}$/;

export interface DeviceCreateFormState {
  templateId: string;
  name: string;
  kind: DS2DeviceKind;
  enableGb: boolean;
  enableOnvif: boolean;
  peerIds: string[];
  channelCount: number;
  networkMode: DS2NetworkMode;
  bindIp: string;
  advertisedIp?: string;
  listenerId: string;
  sipPort?: number;
  soapPort?: number;
  gbVersion: DS2GbVersion;
  onvifProfiles: DS2OnvifProfile[];
  startNow: boolean;
}

export interface DS2NetworkOverride {
  mode: DS2NetworkMode;
  bindIp?: string;
  advertisedIp?: string;
  listenerId?: string;
  sipPort?: number;
  soapPort?: number;
}

export interface DS2UpperOverride {
  peerId: string;
  version: DS2GbVersion;
  transport?: 'TCP' | 'UDP';
}

export interface DS2DeviceOverridesPayload {
  name?: string;
  kind?: DS2DeviceKind;
  protocols?: Array<'GB28181' | 'ONVIF'>;
  profiles?: DS2OnvifProfile[];
  uppers?: DS2UpperOverride[];
  network?: DS2NetworkOverride;
}

export interface DS2CreateDevicePayload {
  templateId: string;
  templateRevision?: number;
  overrides?: DS2DeviceOverridesPayload;
  channelCount?: number;
  startNow: boolean;
}

export type BuildCreateDeviceResult =
  | {
      ok: true;
      body: DS2CreateDevicePayload;
      /** Mirrors DeviceService.requiresPreviewForCreate: true requires PREVIEW + X-DS-Plan before EXECUTE. */
      needsPlan: boolean;
    }
  | {
      ok: false;
      message: string;
      fieldErrors: Record<string, string>;
    };

export interface TemplateDefaultsView {
  kind: DS2DeviceKind;
  channelCount: number;
  protocols: Array<'GB28181' | 'ONVIF'>;
  profiles: DS2OnvifProfile[];
  capabilities: string[];
}

export function isDeviceTemplate(tpl: DS2Template | null | undefined): tpl is DS2Template {
  return Boolean(tpl && tpl.templateId && tpl.value?.type === 'DEVICE');
}

export function pickDefaultDeviceTemplate(templates: DS2Template[]): DS2Template | undefined {
  return templates.find((t) => t.templateId === 'ptz') || templates[0];
}

export function readTemplateDefaults(tpl?: DS2Template | null): TemplateDefaultsView {
  const val = (tpl?.value || {}) as Record<string, unknown>;
  const defs = (val.defaults && typeof val.defaults === 'object' ? val.defaults : {}) as Record<string, unknown>;
  const kind: DS2DeviceKind = val.kind === 'NVR' ? 'NVR' : 'IPC';
  const rawProtocols = Array.isArray(defs.protocols) ? defs.protocols : ['GB28181', 'ONVIF'];
  const protocols = rawProtocols.filter((p): p is 'GB28181' | 'ONVIF' => p === 'GB28181' || p === 'ONVIF');
  const rawProfiles = Array.isArray(defs.profiles) ? defs.profiles : DEFAULT_ONVIF_PROFILES;
  const profiles = rawProfiles.filter((p): p is DS2OnvifProfile =>
    ONVIF_PROFILE_OPTIONS.includes(p as DS2OnvifProfile),
  );
  const rawChannels = Array.isArray(defs.channels) ? defs.channels : [];
  const firstCh = rawChannels[0] && typeof rawChannels[0] === 'object' ? (rawChannels[0] as Record<string, unknown>) : {};
  const capabilities = Array.isArray(firstCh.capabilities)
    ? firstCh.capabilities.map((c) => String(c))
    : [];
  const channelCount =
    typeof val.channelCount === 'number' && val.channelCount >= 1
      ? Math.floor(val.channelCount)
      : Math.max(1, rawChannels.length || (kind === 'NVR' ? 4 : 1));
  return {
    kind,
    channelCount,
    protocols: protocols.length ? protocols : ['GB28181', 'ONVIF'],
    profiles: profiles.length ? profiles : ['S'],
    capabilities,
  };
}

/** Real DS2Peer stores peerId under status.peerId; keep top-level fallback for transitional callers. */
export function readPeerId(peer: DS2Peer): string {
  const fromStatus = typeof peer.status?.peerId === 'string' ? peer.status.peerId : '';
  return fromStatus || peer.peerId || '';
}

export function readPeerRole(peer: DS2Peer): string {
  return String(peer.saved?.role || peer.status?.role || peer.role || '');
}

export function readPeerSource(peer: DS2Peer): string {
  return String(peer.saved?.source || peer.status?.source || peer.source || '');
}

export function readPeerName(peer: DS2Peer): string {
  return String(peer.saved?.name || peer.status?.name || peer.name || readPeerId(peer));
}

/** External uppers use transport, local listeners use network.transport. Deferred edits are not live. */
export function readPeerTransport(peer: DS2Peer): 'TCP' | 'UDP' {
  const config = peer.active ?? peer.saved;
  const net = config?.network as { transport?: string } | undefined;
  return (net?.transport ?? config?.transport ?? peer.status?.transport) === 'TCP' ? 'TCP' : 'UDP';
}

export function validAdvertisedIp(ip: string): boolean {
  return IPV4_PATTERN.test(ip) && ip !== '0.0.0.0';
}

function isValidPort(port: number): boolean {
  return Number.isInteger(port) && port >= 1 && port <= 65535;
}

/**
 * Builds a strict DS2CreateDevice payload matching docs/contracts/product-v1/openapi.json
 * (additionalProperties=false at every level, overrides minProperties=1).
 */
export function buildCreateDeviceRequest(
  form: DeviceCreateFormState,
  tpl: DS2Template | undefined,
  peers: DS2Peer[] = [],
): BuildCreateDeviceResult {
  const fieldErrors: Record<string, string> = {};

  if (!tpl || !isDeviceTemplate(tpl)) {
    return {
      ok: false,
      message: '未选择有效的设备模板，请刷新模板列表后重试',
      fieldErrors: { '/templateId': '请选择有效的 DEVICE 类型模板' },
    };
  }

  const protocols: Array<'GB28181' | 'ONVIF'> = [];
  if (form.enableGb) protocols.push('GB28181');
  if (form.enableOnvif) protocols.push('ONVIF');
  if (protocols.length === 0) {
    fieldErrors['/overrides/protocols'] = '请至少启用 GB28181 或 ONVIF 之一';
  }

  const uniqueProfiles = Array.from(new Set(form.onvifProfiles)).filter((p): p is DS2OnvifProfile =>
    ONVIF_PROFILE_OPTIONS.includes(p),
  );
  if (form.enableOnvif && uniqueProfiles.length === 0) {
    fieldErrors['/overrides/profiles'] = '启用 ONVIF 时请至少选择一个 Profile';
  }

  const bindIp = form.bindIp.trim();
  const listenerId = form.listenerId.trim();
  const advertisedIp = form.advertisedIp?.trim();
  if (advertisedIp && !validAdvertisedIp(advertisedIp)) {
    fieldErrors['/overrides/network/advertisedIp'] = '请填写对端可达的 IPv4，不能通告 0.0.0.0';
  }
  if (form.networkMode === 'DEDICATED_IP' && !bindIp) {
    fieldErrors['/overrides/network/bindIp'] = '独立 IP 模式必须填写本机绑定地址';
  } else if (bindIp && !IPV4_PATTERN.test(bindIp)) {
    fieldErrors['/overrides/network/bindIp'] = '绑定地址必须是合法 IPv4';
  }
  if (form.networkMode === 'SHARED_LISTENER' && !listenerId) {
    fieldErrors['/overrides/network/listenerId'] = '共享监听模式必须填写 listenerId';
  } else if (listenerId && !VALID_ID_PATTERN.test(listenerId)) {
    fieldErrors['/overrides/network/listenerId'] = 'listenerId 格式无效';
  }
  if (form.sipPort !== undefined && !isValidPort(form.sipPort)) {
    fieldErrors['/overrides/network/sipPort'] = 'SIP 端口必须是 1-65535 的整数';
  }
  if (form.soapPort !== undefined && !isValidPort(form.soapPort)) {
    fieldErrors['/overrides/network/soapPort'] = 'ONVIF SOAP 端口必须是 1-65535 的整数';
  }

  const kind: DS2DeviceKind = form.kind === 'NVR' ? 'NVR' : 'IPC';
  if (kind === 'NVR' && (!Number.isInteger(form.channelCount) || form.channelCount < 1)) {
    fieldErrors['/channelCount'] = 'NVR 通道数必须是大于等于 1 的整数';
  }

  const trimmedName = form.name.trim();
  if (trimmedName.length > 96) {
    fieldErrors['/overrides/name'] = '设备名称长度不能超过 96 个字符';
  }

  if (Object.keys(fieldErrors).length > 0) {
    return { ok: false, message: Object.values(fieldErrors)[0], fieldErrors };
  }

  const defaults = readTemplateDefaults(tpl);
  const overrides: DS2DeviceOverridesPayload = {};
  if (trimmedName) overrides.name = trimmedName;
  if (kind !== defaults.kind) overrides.kind = kind;

  const rawTplProtocols = (tpl.value?.defaults as Record<string, unknown> | undefined)?.protocols;
  const tplProtocols = Array.isArray(rawTplProtocols) ? rawTplProtocols : [];
  const sameProtocols =
    protocols.length === tplProtocols.length && protocols.every((p, idx) => p === tplProtocols[idx]);
  if (!sameProtocols) overrides.protocols = protocols;

  if (form.enableOnvif) {
    const rawTplProfiles = (tpl.value?.defaults as Record<string, unknown> | undefined)?.profiles;
    const tplProfiles = Array.isArray(rawTplProfiles) ? rawTplProfiles : [];
    const sameProfiles =
      uniqueProfiles.length === tplProfiles.length &&
      uniqueProfiles.every((p, idx) => p === tplProfiles[idx]);
    if (!sameProfiles) overrides.profiles = uniqueProfiles;
  }

  // Omit empty uppers so untouched default creation stays on the fast path without requiring PREVIEW.
  const uniquePeerIds = Array.from(new Set(form.peerIds.map((id) => id.trim()).filter(Boolean)));
  if (form.enableGb && uniquePeerIds.length > 0) {
    overrides.uppers = uniquePeerIds.map((peerId) => {
      const peer = peers.find(p => readPeerId(p) === peerId);
      return { peerId, version: form.gbVersion, ...(peer && readPeerTransport(peer) === 'TCP' && { transport: 'TCP' as const }) };
    });
  }

  const networkChanged =
    form.networkMode !== 'SHARED_IP' ||
    Boolean(bindIp) ||
    Boolean(advertisedIp) ||
    Boolean(listenerId) ||
    form.sipPort !== undefined ||
    form.soapPort !== undefined;
  if (networkChanged) {
    const net: DS2NetworkOverride = { mode: form.networkMode };
    if (bindIp) net.bindIp = bindIp;
    if (advertisedIp) net.advertisedIp = advertisedIp;
    if (form.networkMode === 'SHARED_LISTENER' && listenerId) net.listenerId = listenerId;
    if (form.sipPort !== undefined) net.sipPort = form.sipPort;
    if (form.soapPort !== undefined) net.soapPort = form.soapPort;
    overrides.network = net;
  }

  const body: DS2CreateDevicePayload = {
    templateId: tpl.templateId,
    startNow: form.startNow,
  };
  if (typeof tpl.revision === 'number' && tpl.revision >= 1) {
    body.templateRevision = tpl.revision;
  }
  if (kind === 'NVR') {
    body.channelCount = form.channelCount;
  }
  if (Object.keys(overrides).length > 0) {
    body.overrides = overrides;
  }

  const needsPlan = !tpl.builtIn || Boolean(overrides.network || overrides.uppers);
  return { ok: true, body, needsPlan };
}
