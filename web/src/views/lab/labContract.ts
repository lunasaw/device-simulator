/**
 * Protocol Lab ↔ DS2 contract adapters.
 *
 * Everything the lab sends is shaped here against the frozen OpenAPI (docs/contracts/product-v1/openapi.json),
 * and everything it reads from devices, peers, sessions and timeline evidence is normalised here.
 * Reads prefer the contract fields (status.deviceId, status.peerId, power=ON, stages[].phase ...);
 * the legacy fallbacks only exist for the offline mock fixtures used by other pages.
 */
import type { DS2Device, DS2Lab, DS2Peer, DS2Session } from '@/api/types';

export type LabProtocol = 'GB28181' | 'ONVIF';

export interface LabTargetRef {
  kind: 'DEVICE' | 'PEER';
  id: string;
  sceneId: string;
  [k: string]: unknown;
}

export interface LabPair {
  protocol: LabProtocol;
  initiator: LabTargetRef;
  responder: LabTargetRef;
  channelId?: string;
  [k: string]: unknown;
}

type Loose = Record<string, unknown>;

function str(v: unknown): string {
  return typeof v === 'string' ? v : v === undefined || v === null ? '' : String(v);
}

// ---------------------------------------------------------------- object accessors

export function deviceIdOf(d: DS2Device | null | undefined): string {
  if (!d) return '';
  return str((d.status as Loose | undefined)?.deviceId) || str(d.deviceId);
}

export function deviceNameOf(d: DS2Device | null | undefined): string {
  if (!d) return '';
  return str(d.active?.name) || str(d.status?.name) || deviceIdOf(d);
}

export function isDeviceOn(d: DS2Device | null | undefined): boolean {
  const power = str((d?.status as Loose | undefined)?.power);
  return power === 'ON' || power === 'RUNNING';
}

export function channelsOf(d: DS2Device | null | undefined): Loose[] {
  const list = (d?.status as Loose | undefined)?.channels;
  return Array.isArray(list) ? (list as Loose[]) : [];
}

export function channelOf(d: DS2Device | null | undefined, channelId?: string): Loose | null {
  if (!channelId) return null;
  const matches = channelsOf(d).filter((c) => c.channelId === channelId);
  return matches.length === 1 ? matches[0] : null;
}

export function channelSupportsPtz(d: DS2Device | null | undefined, channelId?: string): boolean {
  const ch = channelOf(d, channelId);
  if (!ch) return false;
  const caps = Array.isArray(ch.capabilities) ? (ch.capabilities as unknown[]).map(str) : [];
  return caps.includes('PTZ') || Boolean(ch.ptz);
}

/** Pan/tilt/zoom pose for the PTZ panel; contract nests it under channel.ptz.pose. */
export function ptzPoseOf(d: DS2Device | null | undefined, channelId?: string): { pan: number; tilt: number; zoom: number } {
  const ptz = (channelOf(d, channelId)?.ptz || {}) as Loose;
  const pose = (ptz.pose || {}) as Loose;
  const num = (...vals: unknown[]) => {
    for (const v of vals) if (typeof v === 'number' && Number.isFinite(v)) return v;
    return 0;
  };
  return {
    pan: num(pose.panDeg, ptz.pan),
    tilt: num(pose.tiltDeg, ptz.tilt),
    zoom: num(pose.zoom, ptz.zoom) || 1,
  };
}

/** Device-side GB binding toward the given peer (ambiguous bindings never resolve). */
export function bindingFor(d: DS2Device | null | undefined, peerId?: string): Loose | null {
  const status = (d?.status || {}) as Loose;
  const bindings = (Array.isArray(status.bindings) ? status.bindings : Array.isArray(status.uppers) ? status.uppers : []) as Loose[];
  const matches = peerId === undefined ? bindings : bindings.filter((b) => b.peerId === peerId);
  return matches.length === 1 ? matches[0] : null;
}

export function bindingIdFor(d: DS2Device | null | undefined, peerId?: string): string {
  return str(bindingFor(d, peerId)?.bindingId);
}

/** Natural numeric ordering for prefixed IDs such as M2 < M9 < M10. */
export function compareSessionIds(a: string, b: string): number {
  const ma = /^([A-Za-z_-]*)(\d+)$/.exec(a);
  const mb = /^([A-Za-z_-]*)(\d+)$/.exec(b);
  if (ma && mb && ma[1] === mb[1]) {
    return Number(ma[2]) - Number(mb[2]);
  }
  return a.localeCompare(b);
}

