import { DS2ApiError } from '@/api/client';
import type { DS2Operation, DS2Template } from '@/api/types';

export type DS2TemplateKind = 'DEVICE' | 'TRACK' | 'FAULT';
export type DeviceTemplatePresetKey = 'IPC_FIXED' | 'IPC_PTZ' | 'IPC_MOBILE' | 'NVR_4' | 'NVR_8' | 'NVR_16';

export interface DeviceTemplatePreset {
  key: DeviceTemplatePresetKey;
  label: string;
  kind: 'IPC' | 'NVR';
  channelCount: number;
  ptz: boolean;
  mobile: boolean;
}

export const DEVICE_TEMPLATE_PRESETS: ReadonlyArray<DeviceTemplatePreset> = [
  { key: 'IPC_FIXED', label: '固定枪机（IPC）', kind: 'IPC', channelCount: 1, ptz: false, mobile: false },
  { key: 'IPC_PTZ', label: '云台球机（IPC+PTZ）', kind: 'IPC', channelCount: 1, ptz: true, mobile: false },
  { key: 'IPC_MOBILE', label: '移动设备（IPC+轨迹）', kind: 'IPC', channelCount: 1, ptz: true, mobile: true },
  { key: 'NVR_4', label: '4 路 NVR', kind: 'NVR', channelCount: 4, ptz: true, mobile: false },
  { key: 'NVR_8', label: '8 路 NVR', kind: 'NVR', channelCount: 8, ptz: true, mobile: false },
  { key: 'NVR_16', label: '16 路 NVR', kind: 'NVR', channelCount: 16, ptz: true, mobile: false },
];

export interface DS2CreateTemplatePayload {
  name: string;
  value: Record<string, unknown>;
}

export type FaultRuleType = 'POWER_LOSS' | 'NETWORK_LOSS' | 'HEARTBEAT_PAUSE' | 'STREAM_LOSS' | 'AUTH_REJECT' | 'STORAGE_ERROR';
export type PersistentFaultScopeType = 'DEVICE' | 'CHANNEL' | 'PROTOCOL' | 'BINDING';

export const FAULT_TYPE_OPTIONS: ReadonlyArray<{ value: FaultRuleType; label: string }> = [
  { value: 'HEARTBEAT_PAUSE', label: '心跳暂停' },
  { value: 'NETWORK_LOSS', label: '设备断网' },
  { value: 'POWER_LOSS', label: '设备断电' },
  { value: 'STREAM_LOSS', label: '通道断流' },
  { value: 'AUTH_REJECT', label: '鉴权拒绝' },
  { value: 'STORAGE_ERROR', label: '存储异常' },
];

export interface DS2FaultScopePayload {
  scope: PersistentFaultScopeType;
  channelId?: string;
  protocol?: 'GB28181' | 'ONVIF';
  bindingId?: string;
}

export interface DS2ApplyTemplatePayload {
  templateId: string;
  templateRevision: number;
  apply: 'NOW' | 'LATER';
  faultScope?: DS2FaultScopePayload;
}

export interface EditTemplateDraft {
  name: string;
  kind: DS2TemplateKind;
  devicePreset: DeviceTemplatePresetKey;
  mediaMode: 'ON_DEMAND' | 'CONTINUOUS' | 'SIGNAL_ONLY';
  clockOffsetMs: number;
  trackMode: 'FIXED' | 'MANUAL' | 'RANDOM' | 'ROUTE';
  trackSpeedMps: number;
  trackRepeat: 'ONCE' | 'LOOP' | 'PING_PONG';
  faultType: FaultRuleType;
  faultDurationSeconds: number;
}

export type BuildCreateTemplateResult =
  | { ok: true; body: DS2CreateTemplatePayload }
  | { ok: false; message: string };

/**
 * Default media/archive/clock match TemplateService.addBuiltInDevice and openapi.json.
 * Keeping these populated also avoids ClassCastException in DeviceService.buildNewDeviceConfig
 * when a device is later created from a custom DEVICE template.
 */
function buildDefaultDeviceDefaults(name: string, preset: DeviceTemplatePreset): Record<string, unknown> {
  const capabilities = [
    'AUDIO',
    'EVENTS',
    'REPLAY',
    ...(preset.ptz ? ['PTZ', 'PRESET', 'CRUISE', 'SCAN'] : []),
    ...(preset.mobile ? ['POSITION'] : []),
  ];
  const channels = Array.from({ length: preset.channelCount }, (_, idx) => ({
    channelId: `C${idx + 1}`,
    name: preset.channelCount === 1 ? '主通道' : `通道 ${idx + 1}`,
    enabled: true,
    source: { type: 'BUILTIN' },
    capabilities,
  }));
  const defaults: Record<string, unknown> = {
    name,
    autoStart: false,
    protocols: ['GB28181', 'ONVIF'],
    profiles: ['S'],
    channels,
    media: {
      mode: 'ON_DEMAND',
      audio: 'BUILTIN',
      main: { codec: 'H264', width: 1280, height: 720, fps: 25, bitrateKbps: 1500 },
      sub: { codec: 'H264', width: 640, height: 360, fps: 25, bitrateKbps: 512 },
    },
    archive: {
      enabled: true,
      capacityBytes: 1073741824,
      health: 'HEALTHY',
      windows: [{ start: '2026-12-23T08:00:00Z', end: '2026-12-23T12:00:00Z' }],
      gaps: [],
    },
    clock: { offsetMs: 0, timeZone: 'UTC' },
    alarmRules: [],
  };
  if (preset.mobile) {
    defaults.track = {
      mode: 'FIXED',
      points: [{ longitude: 120.1551, latitude: 30.2741 }],
    };
  }
  return defaults;
}

