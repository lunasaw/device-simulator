import type { DS2Device, DS2Peer } from '@/api/types';
import {
  ONVIF_PROFILE_OPTIONS,
  readPeerId,
  readPeerTransport,
  validAdvertisedIp,
  type DS2GbVersion,
  type DS2NetworkMode,
  type DS2NetworkOverride,
  type DS2OnvifProfile,
} from './deviceCreateContract';

export type TrackMode = 'FIXED' | 'MANUAL' | 'RANDOM' | 'ROUTE';
export type TrackRepeat = 'ONCE' | 'LOOP' | 'PING_PONG';
export type MediaMode = 'ON_DEMAND' | 'CONTINUOUS' | 'SIGNAL_ONLY';
export type ArchiveHealth = 'HEALTHY' | 'FULL' | 'ERROR';

export interface TrackPoint {
  longitude: number;
  latitude: number;
  altitudeM?: number;
  dwellSeconds?: number;
}

export interface DeviceConfigDraft {
  name: string;
  enableGb: boolean;
  enableOnvif: boolean;
  peerIds: string[];
  gbVersion: DS2GbVersion;
  onvifProfiles: DS2OnvifProfile[];
  networkMode: DS2NetworkMode;
  bindIp: string;
  advertisedIp: string;
  listenerId: string;
  sipPort?: number;
  soapPort?: number;
  mediaMode: MediaMode;
  archiveEnabled: boolean;
  archiveHealth: ArchiveHealth;
  clockTimeZone: string;
  clockOffsetMs: number;
  trackMode: TrackMode;
  trackRepeat: TrackRepeat;
  trackSpeedMps: number;
  trackRadiusM: number;
  trackPoints: TrackPoint[];
  autoStart: boolean;
}

export interface DS2ConfigureDevicePayload {
  patch: Record<string, unknown>;
  apply: 'NOW' | 'LATER';
}

export type BuildConfigureDeviceResult =
  | { ok: true; body: DS2ConfigureDevicePayload }
  | { ok: false; message: string; fieldErrors: Record<string, string> };

const VALID_ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9_.:-]*$/;
const IPV4_PATTERN = /^(?:25[0-5]|2[0-4]\d|1?\d?\d)(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){3}$/;

export function resolveDeviceId(dev: DS2Device | null | undefined): string {
  return String(dev?.status?.deviceId || dev?.deviceId || '');
}

function readPoints(raw: unknown): TrackPoint[] {
  if (!Array.isArray(raw) || raw.length === 0) {
    return [
      { longitude: 120.1551, latitude: 30.2741, altitudeM: 15, dwellSeconds: 2 },
      { longitude: 120.1651, latitude: 30.2841, altitudeM: 15, dwellSeconds: 2 },
    ];
  }
  return raw
    .filter((p): p is Record<string, unknown> => Boolean(p && typeof p === 'object'))
    .map((p) => {
      const pt: TrackPoint = {
        longitude: Number(p.longitude ?? 120.1551),
        latitude: Number(p.latitude ?? 30.2741),
      };
      if (typeof p.altitudeM === 'number' && Number.isFinite(p.altitudeM)) pt.altitudeM = p.altitudeM;
      if (typeof p.dwellSeconds === 'number' && Number.isInteger(p.dwellSeconds) && p.dwellSeconds >= 0) {
        pt.dwellSeconds = p.dwellSeconds;
      }
      return pt;
    });
}