export function registrationFeedback(
  action: 'REGISTER' | 'UNREGISTER' | 'PAUSE_HEARTBEAT' | 'RESUME_HEARTBEAT',
  opState: string | undefined,
  binding: Loose | null | undefined,
  issueMessage?: string,
): { level: 'success' | 'warning' | 'error'; message: string } {
  const state = str(binding?.state);
  const hb = str(binding?.heartbeat);
  const ack = str(binding?.lastAckAt);
  const bIssue = (binding?.issue as Loose | undefined)?.message;
  if (opState === 'FAILED' || opState === 'TIMEOUT' || issueMessage || bIssue) {
    return {
      level: 'error',
      message: `注册操作未确认（${state || opState || 'FAILED'}）：${issueMessage || str(bIssue) || '未收到对端 200 OK'}`,
    };
  }
  if (action === 'REGISTER') {
    if (state === 'REGISTERED' && ack) {
      return {
        level: 'success',
        message: `上级已确认注册（state=REGISTERED · heartbeat=${hb || '-'} · lastAck=${ack}）`,
      };
    }
    return {
      level: 'warning',
      message: `已提交注册动作，但尚未确认上级 200 OK（state=${state || 'UNKNOWN'}）`,
    };
  }
  if (action === 'UNREGISTER') {
    return state === 'MANUAL_OFF'
      ? { level: 'success', message: `已注销并更新绑定状态（state=MANUAL_OFF · heartbeat=${hb || 'NONE'}）` }
      : { level: 'warning', message: `注销状态待核对（state=${state || 'UNKNOWN'}）` };
  }
  return {
    level: 'success',
    message: action === 'PAUSE_HEARTBEAT' ? `已暂停心跳（heartbeat=${hb || 'PAUSED'}）` : `已恢复心跳（heartbeat=${hb || 'FRESH'}）`,
  };
}

/** First recording window advertised by the device storage, clipped to 10 minutes for replay/recordings queries. */
export function recordingWindowOf(d: DS2Device | null | undefined): { start: string; end: string } | null {
  const status = (d?.status || {}) as Loose;
  const storage = (status.storage || {}) as Loose;
  const windows = Array.isArray(storage.windows) ? (storage.windows as Loose[]) : [];
  const w = windows[0];
  if (!w) return null;
  const start = Date.parse(str(w.start));
  const end = Date.parse(str(w.end));
  if (!Number.isFinite(start) || !Number.isFinite(end) || end <= start) return null;
  return { start: toUtc(start), end: toUtc(Math.min(end, start + 10 * 60_000)) };
}

export function toUtc(ms: number): string {
  return new Date(ms).toISOString().replace(/\.\d{3}Z$/, 'Z');
}

export function peerIdOf(p: DS2Peer | null | undefined): string {
  if (!p) return '';
  return str((p.status as Loose | undefined)?.peerId) || str(p.peerId);
}

function peerField(p: DS2Peer | null | undefined, key: string): string {
  if (!p) return '';
  return str(p.active?.[key]) || str(p.status?.[key]);
}

export function peerNameOf(p: DS2Peer | null | undefined): string {
  return peerField(p, 'name') || peerIdOf(p);
}

export function peerRoleOf(p: DS2Peer | null | undefined): string {
  return peerField(p, 'role');
}

export function isExternalPeer(p: DS2Peer | null | undefined): boolean {
  return peerField(p, 'source') === 'EXTERNAL';
}

/** Local peer role that can face a simulated device for the given protocol. */
export function peerRoleForProtocol(protocol: LabProtocol): 'GB_UPPER' | 'ONVIF_CLIENT' {
  return protocol === 'ONVIF' ? 'ONVIF_CLIENT' : 'GB_UPPER';
}

export function protocolForPeer(p: DS2Peer | null | undefined): LabProtocol {
  return peerRoleOf(p).startsWith('ONVIF') ? 'ONVIF' : 'GB28181';
}

// ---------------------------------------------------------------- lab pair