/**
 * Strictly builds DS2CreateTemplateInput ({ name, value }, additionalProperties=false).
 */
export function buildCreateTemplateRequest(input: {
  name: string;
  kind: DS2TemplateKind;
  devicePreset?: DeviceTemplatePresetKey;
}): BuildCreateTemplateResult {
  const name = input.name.trim();
  if (!name) return { ok: false, message: '请输入模板名称' };
  if (name.length > 96) return { ok: false, message: '模板名称长度不能超过 96 个字符' };

  if (input.kind === 'DEVICE') {
    const preset =
      DEVICE_TEMPLATE_PRESETS.find((p) => p.key === input.devicePreset) || DEVICE_TEMPLATE_PRESETS[0];
    return {
      ok: true,
      body: {
        name,
        value: {
          type: 'DEVICE',
          kind: preset.kind,
          channelCount: preset.channelCount,
          defaults: buildDefaultDeviceDefaults(name, preset),
        },
      },
    };
  }

  if (input.kind === 'TRACK') {
    return {
      ok: true,
      body: {
        name,
        value: {
          type: 'TRACK',
          track: {
            mode: 'ROUTE',
            speedMps: 5,
            repeat: 'LOOP',
            points: [
              { longitude: 120.1551, latitude: 30.2741, altitudeM: 15, dwellSeconds: 2 },
              { longitude: 120.1651, latitude: 30.2841, altitudeM: 15, dwellSeconds: 2 },
            ],
          },
        },
      },
    };
  }

  return {
    ok: true,
    body: {
      name,
      value: {
        type: 'FAULT',
        fault: {
          type: 'HEARTBEAT_PAUSE',
          durationSeconds: 60,
          schedule: { trigger: 'MANUAL' },
        },
      },
    },
  };
}

export function inferDevicePresetKey(tpl: DS2Template): DeviceTemplatePresetKey {
  const val = (tpl.value || {}) as Record<string, unknown>;
  const kind = val.kind === 'NVR' ? 'NVR' : 'IPC';
  const chCount = typeof val.channelCount === 'number' ? val.channelCount : 1;
  if (kind === 'NVR') {
    if (chCount >= 16) return 'NVR_16';
    if (chCount >= 8) return 'NVR_8';
    return 'NVR_4';
  }
  const defs = (val.defaults || {}) as Record<string, unknown>;
  const chs = Array.isArray(defs.channels) ? defs.channels : [];
  const caps = Array.isArray((chs[0] as Record<string, unknown> | undefined)?.capabilities)
    ? ((chs[0] as Record<string, unknown>).capabilities as string[])
    : [];
  if (caps.includes('POSITION') || defs.track) return 'IPC_MOBILE';
  if (caps.includes('PTZ')) return 'IPC_PTZ';
  return 'IPC_FIXED';
}

export function extractEditTemplateDraft(tpl: DS2Template): EditTemplateDraft {
  const val = (tpl.value || {}) as Record<string, unknown>;
  const kind: DS2TemplateKind = val.type === 'TRACK' || val.type === 'FAULT' ? val.type : 'DEVICE';
  const defs = (val.defaults || {}) as Record<string, unknown>;
  const media = (defs.media || {}) as Record<string, unknown>;
  const clock = (defs.clock || {}) as Record<string, unknown>;
  const track = (val.track || {}) as Record<string, unknown>;
  const fault = (val.fault || {}) as Record<string, unknown>;
  return {
    name: tpl.name || '',
    kind,
    devicePreset: inferDevicePresetKey(tpl),
    mediaMode:
      media.mode === 'CONTINUOUS' || media.mode === 'SIGNAL_ONLY' ? media.mode : 'ON_DEMAND',
    clockOffsetMs: typeof clock.offsetMs === 'number' ? Math.trunc(clock.offsetMs) : 0,
    trackMode:
      track.mode === 'FIXED' || track.mode === 'MANUAL' || track.mode === 'RANDOM' || track.mode === 'ROUTE'
        ? track.mode
        : 'ROUTE',
    trackSpeedMps: typeof track.speedMps === 'number' && track.speedMps > 0 ? track.speedMps : 5,
    trackRepeat:
      track.repeat === 'ONCE' || track.repeat === 'PING_PONG' ? track.repeat : 'LOOP',
    faultType: FAULT_TYPE_OPTIONS.some((o) => o.value === fault.type)
      ? (fault.type as FaultRuleType)
      : 'HEARTBEAT_PAUSE',
    faultDurationSeconds:
      typeof fault.durationSeconds === 'number' && fault.durationSeconds >= 1
        ? Math.trunc(fault.durationSeconds)
        : 60,
  };
}