export function loadDeviceConfigDraft(dev: DS2Device): DeviceConfigDraft {
  const s = dev.saved;
  const uppers = Array.isArray(s.uppers) ? s.uppers : [];
  const firstVer = uppers.find((u) => typeof u.version === 'string')?.version;
  const net = (s.network || {}) as Record<string, unknown>;
  const profilesRaw = Array.isArray(s.profiles) ? s.profiles : ['S'];
  const profiles = profilesRaw.filter((p): p is DS2OnvifProfile =>
    ONVIF_PROFILE_OPTIONS.includes(p as DS2OnvifProfile),
  );
  const track = (s.track || {}) as Record<string, unknown>;
  const clock = (s.clock || {}) as Record<string, unknown>;
  const archive = (s.archive || {}) as Record<string, unknown>;
  const media = (s.media || {}) as Record<string, unknown>;

  return {
    name: s.name || '',
    enableGb: (s.protocols || []).includes('GB28181'),
    enableOnvif: (s.protocols || []).includes('ONVIF'),
    peerIds: uppers.map((u) => u.peerId).filter(Boolean),
    gbVersion: firstVer === '2011' || firstVer === '2022' ? firstVer : '2016',
    onvifProfiles: profiles.length ? profiles : ['S'],
    networkMode:
      net.mode === 'DEDICATED_IP' || net.mode === 'SHARED_LISTENER' ? net.mode : 'SHARED_IP',
    advertisedIp: typeof net.advertisedIp === 'string' ? net.advertisedIp : '',
    bindIp: typeof net.bindIp === 'string' ? net.bindIp : '',
    listenerId: typeof net.listenerId === 'string' ? net.listenerId : '',
    sipPort: typeof net.sipPort === 'number' ? net.sipPort : undefined,
    soapPort: typeof net.soapPort === 'number' ? net.soapPort : undefined,
    mediaMode:
      media.mode === 'CONTINUOUS' || media.mode === 'SIGNAL_ONLY' ? media.mode : 'ON_DEMAND',
    archiveEnabled: Boolean(archive.enabled ?? true),
    archiveHealth:
      archive.health === 'FULL' || archive.health === 'ERROR' ? archive.health : 'HEALTHY',
    clockTimeZone: typeof clock.timeZone === 'string' && clock.timeZone.trim() ? clock.timeZone : 'UTC',
    clockOffsetMs: typeof clock.offsetMs === 'number' && Number.isFinite(clock.offsetMs) ? Math.trunc(clock.offsetMs) : 0,
    trackMode:
      track.mode === 'FIXED' || track.mode === 'MANUAL' || track.mode === 'RANDOM' || track.mode === 'ROUTE'
        ? track.mode
        : 'ROUTE',
    trackRepeat:
      track.repeat === 'ONCE' || track.repeat === 'PING_PONG' ? track.repeat : 'LOOP',
    trackSpeedMps: typeof track.speedMps === 'number' && track.speedMps > 0 ? track.speedMps : 5,
    trackRadiusM: typeof track.radiusM === 'number' && track.radiusM >= 1 ? Math.trunc(track.radiusM) : 50,
    trackPoints: readPoints(track.points),
    autoStart: Boolean(s.autoStart),
  };
}

export function buildTrackPayload(draft: Pick<DeviceConfigDraft, 'trackMode' | 'trackRepeat' | 'trackSpeedMps' | 'trackRadiusM' | 'trackPoints'>): Record<string, unknown> {
  const first = draft.trackPoints[0] || { longitude: 120.1551, latitude: 30.2741 };
  const cleanPoint = (p: TrackPoint, withRouteMeta: boolean): TrackPoint => {
    const out: TrackPoint = { longitude: Number(p.longitude), latitude: Number(p.latitude) };
    if (typeof p.altitudeM === 'number' && Number.isFinite(p.altitudeM)) out.altitudeM = p.altitudeM;
    if (withRouteMeta && typeof p.dwellSeconds === 'number' && Number.isInteger(p.dwellSeconds) && p.dwellSeconds >= 0) {
      out.dwellSeconds = p.dwellSeconds;
    }
    return out;
  };
  if (draft.trackMode === 'FIXED' || draft.trackMode === 'MANUAL') {
    return { mode: draft.trackMode, points: [cleanPoint(first, false)] };
  }
  if (draft.trackMode === 'RANDOM') {
    return {
      mode: 'RANDOM',
      points: [cleanPoint(first, false)],
      speedMps: draft.trackSpeedMps,
      radiusM: Math.max(1, Math.trunc(draft.trackRadiusM)),
    };
  }
  const second = draft.trackPoints[1] || { longitude: first.longitude + 0.01, latitude: first.latitude + 0.01 };
  const pts = draft.trackPoints.length >= 2 ? draft.trackPoints : [first, second];
  return {
    mode: 'ROUTE',
    points: pts.map((p) => cleanPoint(p, true)),
    speedMps: draft.trackSpeedMps,
    repeat: draft.trackRepeat,
  };
}

export function deviceSupportsTrack(dev: DS2Device | null | undefined): boolean {
  if (!dev) return false;
  if (dev.saved.track) return true;
  if (dev.saved.kind === 'MOBILE') return true;
  return (dev.status.channels || []).some((ch) => (ch.capabilities || []).includes('POSITION'));
}

function sameJson(a: unknown, b: unknown): boolean {
  return JSON.stringify(a) === JSON.stringify(b);
}

/**
 * Strictly builds DS2ConfigureDeviceInput ({ patch: DS2DevicePatch, apply: 'NOW' | 'LATER' }).
 * Emits only valid DS2DevicePatch keys (additionalProperties=false, minProperties=1) and avoids
 * legacy keys (config, onvifPort, retentionHours, offsetSeconds, profiles object).
 */