/**
 * DS2Pair: targets carry only {kind,id,sceneId} (additionalProperties=false, no display names).
 * Orientation follows the backend quick-pair: GB28181 device registers to the upper (device→peer);
 * ONVIF client queries the device (peer→device).
 */
export function buildLabPair(sceneId: string, protocol: LabProtocol, managed: string | Pick<LabTargetRef, 'kind' | 'id'>, peerId: string, channelId?: string): LabPair {
  const dev: LabTargetRef = typeof managed === 'string'
    ? { kind: 'DEVICE', id: managed, sceneId }
    : { kind: managed.kind, id: managed.id, sceneId };
  const peer: LabTargetRef = { kind: 'PEER', id: peerId, sceneId };
  const pair: LabPair =
    protocol === 'ONVIF'
      ? { protocol, initiator: peer, responder: dev }
      : { protocol, initiator: dev, responder: peer };
  if (channelId) pair.channelId = channelId;
  return pair;
}

export function pairSides(pair: DS2Lab['pair']) {
  return pair.protocol === 'ONVIF'
    ? { managed: pair.responder, controller: pair.initiator }
    : { managed: pair.initiator, controller: pair.responder };
}

// ---------------------------------------------------------------- request bodies (frozen contract)

export function quickPairBody(sceneId: string, viewId: string, protocol: LabProtocol, deviceId: string, channelId?: string) {
  return {
    target: channelId
      ? { kind: 'CHANNEL', id: channelId, sceneId, deviceId }
      : { kind: 'DEVICE', id: deviceId, sceneId },
    protocol,
    role: peerRoleForProtocol(protocol),
    viewId,
  };
}

export const GB_QUERY_TYPES = ['CATALOG', 'DEVICE_INFO', 'STATUS', 'POSITION', 'PRESETS'] as const;
export const ONVIF_QUERY_TYPES = ['DEVICE_INFO', 'SERVICES', 'CAPABILITIES', 'PROFILES', 'STREAM_URI', 'TIME', 'PTZ_STATUS', 'PRESETS', 'EVENTS'] as const;

export const QUERY_LABELS: Record<string, string> = {
  CATALOG: '目录',
  DEVICE_INFO: '设备信息',
  STATUS: '设备状态',
  SERVICES: '服务列表',
  CAPABILITIES: '能力',
  TIME: '设备时间',
  PROFILES: '媒体配置',
  STREAM_URI: '取流地址',
  SNAPSHOT_URI: '抓图地址',
  POSITION: '移动位置',
  PTZ_STATUS: '云台状态',
  PRESETS: '预置位',
  EVENTS: '事件能力',
  STORAGE: '存储',
  RECORDINGS: '录像检索',
};

export function defaultQueryType(protocol: LabProtocol): string {
  return protocol === 'ONVIF' ? 'PROFILES' : 'CATALOG';
}

export function queryBody(type: string, window?: { start: string; end: string } | null, profileToken?: string) {
  if (type === 'RECORDINGS') {
    if (!window) throw new Error('录像检索需要设备存储时间窗');
    return { type, window };
  }
  if (type === 'STREAM_URI') return profileToken ? { type, profileToken } : { type, stream: 'MAIN' };
  if (profileToken && ['PTZ_STATUS', 'PRESETS'].includes(type)) return { type, profileToken };
  return { type };
}

export type PlayMediaKind = 'LIVE' | 'REPLAY' | 'DOWNLOAD' | 'TALK' | 'BROADCAST';

export function playBody(opts: {
  type?: PlayMediaKind;
  stream?: 'MAIN' | 'SUB';
  window?: { start: string; end: string } | null;
  observationMs?: number;
  profileToken?: string;
}) {
  const type = opts.type || 'LIVE';
  let media: Record<string, unknown>;
  if (type === 'REPLAY' || type === 'DOWNLOAD') {
    if (!opts.window) throw new Error('回放需要设备存储时间窗');
    media = { type, window: opts.window };
    if (opts.stream) media.stream = opts.stream;
  } else if (type === 'TALK' || type === 'BROADCAST') {
    media = { type, audio: 'BUILTIN' };
  } else {
    media = opts.profileToken ? { type: 'LIVE', profileToken: opts.profileToken } : { type: 'LIVE', stream: opts.stream || 'MAIN' };
  }
  return { media, observationMs: opts.observationMs ?? 3000 };
}