/**
 * Strictly builds DS2EditTemplateInput ({ name, value }, additionalProperties=false),
 * preserving existing non-edited defaults where applicable.
 */
export function buildEditTemplateRequest(
  draft: EditTemplateDraft,
  original: DS2Template,
): BuildCreateTemplateResult {
  const base = buildCreateTemplateRequest({
    name: draft.name,
    kind: draft.kind,
    devicePreset: draft.devicePreset,
  });
  if (!base.ok) return base;

  if (draft.kind === 'DEVICE') {
    const val = base.body.value;
    const defs = (val.defaults || {}) as Record<string, unknown>;
    const media = (defs.media || {}) as Record<string, unknown>;
    const clock = (defs.clock || {}) as Record<string, unknown>;
    defs.media = { ...media, mode: draft.mediaMode };
    defs.clock = { ...clock, offsetMs: Math.trunc(draft.clockOffsetMs || 0) };
    val.defaults = defs;
  } else if (draft.kind === 'TRACK') {
    const origTrack = ((original.value || {}).track || {}) as Record<string, unknown>;
    const origPoints = Array.isArray(origTrack.points) && origTrack.points.length
      ? origTrack.points
      : [
          { longitude: 120.1551, latitude: 30.2741, altitudeM: 15, dwellSeconds: 2 },
          { longitude: 120.1651, latitude: 30.2841, altitudeM: 15, dwellSeconds: 2 },
        ];
    const p0 = origPoints[0] as Record<string, unknown>;
    if (draft.trackMode === 'FIXED' || draft.trackMode === 'MANUAL') {
      base.body.value.track = { mode: draft.trackMode, points: [{ longitude: p0.longitude, latitude: p0.latitude }] };
    } else if (draft.trackMode === 'RANDOM') {
      base.body.value.track = {
        mode: 'RANDOM',
        points: [{ longitude: p0.longitude, latitude: p0.latitude }],
        speedMps: Math.max(0.1, draft.trackSpeedMps),
        radiusM: typeof origTrack.radiusM === 'number' && origTrack.radiusM >= 1 ? Math.trunc(origTrack.radiusM) : 50,
      };
    } else {
      const pts = origPoints.length >= 2
        ? origPoints
        : [p0, { longitude: Number(p0.longitude || 120.1551) + 0.01, latitude: Number(p0.latitude || 30.2741) + 0.01 }];
      base.body.value.track = {
        mode: 'ROUTE',
        points: pts,
        speedMps: Math.max(0.1, draft.trackSpeedMps),
        repeat: draft.trackRepeat,
      };
    }
  } else {
    const origFault = ((original.value || {}).fault || {}) as Record<string, unknown>;
    const schedule = origFault.schedule && typeof origFault.schedule === 'object'
      ? origFault.schedule
      : { trigger: 'MANUAL' };
    base.body.value.fault = {
      type: draft.faultType,
      durationSeconds: Math.max(1, Math.trunc(draft.faultDurationSeconds || 60)),
      schedule,
    };
  }
  return base;
}

export function buildApplyTemplateRequest(
  tpl: DS2Template,
  apply: 'NOW' | 'LATER' = 'NOW',
  faultScope?: DS2FaultScopePayload,
): DS2ApplyTemplatePayload {
  const payload: DS2ApplyTemplatePayload = {
    templateId: tpl.templateId,
    templateRevision: tpl.revision,
    apply,
  };
  if (tpl.value?.type === 'FAULT' && faultScope) {
    const clean: DS2FaultScopePayload = { scope: faultScope.scope };
    if (faultScope.scope === 'CHANNEL' && faultScope.channelId) clean.channelId = faultScope.channelId;
    if (faultScope.scope === 'PROTOCOL' && faultScope.protocol) clean.protocol = faultScope.protocol;
    if (faultScope.scope === 'BINDING' && faultScope.bindingId) clean.bindingId = faultScope.bindingId;
    payload.faultScope = clean;
  }
  return payload;
}

export function requireTemplateSucceeded(op: DS2Operation, actionLabel: string): DS2Operation {
  if (op.state === 'SUCCEEDED') return op;
  const detail = [op.issue?.message, op.issue?.hint].filter(Boolean).join('；');
  throw new Error(`${actionLabel}未成功（${op.state}）${detail ? `：${detail}` : ''}`);
}

export function describeTemplateError(err: unknown, fallback = '模板操作失败'): string {
  if (err instanceof DS2ApiError) {
    const first = err.issues?.find((i) => i.message)?.message;
    const base = err.message || `HTTP ${err.status}`;
    return first && first !== base ? `${base}：${first}` : base;
  }
  return err instanceof Error && err.message ? err.message : fallback;
}