export function buildConfigureDeviceRequest(
  draft: DeviceConfigDraft,
  device: DS2Device,
  apply: 'NOW' | 'LATER',
  includeTrackOverride = false,
  peers: DS2Peer[] = [],
): BuildConfigureDeviceResult {
  const fieldErrors: Record<string, string> = {};
  const trimmedName = draft.name.trim();
  if (!trimmedName) fieldErrors['/patch/name'] = '设备名称不能为空';
  else if (trimmedName.length > 96) fieldErrors['/patch/name'] = '设备名称长度不能超过 96';

  const protocols: Array<'GB28181' | 'ONVIF'> = [];
  if (draft.enableGb) protocols.push('GB28181');
  if (draft.enableOnvif) protocols.push('ONVIF');
  if (protocols.length === 0) fieldErrors['/patch/protocols'] = '请至少启用 GB28181 或 ONVIF 之一';

  const uniqueProfiles = Array.from(new Set(draft.onvifProfiles)).filter((p): p is DS2OnvifProfile =>
    ONVIF_PROFILE_OPTIONS.includes(p),
  );
  if (draft.enableOnvif && uniqueProfiles.length === 0) {
    fieldErrors['/patch/profiles'] = '启用 ONVIF 时请至少选择一个 Profile';
  }

  const bindIp = draft.bindIp.trim();
  const listenerId = draft.listenerId.trim();
  const advertisedIp = draft.advertisedIp.trim();
  if (advertisedIp && !validAdvertisedIp(advertisedIp)) {
    fieldErrors['/patch/network/advertisedIp'] = '请填写对端可达的 IPv4，不能通告 0.0.0.0';
  }
  if (draft.networkMode === 'DEDICATED_IP' && !bindIp) {
    fieldErrors['/patch/network/bindIp'] = '独立 IP 模式必须填写本机绑定地址';
  } else if (bindIp && !IPV4_PATTERN.test(bindIp)) {
    fieldErrors['/patch/network/bindIp'] = '绑定地址必须是合法 IPv4';
  }
  if (draft.networkMode === 'SHARED_LISTENER' && !listenerId) {
    fieldErrors['/patch/network/listenerId'] = '共享监听模式必须填写 listenerId';
  } else if (listenerId && !VALID_ID_PATTERN.test(listenerId)) {
    fieldErrors['/patch/network/listenerId'] = 'listenerId 格式无效';
  }
  if (draft.sipPort !== undefined && (!Number.isInteger(draft.sipPort) || draft.sipPort < 1 || draft.sipPort > 65535)) {
    fieldErrors['/patch/network/sipPort'] = 'SIP 端口必须是 1-65535 的整数';
  }
  if (draft.soapPort !== undefined && (!Number.isInteger(draft.soapPort) || draft.soapPort < 1 || draft.soapPort > 65535)) {
    fieldErrors['/patch/network/soapPort'] = 'ONVIF SOAP 端口必须是 1-65535 的整数';
  }
  if (!draft.clockTimeZone.trim()) {
    fieldErrors['/patch/clock/timeZone'] = '时区不能为空';
  }

  if (Object.keys(fieldErrors).length > 0) {
    return { ok: false, message: Object.values(fieldErrors)[0], fieldErrors };
  }

  const s = device.saved;
  const patch: Record<string, unknown> = {};
  if (trimmedName !== s.name) patch.name = trimmedName;
  if (!sameJson(protocols, s.protocols || [])) patch.protocols = protocols;

  const uniquePeerIds = Array.from(new Set(draft.peerIds.map((x) => x.trim()).filter(Boolean)));
  const prevUppers = s.uppers || [];
  const versionChanged = draft.gbVersion !== loadDeviceConfigDraft(device).gbVersion;
  const nextIds = draft.enableGb ? uniquePeerIds : [];
  const transports = new Map(peers.map(peer => [readPeerId(peer), readPeerTransport(peer)]));
  const networkTransport = s.network?.transport;
  const transportChanged = prevUppers.some(u => transports.has(u.peerId)
    && transports.get(u.peerId) !== (u.transport ?? networkTransport ?? 'UDP'));
  if (!sameJson(nextIds, prevUppers.map(u => u.peerId)) || (versionChanged && nextIds.length) || transportChanged) {
    // Upper is a full array replacement. Never derive grants from status.sharedChannels.
    patch.uppers = nextIds.map(peerId => {
      const upper = prevUppers.find(u => u.peerId === peerId);
      const desired = transports.get(peerId);
      const transport = desired && desired !== (upper?.transport ?? networkTransport ?? 'UDP') ? desired : upper?.transport;
      if (!upper) return { peerId, version: draft.gbVersion, ...(transport ? { transport } : {}) };
      const { gbId, grants, credentialRef, version, expiresSeconds, heartbeatSeconds, reconnect, realm } = upper;
      return {
        peerId, gbId, credentialRef, version: versionChanged ? draft.gbVersion : version,
        expiresSeconds, heartbeatSeconds, reconnect, transport, realm,
        grants: grants?.map(({ channelId, gbId }) => ({ channelId, gbId })),
      };
    });
  }

  const prevProfiles = Array.isArray(s.profiles) ? s.profiles : [];
  if (draft.enableOnvif && !sameJson(uniqueProfiles, prevProfiles)) {
    patch.profiles = uniqueProfiles;
  }

  const net: DS2NetworkOverride = { mode: draft.networkMode };
  if (bindIp) net.bindIp = bindIp;
  if (advertisedIp) net.advertisedIp = advertisedIp;
  if (draft.networkMode === 'SHARED_LISTENER' && listenerId) net.listenerId = listenerId;
  if (draft.sipPort !== undefined) net.sipPort = draft.sipPort;
  if (draft.soapPort !== undefined) net.soapPort = draft.soapPort;
  const prevNet = (s.network || {}) as Record<string, unknown>;
  const prevNetComparable: DS2NetworkOverride = {
    mode: (prevNet.mode === 'DEDICATED_IP' || prevNet.mode === 'SHARED_LISTENER' ? prevNet.mode : 'SHARED_IP'),
    ...(typeof prevNet.bindIp === 'string' && prevNet.bindIp ? { bindIp: prevNet.bindIp } : {}),
    ...(typeof prevNet.advertisedIp === 'string' && prevNet.advertisedIp ? { advertisedIp: prevNet.advertisedIp } : {}),
    ...(prevNet.mode === 'SHARED_LISTENER' && typeof prevNet.listenerId === 'string' && prevNet.listenerId
      ? { listenerId: prevNet.listenerId }
      : {}),
    ...(typeof prevNet.sipPort === 'number' ? { sipPort: prevNet.sipPort } : {}),
    ...(typeof prevNet.soapPort === 'number' ? { soapPort: prevNet.soapPort } : {}),
  };
  const selectedTransports = new Set(nextIds.map(id => transports.get(id) ?? networkTransport));
  const transport = networkTransport && selectedTransports.size === 1
    ? selectedTransports.values().next().value : networkTransport;
  if (!sameJson(net, prevNetComparable) || transport !== networkTransport) {
    const { rtspPort, discoveryPort } = prevNet;
    patch.network = { ...net, rtspPort, discoveryPort, transport };
  }

  const prevMedia = (s.media || {}) as Record<string, unknown>;
  if (draft.mediaMode !== (prevMedia.mode || 'ON_DEMAND')) {
    patch.media = { mode: draft.mediaMode };
  }

  const prevArchive = (s.archive || {}) as Record<string, unknown>;
  const archivePatch: Record<string, unknown> = {};
  if (draft.archiveEnabled !== Boolean(prevArchive.enabled ?? true)) archivePatch.enabled = draft.archiveEnabled;
  if (draft.archiveHealth !== (prevArchive.health || 'HEALTHY')) archivePatch.health = draft.archiveHealth;
  if (Object.keys(archivePatch).length > 0) patch.archive = archivePatch;

  const prevClock = (s.clock || {}) as Record<string, unknown>;
  const clockPatch: Record<string, unknown> = {};
  const nextTz = draft.clockTimeZone.trim();
  const nextOffsetMs = Math.trunc(draft.clockOffsetMs || 0);
  if (nextTz !== String(prevClock.timeZone || 'UTC')) clockPatch.timeZone = nextTz;
  if (nextOffsetMs !== Number(prevClock.offsetMs || 0)) clockPatch.offsetMs = nextOffsetMs;
  if (Object.keys(clockPatch).length > 0) patch.clock = clockPatch;

  if (draft.autoStart !== Boolean(s.autoStart)) {
    patch.autoStart = draft.autoStart;
  }

  const origDraft = loadDeviceConfigDraft(device);
  const trackChanged =
    draft.trackMode !== origDraft.trackMode ||
    draft.trackRepeat !== origDraft.trackRepeat ||
    draft.trackSpeedMps !== origDraft.trackSpeedMps ||
    draft.trackRadiusM !== origDraft.trackRadiusM ||
    !sameJson(draft.trackPoints, origDraft.trackPoints);
  if (includeTrackOverride || (deviceSupportsTrack(device) && trackChanged)) {
    patch.track = buildTrackPayload(draft);
  }

  if (Object.keys(patch).length === 0) {
    return { ok: false, message: '配置未发生变化，无需保存', fieldErrors: {} };
  }

  return { ok: true, body: { patch, apply } };
}