export const STOP_BODY = { action: 'STOP' } as const;

export const MANUAL_INTENTS = ['VERIFY_RESULT', 'SELECT_RECORD', 'START_PLAY', 'STOP_PLAY', 'OTHER'] as const;
export const MANUAL_INTENT_LABELS: Record<string, string> = {
  VERIFY_RESULT: '核对结果',
  SELECT_RECORD: '选择录像',
  START_PLAY: '平台开播',
  STOP_PLAY: '平台停播',
  OTHER: '其他',
};

export function manualStepBody(viewId: string, note: string, intent: string = 'VERIFY_RESULT') {
  return { viewId, intent, note: note.trim() };
}

/** DS2 extract/export scope: explicit timeline selection → SELECTION by operationIds, otherwise the whole lab. */
export function historyScopeBody(operationIds: string[]) {
  const ids = Array.from(new Set(operationIds.filter(Boolean)));
  return ids.length ? { scope: 'SELECTION', operationIds: ids } : { scope: 'LAB' };
}

export function streamLossFaultBody(channelId: string, labId: string, durationSeconds = 60) {
  return {
    target: { scope: 'CHANNEL', channelId },
    rule: { type: 'STREAM_LOSS', schedule: { trigger: 'MANUAL' }, durationSeconds },
    labId,
  };
}

export function alarmBody(type: 'MOTION' | 'TAMPER' | 'VIDEO_LOSS' | 'INPUT' | 'STORAGE', labId: string) {
  return { action: 'TRIGGER', type, labId };
}

export function registrationBody(action: 'REGISTER' | 'UNREGISTER' | 'PAUSE_HEARTBEAT' | 'RESUME_HEARTBEAT', labId: string) {
  return { action, labId };
}

// ---------------------------------------------------------------- sessions & evidence

const TERMINAL_SESSION_STATES = new Set(['RELEASED', 'FAILED', 'STOPPED']);

export function isSessionLive(s: DS2Session | null | undefined): boolean {
  return Boolean(s) && !TERMINAL_SESSION_STATES.has(str(s!.state));
}

export function stagePhase(st: Loose): string {
  return str(st.phase) || str(st.name);
}

export function findStage(s: DS2Session | null | undefined, phase: string): Loose | undefined {
  return (s?.stages as unknown as Loose[] | undefined)?.find((x) => stagePhase(x) === phase);
}

export type ReceiverEvidence = 'STREAMING' | 'WAITING' | 'TIMEOUT' | 'UNCONFIRMED' | 'IDLE';

export function receiverEvidenceOf(s: DS2Session | null | undefined): ReceiverEvidence {
  if (!s) return 'IDLE';
  const obs = str(s.receiverObservation);
  if (obs === 'UNAVAILABLE' || obs === 'UNOBSERVABLE') return 'UNCONFIRMED';
  const fp = str(findStage(s, 'FIRST_PACKET')?.state);
  if (fp === 'TIMEOUT') return 'TIMEOUT';
  if (fp === 'UNCONFIRMED') return 'UNCONFIRMED';
  if (str(findStage(s, 'DECODE')?.state) === 'SUCCEEDED') return 'STREAMING';
  return 'WAITING';
}

export interface QueryResultSummary {
  type: string;
  total: number;
  complete: boolean;
  entries: Array<Record<string, unknown>>;
  issue?: { code?: string; message?: string; next?: string };
}

export interface QueryFeedback {
  level: 'success' | 'warning' | 'error';
  message: string;
  unverifiedEmptyCatalog: boolean;
}

export function queryResultFeedback(
  type: string,
  opState: string | undefined,
  res: QueryResultSummary | null | undefined,
): QueryFeedback {
  const label = QUERY_LABELS[type] || type;
  const count = res?.total ?? res?.entries?.length ?? 0;
  if (opState === 'FAILED' || res?.complete === false || res?.issue) {
    const reason = res?.issue?.message || `${label}查询未完成`;
    return {
      level: 'error',
      message: `${label}查询失败或未完整返回：${reason}`,
      unverifiedEmptyCatalog: false,
    };
  }
  if (type === 'CATALOG' && count === 0) {
    return {
      level: 'warning',
      message: '目录查询返回 0 条，不能视为设备目录验证成功；请核对设备上级绑定、注册状态与通道授权',
      unverifiedEmptyCatalog: true,
    };
  }
  if (type === 'PRESETS' && count === 0) {
    return {
      level: 'warning',
      message: '预置位查询返回 0 条，未发现已保存预置位（不能仅凭保存 toast 判生效）',
      unverifiedEmptyCatalog: false,
    };
  }
  if (type === 'RECORDINGS' && (res?.entries || []).some((e) => (e.segment as Loose | undefined)?.simulated === true)) {
    return {
      level: 'warning',
      message: `${label}返回 ${count} 条模拟录像索引（simulated=true，非真实物理录像文件）`,
      unverifiedEmptyCatalog: false,
    };
  }
  return {
    level: 'success',
    message: `${label}查询完成：返回 ${count} 条`,
    unverifiedEmptyCatalog: false,
  };
}

export interface ClientPresentEvidence {
  state: 'IDLE' | 'WAITING' | 'PRESENTED' | 'FAILED' | 'UNCONFIRMED';
  width?: number;
  height?: number;
  error?: string;
  historical?: boolean;
}

/** Session stages normalised for the timeline pills (name/durationMs/detail). */
export function stagePills(
  s: DS2Session | null | undefined,
  clientPresent?: ClientPresentEvidence,
): Array<{ name: string; state: string; durationMs?: number; detail?: string }> {
  const live = isSessionLive(s);
  return ((s?.stages as unknown as Loose[] | undefined) || []).map((st) => {
    const name = stagePhase(st);
    let state = str(st.state);
    let detail: string | undefined;
    if (name === 'PRESENT' && state === 'UNCONFIRMED' && clientPresent) {
      if (clientPresent.state === 'PRESENTED') {
        state = live && !clientPresent.historical ? 'PRESENTED' : 'PRESENTED_HISTORY';
        if (clientPresent.width && clientPresent.height) {
          detail = `${clientPresent.width}×${clientPresent.height}`;
        }
      } else if (clientPresent.state === 'FAILED') {
        state = 'FAILED';
        detail = clientPresent.error || '播放器呈现失败';
      }
    }
    return {
      name,
      state,
      durationMs: typeof st.elapsedMs === 'number' ? st.elapsedMs : typeof st.durationMs === 'number' ? (st.durationMs as number) : undefined,
      detail,
    };
  });
}

const OBSERVATION_STATUS: Record<string, string> = {
  CONFIRMED: 'SUCCEEDED',
  RECEIVED: 'SUCCEEDED',
  SENT: 'SENT',
  LOCAL: 'LOCAL',
};

const PHASE_LABELS: Record<string, string> = {
  REGISTER: '注册',
  HEARTBEAT: '心跳',
  REQUEST: '请求',
  SIGNAL: '信令',
  BUSINESS: '业务查询',
  APPLY: '控制执行',
  PRESENT: '人工核对',
  TRIGGER: '触发',
  NOTIFY: '通知',
  RELEASE: '释放',
  SEND: '媒体发流',
};

/**
 * Map a DS2Evidence record onto the timeline panel view model while keeping the original fields.
 * Session-backed events also carry the session's stage list for the five-stage pills.
 */
export function evidenceToTimelineItem(
  ev: Loose,
  nameOf: (target: Loose | undefined) => string,
  sessionsById: Record<string, DS2Session>,
  clientPresentBySession: Record<string, ClientPresentEvidence> = {},
): Loose {
  if (ev.messageName || ev.status) return ev; // already a view model (offline fixtures)
  const phase = str(ev.phase);
  const observation = str(ev.observation);
  const messageText = str(ev.message);
  const sessionId = str(ev.sessionId);
  const session = sessionId ? sessionsById[sessionId] : undefined;
  const sessionIssue = session?.issue as Loose | undefined;
  let status = OBSERVATION_STATUS[observation] || 'UNCONFIRMED';
  const summaryParts = [PHASE_LABELS[phase] || phase, str(ev.protocol)].filter(Boolean);

  if (messageText === 'Query CATALOG (0 items)') {
    status = 'UNCONFIRMED';
    summaryParts.push('返回 0 条，未验证到设备目录');
  } else if (messageText.startsWith('Query ') && messageText.endsWith(' failed')) {
    status = 'FAILED';
    summaryParts.push('查询未拿到有效业务响应');
  } else if (messageText.includes(' timeout')) {
    status = 'TIMEOUT';
    summaryParts.push('等待对端应答超时');
  } else if (messageText.includes(' rejected') || messageText.includes(' failed') || messageText.includes('-> FAILED')) {
    status = 'FAILED';
  } else if (messageText.includes('-> UNCONFIRMED')) {
    status = 'UNCONFIRMED';
    summaryParts.push('已发送但未确认对端应答');
  } else if (messageText.includes('local only, no registered peer')) {
    status = 'LOCAL';
    summaryParts.push('仅设备本地记录，未向对端确认投递');
  }

  if (session && phase !== 'RELEASE') {
    const fp = str(findStage(session, 'FIRST_PACKET')?.state);
    if (fp === 'TIMEOUT') status = 'TIMEOUT';
    else if (str(session.state) === 'FAILED') status = 'FAILED';
    else if (str(findStage(session, 'DECODE')?.state) === 'SUCCEEDED') status = 'SUCCEEDED';
  }
  if (sessionIssue?.message && phase !== 'RELEASE') summaryParts.push(str(sessionIssue.message));
  return {
    ...ev,
    action: messageText || phase,
    messageName: messageText,
    status,
    durationMs: typeof ev.elapsedMs === 'number' ? ev.elapsedMs : undefined,
    from: nameOf(ev.actor as Loose | undefined),
    to: nameOf(ev.recipient as Loose | undefined),
    direction: observation === 'RECEIVED' ? 'INBOUND' : 'OUTBOUND',
    isHeartbeat: phase === 'HEARTBEAT',
    summary: summaryParts.join(' · '),
    fields: Array.isArray(ev.fields) ? ev.fields : [],
    stages: session && phase !== 'RELEASE' ? stagePills(session, clientPresentBySession[sessionId]) : undefined,
  };
}

/**
 * Group multi-row DS2Evidence records sharing the same operationId (e.g. INVITE / 200 OK / ACK / RTP,
 * or BYE / 200 OK) into a single operation card whose inline/zoomed sequence diagram shows every real row.
 */
export function groupTimelineItems(items: Loose[]): Loose[] {
  const groups: Loose[] = [];
  const byOpKey = new Map<string, Loose>();
  for (const item of items) {
    const opId = str(item.operationId);
    const key = opId ? `op:${opId}` : '';
    if (!key) {
      groups.push({ ...item, evidenceIds: [str(item.evidenceId || item.seq)], steps: [item] });
      continue;
    }
    const existing = byOpKey.get(key);
    if (!existing) {
      const grouped: Loose = {
        ...item,
        evidenceIds: [str(item.evidenceId || item.seq)],
        steps: [item],
      };
      byOpKey.set(key, grouped);
      groups.push(grouped);
    } else {
      const steps = existing.steps as Loose[];
      steps.push(item);
      (existing.evidenceIds as string[]).push(str(item.evidenceId || item.seq));
      const maxDur = steps.reduce((acc, s) => Math.max(acc, typeof s.durationMs === 'number' ? s.durationMs : 0), 0);
      existing.durationMs = maxDur;
      // Prefer the terminal/most informative status and operation summary label.
      if (item.status === 'TIMEOUT' || item.status === 'FAILED') existing.status = item.status;
      else if (existing.status !== 'TIMEOUT' && existing.status !== 'FAILED' && item.status === 'SUCCEEDED') {
        existing.status = 'SUCCEEDED';
      }
      if (!existing.stages && item.stages) existing.stages = item.stages;
      if (steps.length > 1) {
        const phase = str(existing.phase);
        const sessionId = str(existing.sessionId);
        const msgList = steps.map((s) => str(s.messageName || s.action).split(' (')[0]).join(' → ');
        if (phase === 'SIGNAL' || phase === 'SEND') {
          existing.action = `媒体点播${sessionId ? ` ${sessionId}` : ''}（${steps.length} 条交互）`;
        } else if (phase === 'RELEASE') {
          existing.action = `停播释放${sessionId ? ` ${sessionId}` : ''}（${steps.length} 条交互）`;
        } else if (phase === 'NOTIFY') {
          existing.action = `报警通知（${steps.length} 条投递）`;
        }
        existing.summary = `${msgList} · ${maxDur}ms`;
      }
    }
  }
  return groups;
}
