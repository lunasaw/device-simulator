import { DS2_CONTRACT_VERSION } from './catalog';
import type { DS2Transport, DS2TransportRequest, DS2TransportResponse } from './client';
import type {
  DS2Backup,
  DS2Capture,
  DS2Device,
  DS2Group,
  DS2Instance,
  DS2Lab,
  DS2Operation,
  DS2Peer,
  DS2Plan,
  DS2Preview,
  DS2Relation,
  DS2Report,
  DS2Runtime,
  DS2Scene,
  DS2Session,
  DS2SettingsState,
  DS2Task,
  DS2Template,
  DS2Workspace,
} from './types';

function nowIso(): string {
  return new Date().toISOString();
}

function makeDevice(
  deviceId: string,
  sceneId: string,
  name: string,
  kind: 'IPC' | 'PTZ_DOME' | 'MOBILE' | 'NVR',
  opts: {
    power?: string;
    protocols?: string[];
    channelCount?: number;
    uppers?: Array<{ bindingId: string; peerId: string; peerName: string; state: string; issue?: string }>;
    port?: number;
    groupIds?: string[];
  } = {},
): DS2Device {
  const protocols = opts.protocols ?? ['GB28181', 'ONVIF'];
  const channelCount = opts.channelCount ?? (kind === 'NVR' ? 16 : 1);
  const power = opts.power ?? 'RUNNING';
  const uppers = opts.uppers ?? [
    { bindingId: `bind-${deviceId}-1`, peerId: 'peer-gb-upper-local', peerName: '本地测试上级甲', state: 'REGISTERED' },
  ];
  const channels = Array.from({ length: channelCount }, (_, idx) => {
    const chNum = String(idx + 1).padStart(2, '0');
    const chId = `ch-${deviceId}-${chNum}`;
    const isIpcLinked = kind === 'NVR' && idx === 1;
    return {
      channelId: chId,
      code: `34020000001310000${String(idx + 1).padStart(3, '0')}`,
      name: isIpcLinked ? `关联通道 ${chNum} (IPC-001)` : `通道 ${chNum}`,
      source: isIpcLinked ? 'IPC' : 'BUILTIN',
      access: isIpcLinked ? 'DIRECT' : undefined,
      capabilities: kind === 'PTZ_DOME' ? ['LIVE', 'PTZ', 'RECORDING', 'ALARM'] : ['LIVE', 'RECORDING', 'ALARM'],
    };
  });
  const channelStates = channels.map((c, idx) => ({
    channelId: c.channelId,
    name: c.name,
    code: c.code,
    source: c.source,
    online: power === 'RUNNING' && !(kind === 'NVR' && idx === 11),
    capabilities: c.capabilities,
    activeStreams: power === 'RUNNING' && idx === 0 ? 1 : 0,
    recording: power === 'RUNNING' || power === 'ON',
    ptz: kind === 'PTZ_DOME' ? { pan: 12.5, tilt: -4.0, zoom: 2.0, presets: [{ id: '1', name: '大门预置位' }] } : undefined,
    issue: kind === 'NVR' && idx === 11 ? { code: 'CHANNEL_OFFLINE', message: '通道 12 模拟断流' } : undefined,
    lastFrameAt: nowIso(),
  }));

  const config = {
    name,
    kind,
    identity: {
      vendor: 'DeviceSimulator',
      model: kind === 'NVR' ? 'DS-NVR16' : kind === 'PTZ_DOME' ? 'DS-PTZ200' : kind === 'MOBILE' ? 'DS-MOB01' : 'DS-IPC100',
      serial: `SN-${deviceId.toUpperCase()}`,
      mac: '02:11:22:33:44:55',
      gbId: (() => {
        let h = 2166136261;
        for (let i = 0; i < deviceId.length; i++) {
          h ^= deviceId.charCodeAt(i);
          h = Math.imul(h, 16777619);
        }
        return `34020000001320${String((h >>> 0) % 900000 + 100000)}`;
      })(),
      onvifUuid: `urn:uuid:00000000-0000-4000-8000-${deviceId.slice(-12).padStart(12, '0')}`,
    },
    network: {
      mode: 'SHARED_IP',
      bindIp: '127.0.0.1',
      sipPort: opts.port ?? 5060,
      onvifPort: (opts.port ?? 5060) + 3000,
      rtspPort: (opts.port ?? 5060) + 3500,
    },
    protocols,
    uppers: uppers.map((u) => ({ bindingId: u.bindingId, peerId: u.peerId })),
    profiles: ['S', 'G'],
    channels,
    media: { mode: 'ON_DEMAND', mainStream: '1080p/H264', subStream: '720p/H264' },
    archive: { enabled: true, retentionHours: 24 },
    clock: { timezone: 'Asia/Shanghai', offsetSeconds: 0 },
    alarmRules: [{ ruleId: 'ar-1', name: '移动侦测报警', trigger: 'MANUAL' }],
    faultRules: [],
    track: kind === 'MOBILE' ? { mode: 'ROUTE', repeat: 'LOOP', speedMps: 6.5, pointIndex: 1 } : undefined,
    groupIds: opts.groupIds ?? [],
    autoStart: false,
  };

  return {
    deviceId,
    sceneId,
    saved: structuredClone(config),
    active: structuredClone(config),
    revision: 1,
    activeRevision: 1,
    applyState: 'ACTIVE',
    status: {
      deviceId,
      sceneId,
      power,
      online: power === 'RUNNING',
      onvifState: protocols.includes('ONVIF') && power === 'RUNNING' ? 'READY' : 'STOPPED',
      uppers: uppers.map((u) => ({
        bindingId: u.bindingId,
        peerId: u.peerId,
        peerName: u.peerName,
        state: power === 'RUNNING' ? u.state : 'IDLE',
        heartbeat: u.state === 'REGISTERED' && power === 'RUNNING' ? 'FRESH' : 'NONE',
        lastHeartbeatAt: nowIso(),
        issue: u.issue ? { code: 'AUTH_FAILED', message: u.issue } : undefined,
      })),
      channels: channelStates,
      activeStreams: channelStates.reduce((acc, c) => acc + c.activeStreams, 0),
      activeFaults: 0,
      position: kind === 'MOBILE' ? { longitude: 120.1551, latitude: 30.2741, altitudeM: 28, pointIndex: 1 } : undefined,
    },
  };
}

export interface OfflineMockController {
  transport: DS2Transport;
  requestLog: Array<{ operationId: string; method: string; url: string; headers: Record<string, string>; body?: unknown }>;
  reset(): void;
}

export function createOfflineMockTransport(seed?: { instance: DS2Instance }): OfflineMockController {
  const requestLog: OfflineMockController['requestLog'] = [];
  let runSeq = 1;
  let opSeq = 100;
  let planSeq = 100;
  let evSeq = 10;

  let instance: DS2Instance;
  let scenes: DS2Scene[];
  let devicesByScene: Record<string, DS2Device[]>;
  let groupsByScene: Record<string, DS2Group[]>;
  let peersByScene: Record<string, DS2Peer[]>;
  let labsByScene: Record<string, DS2Lab[]>;
  let sessionsByScene: Record<string, DS2Session[]>;
  let capturesByScene: Record<string, DS2Capture[]>;
  let eventsByScene: Record<string, Array<Record<string, unknown>>>;
  let activeFaults: Record<string, { deviceId: string; channelId?: string; type?: string }> = {};
  let queryResults: Record<string, Record<string, unknown>> = {};

  /** Contract-shaped DS2Evidence for lab actions (actor/recipient taken from the lab pair). */
  function pushEvidence(
    sceneId: string,
    labId: string | undefined,
    operationId: string,
    sessionId: string | undefined,
    msg: string,
    observation: 'SENT' | 'RECEIVED' | 'CONFIRMED' | 'LOCAL',
    phase: string,
  ) {
    const lab = (labsByScene[sceneId] || []).find((l) => l.labId === labId);
    const seq = ++evSeq;
    (eventsByScene[sceneId] ||= []).push({
      evidenceId: `ev-${seq}`,
      seq,
      runId: instance.runId,
      sceneId,
      at: nowIso(),
      elapsedMs: 1,
      actor: lab?.pair.responder || { kind: 'PEER', id: 'peer-gb-upper-local', sceneId },
      recipient: lab?.pair.initiator || { kind: 'DEVICE', id: 'dev-ipc-001', sceneId },
      observation,
      protocol: lab?.pair.protocol === 'ONVIF' ? 'SOAP' : observation === 'LOCAL' ? 'CONTROL' : 'SIP',
      message: msg,
      fields: [],
      operationId,
      labId,
      sessionId,
      phase,
    });
  }
  let tasks: DS2Task[];
  let reports: DS2Report[];
  let templates: DS2Template[];
  let backups: DS2Backup[];
  let settings: DS2SettingsState;
  let operations: Record<string, DS2Operation>;
  let plans: Record<string, DS2Plan>;
  let previews: Record<string, DS2Preview>;
  let pressurePlans: Record<string, { sceneId: string; bodyKey: string; executable: boolean; plannedCount: number }>;

  function initState() {
    requestLog.length = 0;
    const runId = `run-mock-${runSeq}`;
    instance = seed ? structuredClone(seed.instance) : {
      instanceId: 'inst-mock-001',
      runId,
      version: '2.0.0',
      contractVersion: DS2_CONTRACT_VERSION,
      startedAt: nowIso(),
      defaultSceneId: 'scene-default',
      supportedActions: ['createDevice', 'openLab', 'play', 'startPressure'],
      historyFrom: nowIso(),
      requestRetentionSeconds: 86400,
    };
    scenes = [
      {
        sceneId: 'scene-default',
        name: '默认双协议场景',
        revision: 1,
        autoStart: true,
        demo: false,
        state: 'RUNNING',
        deviceCount: 3,
        peerCount: 3,
      },
      {
        sceneId: 'scene-empty',
        name: '空白场景',
        revision: 1,
        autoStart: false,
        demo: false,
        state: 'STOPPED',
        deviceCount: 0,
        peerCount: 0,
      },
      {
        sceneId: 'scene-cascade',
        name: '级联测试',
        revision: 1,
        autoStart: false,
        demo: false,
        state: 'RUNNING',
        deviceCount: 1,
        peerCount: 2,
      },
    ];
    devicesByScene = {
      'scene-default': [
        makeDevice('dev-ipc-001', 'scene-default', 'IPC-001 门口枪机', 'IPC', {
          port: 5060,
          uppers: [
            { bindingId: 'bind-ipc-1', peerId: 'peer-gb-upper-local', peerName: '本地测试上级甲', state: 'REGISTERED' },
            {
              bindingId: 'bind-ipc-2',
              peerId: 'peer-ext-voglander',
              peerName: '外部上级乙',
              state: 'REJECTED',
              issue: 'SIP 401 Digest 鉴权失败',
            },
          ],
          groupIds: ['grp-front'],
        }),
        makeDevice('dev-ptz-002', 'scene-default', 'PTZ-002 广场球机', 'PTZ_DOME', {
          port: 5062,
          groupIds: ['grp-front'],
        }),
        makeDevice('dev-nvr-003', 'scene-default', 'NVR-003 16路录像机', 'NVR', {
          port: 5064,
          channelCount: 16,
        }),
      ],
      'scene-empty': [],
      'scene-cascade': [makeDevice('dev-mob-101', 'scene-cascade', 'MOB-101 车载单兵', 'MOBILE', { port: 5061 })],
    };
    groupsByScene = {
      'scene-default': [{ groupId: 'grp-front', sceneId: 'scene-default', revision: 1, name: '出入口监控', deviceIds: ['dev-ipc-001', 'dev-ptz-002'] }],
      'scene-empty': [],
      'scene-cascade': [],
    };
    peersByScene = {
      'scene-default': [
        {
          peerId: 'peer-gb-upper-local',
          sceneId: 'scene-default',
          revision: 1,
          activeRevision: 1,
          applyState: 'ACTIVE',
          saved: { name: '本地测试上级甲', source: 'LOCAL', role: 'GB_UPPER', sipId: '34020000002000000001', bindIp: '127.0.0.1', port: 15060 },
          active: { name: '本地测试上级甲', source: 'LOCAL', role: 'GB_UPPER', sipId: '34020000002000000001', bindIp: '127.0.0.1', port: 15060 },
          status: { state: 'RUNNING', registeredDevices: 3, channelCount: 18, lastHeartbeatAt: nowIso() },
        },
        {
          peerId: 'peer-onvif-client-local',
          sceneId: 'scene-default',
          revision: 1,
          activeRevision: 1,
          applyState: 'ACTIVE',
          saved: { name: '本地 ONVIF 客户端', source: 'LOCAL', role: 'ONVIF_CLIENT' },
          active: { name: '本地 ONVIF 客户端', source: 'LOCAL', role: 'ONVIF_CLIENT' },
          status: { state: 'RUNNING', discoveredCount: 2, lastResult: 'GetDeviceInformation 200 OK' },
        },
        {
          peerId: 'peer-ext-voglander',
          sceneId: 'scene-default',
          revision: 1,
          activeRevision: 1,
          applyState: 'ACTIVE',
          saved: { name: '外部上级乙', source: 'EXTERNAL', role: 'GB_UPPER', targetRef: 'voglander-dev-sip', credentialRef: 'cred-gb-upper-b' },
          active: { name: '外部上级乙', source: 'EXTERNAL', role: 'GB_UPPER', targetRef: 'voglander-dev-sip', credentialRef: 'cred-gb-upper-b' },
          status: { state: 'OBSERVED_REJECTED', lastResult: '401 Unauthorized' },
        },
      ],
      'scene-empty': [],
      'scene-cascade': [
        {
          peerId: 'peer-gb-lower-local',
          sceneId: 'scene-cascade',
          revision: 1,
          activeRevision: 1,
          applyState: 'ACTIVE',
          saved: { name: '本地模拟下级平台', source: 'LOCAL', role: 'GB_LOWER', sipId: '34020000002000000002' },
          active: { name: '本地模拟下级平台', source: 'LOCAL', role: 'GB_LOWER', sipId: '34020000002000000002' },
          status: { state: 'RUNNING', sharedChannels: 2 },
        },
      ],
    };
    labsByScene = { 'scene-default': [], 'scene-empty': [], 'scene-cascade': [] };
    sessionsByScene = { 'scene-default': [], 'scene-empty': [], 'scene-cascade': [] };
    capturesByScene = { 'scene-default': [], 'scene-empty': [], 'scene-cascade': [] };
    activeFaults = {};
    queryResults = {};
    eventsByScene = {
      'scene-default': [
        {
          evidenceId: 'ev-1',
          seq: 1,
          at: nowIso(),
          operationId: 'op-seed-reg',
          action: 'REGISTER',
          protocol: 'GB28181',
          direction: 'OUTBOUND',
          from: 'IPC-001',
          to: '本地测试上级甲',
          messageName: 'REGISTER / 200 OK',
          summary: '国标设备注册成功，200 OK，租期 3600s',
          status: 'SUCCEEDED',
          durationMs: 18,
          isHeartbeat: false,
          raw: 'REGISTER sip:34020000002000000001@127.0.0.1:15060 SIP/2.0\nAuthorization: Digest [REDACTED]',
        },
        {
          evidenceId: 'ev-2',
          seq: 2,
          at: nowIso(),
          operationId: 'op-seed-reg-fail',
          action: 'REGISTER',
          protocol: 'GB28181',
          direction: 'OUTBOUND',
          from: 'IPC-001',
          to: '外部上级乙',
          messageName: 'REGISTER / 401 Unauthorized',
          summary: '外部上级乙拒绝鉴权（401 Unauthorized）',
          status: 'FAILED',
          durationMs: 42,
          isHeartbeat: false,
          raw: 'SIP/2.0 401 Unauthorized\nWWW-Authenticate: Digest realm="3402000000" [REDACTED]',
        },
      ],
      'scene-empty': [],
      'scene-cascade': [],
    };
    tasks = [
      {
        taskId: 'task-press-001',
        sceneId: 'scene-default',
        operationId: 'op-press-001',
        type: 'PRESSURE',
        state: 'SUCCEEDED',
        identityPolicy: 'FIXED',
        startedAt: nowIso(),
        endedAt: nowIso(),
        counts: { planned: 16, executed: 16, passed: 16, failed: 0, skipped: 0, unconfirmed: 0, notStarted: 0, inProgress: 0 },
        pressure: {
          devices: {
            source: 'TEMPORARY',
            identityPolicy: 'FIXED',
            generation: {
              rule: { startGbId: '34020000001320010001', increment: 1, prefix: 'PRESS', seed: 'pressure-seed' },
              populations: [{ templateId: 'ptz', count: 16 }],
            },
          },
          peerId: 'peer-gb-upper-local',
          protocol: 'GB28181',
          version: '2016',
          role: 'GB_DEVICE',
          load: { mode: 'ACTIVE', action: 'REGISTER', concurrency: 16, ratePerSecond: 10, durationSeconds: 30 },
        },
        cleanup: { local: 'RELEASED', remote: 'CONFIRMED', restored: 'NOT_NEEDED', remaining: [] },
        reportId: 'rep-001',
      },
    ];
    reports = [
      {
        reportId: 'rep-001',
        sceneId: 'scene-default',
        name: 'GB28181-2016 注册压测基线（固定身份）',
        type: 'PRESSURE',
        revision: 1,
        favorite: true,
        baseline: true,
        createdAt: nowIso(),
        counts: { planned: 16, executed: 16, passed: 16, failed: 0, skipped: 0, unconfirmed: 0 },
        conditions: { protocol: 'GB28181', version: '2016', role: 'GB_DEVICE', identityPolicy: 'FIXED', networkMode: 'SHARED_IP' },
        taskId: 'task-press-001',
        cleanup: { local: 'CLEANED', remote: 'CONFIRMED', restored: 'NOT_NEEDED' },
      },
      {
        reportId: 'rep-002',
        sceneId: 'scene-default',
        name: 'ONVIF Profile S 兼容性验证',
        type: 'COMPATIBILITY',
        revision: 1,
        favorite: false,
        baseline: false,
        createdAt: nowIso(),
        counts: { planned: 12, executed: 10, passed: 9, failed: 1, skipped: 2, unconfirmed: 0 },
        conditions: { protocol: 'ONVIF', version: 'Profile S', role: 'ONVIF_CLIENT', networkMode: 'SHARED_IP' },
      },
    ];
    const makeBuiltInDeviceTpl = (
      templateId: string,
      name: string,
      kind: 'IPC' | 'NVR',
      channelCount: number,
      ptz: boolean,
      mobile: boolean,
    ): DS2Template => {
      const capabilities = ['AUDIO', 'EVENTS', 'REPLAY', ...(ptz ? ['PTZ', 'PRESET', 'CRUISE', 'SCAN'] : []), ...(mobile ? ['POSITION'] : [])];
      const channels = Array.from({ length: channelCount }, (_, i) => ({
        channelId: `C${i + 1}`,
        name: channelCount === 1 ? '主通道' : `通道 ${i + 1}`,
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
      };
      if (mobile) {
        defaults.track = { mode: 'FIXED', points: [{ longitude: 120.1551, latitude: 30.2741 }] };
      }
      return {
        templateId,
        name,
        revision: 1,
        builtIn: true,
        value: { type: 'DEVICE', kind, channelCount, defaults },
      };
    };
    templates = [
      makeBuiltInDeviceTpl('fixed', '固定枪机', 'IPC', 1, false, false),
      makeBuiltInDeviceTpl('ptz', '云台球机', 'IPC', 1, true, false),
      makeBuiltInDeviceTpl('mobile', '车载移动终端', 'IPC', 1, true, true),
      makeBuiltInDeviceTpl('nvr-4', '4 路 NVR', 'NVR', 4, true, false),
      makeBuiltInDeviceTpl('nvr-8', '8 路 NVR', 'NVR', 8, true, false),
      makeBuiltInDeviceTpl('nvr-16', '16 路 NVR', 'NVR', 16, true, false),
      {
        templateId: 'route-patrol',
        name: '园区巡逻路线',
        revision: 1,
        builtIn: true,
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
      {
        templateId: 'fault-heartbeat',
        name: '心跳暂停模板',
        revision: 1,
        builtIn: true,
        value: { type: 'FAULT', fault: { type: 'HEARTBEAT_PAUSE', durationSeconds: 30, schedule: { trigger: 'MANUAL' } } },
      },
    ];
    backups = [
      {
        backupId: 'bkp-001',
        name: '初始基线备份',
        createdAt: nowIso(),
        formatVersion: '2',
        sha256: 'a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90',
        revision: 1,
        sizeBytes: 48120,
        objects: [] as unknown as Record<string, unknown>,
      },
    ];
    const defaultSettingsConfig = {
      network: { mode: 'SHARED_IP', bindIp: '127.0.0.1' },
      portFirst: 5000,
      portLast: 19000,
      gbVersion: '2016',
      profiles: ['S'],
      media: {
        mode: 'ON_DEMAND',
        audio: 'BUILTIN',
        main: { codec: 'H264', width: 1280, height: 720, fps: 25, bitrateKbps: 1500 },
        sub: { codec: 'H264', width: 640, height: 360, fps: 25, bitrateKbps: 512 },
      },
      maxDevices: 50,
      maxSessions: 20,
      maxConcurrent: 10,
      reportDays: 30,
      storageBytes: 100_000_000,
      historySeconds: 3600,
      logLevel: 'INFO',
      logDays: 7,
      autoStartSceneIds: [] as string[],
      observationMs: 3000,
    };
    settings = {
      revision: 1,
      activeRevision: 1,
      applyState: 'ACTIVE',
      active: structuredClone(defaultSettingsConfig),
      saved: structuredClone(defaultSettingsConfig),
    };
    operations = {};
    plans = {};
    previews = {};
    pressurePlans = {};
  }

  initState();

  function jsonRes(status: number, json: unknown): DS2TransportResponse {
    return { status, headers: { 'content-type': 'application/json; charset=utf-8' }, json };
  }

  function makeOp(action: string, extra: Partial<DS2Operation> = {}): DS2Operation {
    const operationId = `op-${++opSeq}`;
    const op: DS2Operation = {
      runId: instance.runId,
      operationId,
      requestId: `req-${opSeq}`,
      action,
      state: 'SUCCEEDED',
      effect: 'APPLIED',
      acceptedAt: nowIso(),
      finishedAt: nowIso(),
      targets: [],
      stages: [{ name: 'EXECUTE', state: 'SUCCEEDED', durationMs: 12 }],
      results: [],
      ...extra,
    };
    operations[operationId] = op;
    return op;
  }

  function makePlan(action: string, extra: Partial<DS2Plan> = {}): DS2Plan {
    const planId = `plan-${++planSeq}`;
    const plan: DS2Plan = {
      runId: instance.runId,
      planId,
      expiresAt: new Date(Date.now() + 300_000).toISOString(),
      executable: true,
      action,
      targets: [],
      sessions: [],
      changes: [],
      issues: [],
      warnings: [],
      requiresRestart: false,
      requiresConfirmation: action.toLowerCase().includes('delete') || action === 'restore' || action === 'resetDemo',
      ...extra,
    };
    plans[planId] = plan;
    return plan;
  }

  function extractParams(template: string, url: string): Record<string, string> {
    const pathOnly = url.split('?')[0];
    const tSegs = template.split('/');
    const uSegs = pathOnly.split('/');
    const out: Record<string, string> = {};
    for (let i = 0; i < tSegs.length; i++) {
      if (tSegs[i].startsWith('{') && tSegs[i].endsWith('}')) {
        out[tSegs[i].slice(1, -1)] = decodeURIComponent(uSegs[i] || '');
      }
    }
    return out;
  }

  function ds2Err(status: number, code: string, message: string, field?: string, requestId?: string): DS2TransportResponse {
    return jsonRes(status, {
      runId: instance.runId,
      requestId: requestId || `req-${++opSeq}`,
      error: {
        code,
        message,
        ...(field ? { issues: [{ code, message, phase: 'VALIDATE', retryable: false, next: '核对请求参数', field }] } : {}),
      },
    });
  }

  function addBigIntGbId(base: string, offset: number): string {
    return (BigInt(base) + BigInt(offset)).toString().padStart(20, '0').slice(-20);
  }

  function formatMockMac(ordinal: number): string {
    const n = ordinal & 0xffffff;
    const h = (v: number) => v.toString(16).toUpperCase().padStart(2, '0');
    return `02:00:00:${h((n >> 16) & 0xff)}:${h((n >> 8) & 0xff)}:${h(n & 0xff)}`;
  }

  function formatMockUuid(seed: string, ordinal: number): string {
    let hash = 2166136261;
    const s = `${seed}:${ordinal}`;
    for (let i = 0; i < s.length; i++) {
      hash ^= s.charCodeAt(i);
      hash = Math.imul(hash, 16777619);
    }
    const tail = (hash >>> 0).toString(16).padStart(8, '0') + ordinal.toString(16).padStart(4, '0');
    return `00000000-0000-4000-8000-${tail.slice(-12)}`;
  }

  function validatePressureRequest(
    sceneId: string,
    body: unknown,
  ):
    | { ok: false; response: DS2TransportResponse }
    | {
        ok: true;
        pressure: Record<string, any>;
        plannedCount: number;
        resolvedDeviceIds: string[];
        targets: Array<{ kind: string; id: string; sceneId?: string }>;
        affected: Array<{ kind: string; id: string; sceneId?: string; deviceId?: string }>;
        sessions: string[];
        allocations: Array<Record<string, unknown>>;
        issues: Array<{ code: string; message: string; phase: string; retryable: boolean; next: string; field?: string }>;
        warnings: string[];
      } {
    const idPattern = /^[A-Za-z0-9][A-Za-z0-9_.:-]*$/;
    const gbPattern = /^[0-9]{20}$/;
    const hasOnly = (obj: Record<string, unknown>, allowed: string[]) => Object.keys(obj).every((k) => allowed.includes(k));
    const isPosInt = (v: unknown) => typeof v === 'number' && Number.isInteger(v) && v >= 1;

    if (!body || typeof body !== 'object' || Array.isArray(body)) {
      return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', '请求体必须为 JSON 对象') };
    }
    const root = body as Record<string, any>;
    if (!hasOnly(root, ['pressure']) || !root.pressure || typeof root.pressure !== 'object' || Array.isArray(root.pressure)) {
      if (hasOnly(root, ['recipeId', 'recipeRevision']) && typeof root.recipeId === 'string' && isPosInt(root.recipeRevision)) {
        return { ok: false, response: ds2Err(404, 'NOT_FOUND', `未找到压测配方: ${root.recipeId}`, '/recipeId') };
      }
      return {
        ok: false,
        response: ds2Err(400, 'SCHEMA_INVALID', 'startPressure 请求体须为 { pressure: DS2Pressure } 或 { recipeId, recipeRevision }', '/pressure'),
      };
    }
    if (!scenes.some((s) => s.sceneId === sceneId)) {
      return { ok: false, response: ds2Err(404, 'NOT_FOUND', `未找到场景: ${sceneId}`) };
    }

    const p = root.pressure as Record<string, any>;
    const role = String(p.role || '');
    const protocol = String(p.protocol || '');
    const roleProtocol: Record<string, string> = {
      GB_DEVICE: 'GB28181',
      GB_LOWER: 'GB28181',
      GB_UPPER: 'GB28181',
      ONVIF_CLIENT: 'ONVIF',
      ONVIF_DEVICE: 'ONVIF',
    };
    if (!roleProtocol[role] || roleProtocol[role] !== protocol) {
      return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', `protocol (${protocol}) 与 role (${role}) 不匹配`, '/pressure/role') };
    }
    const allowedPressureKeys = [
      'devices',
      'peerId',
      'channelIds',
      'observationMs',
      'protocol',
      'role',
      'load',
      ...(protocol === 'GB28181' ? ['version'] : ['profiles']),
      ...(role === 'GB_LOWER' ? ['lowerId'] : []),
    ];
    if (!hasOnly(p, allowedPressureKeys)) {
      return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'pressure 包含当前角色不允许的字段', '/pressure') };
    }
    if (typeof p.peerId !== 'string' || !idPattern.test(p.peerId)) {
      return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', '缺少有效的 peerId', '/pressure/peerId') };
    }
    const scenePeers = peersByScene[sceneId] || [];
    const peer = scenePeers.find((x) => (x.status?.peerId || x.peerId) === p.peerId);
    if (!peer) {
      return { ok: false, response: ds2Err(404, 'NOT_FOUND', `场景 ${sceneId} 中未找到测试端: ${p.peerId}`, '/pressure/peerId') };
    }
    const peerRole = String(peer.active?.role || peer.saved?.role || peer.status?.role || '');
    if ((protocol === 'GB28181' && peerRole.startsWith('ONVIF_')) || (protocol === 'ONVIF' && peerRole.startsWith('GB_'))) {
      return { ok: false, response: ds2Err(422, 'ROLE_MISMATCH', `${protocol} 压测不能指向 ${peerRole} 对端`, '/pressure/peerId') };
    }
    if (role === 'GB_LOWER') {
      if (typeof p.lowerId !== 'string' || !idPattern.test(p.lowerId)) {
        return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'GB_LOWER 压测必须指定 lowerId', '/pressure/lowerId') };
      }
      const lower = scenePeers.find((x) => (x.status?.peerId || x.peerId) === p.lowerId);
      if (!lower) {
        return { ok: false, response: ds2Err(404, 'NOT_FOUND', `场景 ${sceneId} 中未找到下级测试端: ${p.lowerId}`, '/pressure/lowerId') };
      }
    }
    if (p.version !== undefined && !['2011', '2016', '2022'].includes(p.version)) {
      return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'GB28181 version 须为 2011 / 2016 / 2022', '/pressure/version') };
    }
    if (p.profiles !== undefined && (!Array.isArray(p.profiles) || p.profiles.length === 0 || p.profiles.some((x: unknown) => !['S', 'T', 'G', 'M'].includes(String(x))))) {
      return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'ONVIF profiles 须为 S / T / G / M 非空数组', '/pressure/profiles') };
    }

    const load = p.load;
    if (!load || typeof load !== 'object' || Array.isArray(load)) {
      return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', '缺少 load 配置', '/pressure/load') };
    }
    if (load.mode === 'PASSIVE') {
      if (!hasOnly(load, ['mode', 'durationSeconds']) || !isPosInt(load.durationSeconds)) {
        return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'PASSIVE 负载仅允许 mode 与正整数 durationSeconds', '/pressure/load') };
      }
      if (role === 'GB_UPPER' || role === 'ONVIF_CLIENT') {
        return { ok: false, response: ds2Err(422, 'ROLE_MISMATCH', `${role} 仅支持 ACTIVE 主动发起模式`, '/pressure/load/mode') };
      }
    } else if (load.mode === 'ACTIVE') {
      if (role === 'ONVIF_DEVICE') {
        return { ok: false, response: ds2Err(422, 'ROLE_MISMATCH', 'ONVIF_DEVICE 压测仅支持 PASSIVE 被动统计模式', '/pressure/load/mode') };
      }
      const allowedActions: Record<string, string[]> = {
        GB_DEVICE: ['REGISTER', 'HEARTBEAT', 'POSITION', 'ALARM', 'RECONNECT'],
        GB_LOWER: ['REGISTER', 'HEARTBEAT', 'POSITION', 'ALARM', 'RECONNECT'],
        GB_UPPER: ['QUERY', 'LIVE', 'STOP'],
        ONVIF_CLIENT: ['ACCESS', 'QUERY', 'LIVE', 'STOP'],
      };
      if (
        !hasOnly(load, ['mode', 'action', 'concurrency', 'ratePerSecond', 'durationSeconds', 'intervalSeconds']) ||
        !allowedActions[role]?.includes(load.action) ||
        !isPosInt(load.concurrency) ||
        !isPosInt(load.ratePerSecond) ||
        !isPosInt(load.durationSeconds) ||
        (load.intervalSeconds !== undefined && !isPosInt(load.intervalSeconds))
      ) {
        return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'ACTIVE 负载参数或 action 不符合角色契约', '/pressure/load') };
      }
    } else {
      return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'load.mode 须为 ACTIVE 或 PASSIVE', '/pressure/load/mode') };
    }

    const devSpec = p.devices;
    if (!devSpec || typeof devSpec !== 'object' || Array.isArray(devSpec)) {
      return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', '缺少 devices 配置', '/pressure/devices') };
    }
    const issues: Array<{
      code: string;
      message: string;
      phase: string;
      retryable: boolean;
      next: string;
      field?: string;
      target?: { kind: string; id: string; sceneId?: string };
      changes?: Array<{ path: string; after?: string; owner?: { kind: string; id: string; sceneId?: string } }>;
    }> = [];
    const peerSource = String(peer.active?.source || peer.saved?.source || peer.status?.source || 'LOCAL');
    const peerState = String(peer.status?.state || '');
    if (peerSource === 'LOCAL' && peerState && peerState !== 'READY' && peerState !== 'RUNNING') {
      const peerName = String(peer.active?.name || peer.saved?.name || p.peerId);
      issues.push({
        code: 'PRECONDITION',
        message: `本地测试端 ${peerName} (${p.peerId}) 当前状态为 ${peerState}，尚未启动就绪`,
        phase: 'VALIDATE',
        retryable: false,
        next: `请先在“测试端”页面启动 ${p.peerId}，待状态变为 READY 后再重新预览`,
        field: '/pressure/peerId',
        target: { kind: 'PEER', id: p.peerId, sceneId },
      });
    }
    if (role === 'GB_LOWER' && typeof p.lowerId === 'string') {
      const lower = scenePeers.find((x) => (x.status?.peerId || x.peerId) === p.lowerId);
      const lowerSource = String(lower?.active?.source || lower?.saved?.source || lower?.status?.source || 'LOCAL');
      const lowerState = String(lower?.status?.state || '');
      if (lower && lowerSource === 'LOCAL' && lowerState && lowerState !== 'READY' && lowerState !== 'RUNNING') {
        const lowerName = String(lower.active?.name || lower.saved?.name || p.lowerId);
        issues.push({
          code: 'PRECONDITION',
          message: `本地下级测试端 ${lowerName} (${p.lowerId}) 当前状态为 ${lowerState}，尚未启动就绪`,
          phase: 'VALIDATE',
          retryable: false,
          next: `请先在“测试端”页面启动 ${p.lowerId}，待状态变为 READY 后再重新预览`,
          field: '/pressure/lowerId',
          target: { kind: 'PEER', id: p.lowerId, sceneId },
        });
      }
    }
    const warnings: string[] = [];
    const targets: Array<{ kind: string; id: string; sceneId?: string }> = [];
    const affected: Array<{ kind: string; id: string; sceneId?: string; deviceId?: string }> = [];
    const sessions: string[] = [];
    const allocations: Array<Record<string, unknown>> = [];
    const resolvedDeviceIds: string[] = [];
    let plannedCount = 0;

    if (devSpec.source === 'TEMPORARY') {
      if (!hasOnly(devSpec, ['source', 'generation', 'identityPolicy'])) {
        return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'TEMPORARY devices 包含非法字段', '/pressure/devices') };
      }
      const policy = devSpec.identityPolicy ?? 'FIXED';
      if (!['FIXED', 'FRESH'].includes(policy)) {
        return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'identityPolicy 须为 FIXED 或 FRESH', '/pressure/devices/identityPolicy') };
      }
      const gen = devSpec.generation;
      if (!gen || typeof gen !== 'object' || !hasOnly(gen, ['rule', 'populations', 'links'])) {
        return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', '缺少有效的 generation 配置', '/pressure/devices/generation') };
      }
      const rule = gen.rule;
      if (
        !rule ||
        typeof rule !== 'object' ||
        !hasOnly(rule, ['startGbId', 'increment', 'prefix', 'seed']) ||
        !isPosInt(rule.increment) ||
        typeof rule.prefix !== 'string' ||
        !rule.prefix.trim() ||
        typeof rule.seed !== 'string' ||
        !idPattern.test(rule.seed) ||
        (rule.startGbId !== undefined && (typeof rule.startGbId !== 'string' || !gbPattern.test(rule.startGbId)))
      ) {
        return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'generation.rule 参数不符合契约', '/pressure/devices/generation/rule') };
      }
      if (!Array.isArray(gen.populations) || gen.populations.length === 0) {
        return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'generation.populations 至少包含一项', '/pressure/devices/generation/populations') };
      }
      const existingGbOwners = new Map<string, { sceneId: string; deviceId: string }>();
      for (const [sid, list] of Object.entries(devicesByScene)) {
        for (const d of list) {
          const id = (d.active?.identity as Record<string, unknown> | undefined)?.gbId;
          const devId = String(d.status?.deviceId || d.deviceId || '');
          if (typeof id === 'string' && devId && !existingGbOwners.has(id)) {
            existingGbOwners.set(id, { sceneId: sid, deviceId: devId });
          }
        }
      }
      const seenBatchGbIds = new Map<string, number>();
      const startGb = rule.startGbId || '34020000001320000001';
      const seedKey = policy === 'FRESH' ? `${rule.seed}-fresh-${Date.now().toString(36)}` : rule.seed;
      let ord = 0;
      for (const pop of gen.populations) {
        if (!pop || typeof pop !== 'object' || !isPosInt(pop.count) || typeof pop.templateId !== 'string') {
          return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'population 须包含有效 templateId 与正整数 count', '/pressure/devices/generation/populations') };
        }
        const tpl = templates.find((t) => t.templateId === pop.templateId);
        if (!tpl) {
          issues.push({
            code: 'NOT_FOUND',
            message: `未找到模板: ${pop.templateId}`,
            phase: 'VALIDATE',
            retryable: false,
            next: '请选择有效设备模板',
            field: '/pressure/devices/generation/populations',
          });
          continue;
        }
        const chCount = Number(tpl.value?.channelCount || 1);
        for (let i = 0; i < pop.count; i++) {
          ord += 1;
          const gbId = addBigIntGbId(startGb, (ord - 1) * rule.increment);
          const itemIssues: Array<{
            code: string;
            message: string;
            phase: string;
            retryable: boolean;
            next: string;
            field?: string;
            changes?: Array<{ path: string; after?: string; owner?: { kind: string; id: string; sceneId?: string } }>;
          }> = [];
          const existingOwner = existingGbOwners.get(gbId);
          if (existingOwner) {
            const issue = {
              code: 'RESOURCE_CONFLICT',
              message: `固定身份冲突（gbId=${gbId}）：已由场景 ${existingOwner.sceneId} 设备 ${existingOwner.deviceId} 占用`,
              phase: 'VALIDATE',
              retryable: false,
              next: '调整起始国标编码、种子或释放占用设备后重新预览',
              field: '/pressure/devices/generation/rule/startGbId',
              changes: [
                {
                  path: `/allocations/${ord - 1}/identity/gbId`,
                  after: gbId,
                  owner: { kind: 'DEVICE', sceneId: existingOwner.sceneId, id: existingOwner.deviceId },
                },
              ],
            };
            itemIssues.push(issue);
            issues.push(issue);
          } else {
            const prevOrd = seenBatchGbIds.get(gbId);
            if (prevOrd !== undefined) {
              const issue = {
                code: 'RESOURCE_CONFLICT',
                message: `批次内国标编码重复（gbId=${gbId}）：与序号 #${prevOrd} 冲突`,
                phase: 'VALIDATE',
                retryable: false,
                next: '调整起始国标编码或递增步长后重新预览',
                field: '/pressure/devices/generation/rule/startGbId',
                changes: [{ path: `/allocations/${ord - 1}/identity/gbId`, after: gbId }],
              };
              itemIssues.push(issue);
              issues.push(issue);
            } else {
              seenBatchGbIds.set(gbId, ord);
            }
          }
          if (allocations.length < 20) {
            allocations.push({
              ordinal: ord,
              identity: {
                manufacturer: 'DeviceSimulator',
                model: String(tpl.value?.kind || 'IPC'),
                serial: `DS-${seedKey.slice(0, 12)}-${String(ord).padStart(4, '0')}`.replace(/[^A-Za-z0-9_.:-]/g, '-'),
                mac: formatMockMac(ord),
                hardware: 'V2',
                firmware: '2.0.0',
                gbId,
                onvifUuid: formatMockUuid(seedKey, ord),
              },
              channelCodes: Array.from({ length: Math.min(chCount, 4) }, (_, ci) => addBigIntGbId('34020000001310000001', (ord - 1) * 16 + ci)),
              network: { mode: 'SHARED_IP', bindIp: '127.0.0.1' },
              issues: itemIssues,
            });
          }
        }
      }
      plannedCount = ord;
      targets.push({ kind: 'PEER', id: p.peerId, sceneId });
      if (policy === 'FRESH') warnings.push('外部平台可能新增正式档案');
    } else if (devSpec.source === 'EXISTING') {
      if (!hasOnly(devSpec, ['source', 'selection']) || !devSpec.selection || typeof devSpec.selection !== 'object') {
        return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'EXISTING devices 须包含 selection', '/pressure/devices/selection') };
      }
      const sel = devSpec.selection as Record<string, any>;
      const hasDev = Array.isArray(sel.deviceIds);
      const hasGrp = Array.isArray(sel.groupIds);
      if ((hasDev === hasGrp) || !hasOnly(sel, hasDev ? ['deviceIds'] : ['groupIds'])) {
        return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'selection 须且仅须提供 deviceIds 或 groupIds 之一', '/pressure/devices/selection') };
      }
      const sceneDevs = devicesByScene[sceneId] || [];
      const seen = new Set<string>();
      if (hasDev) {
        if (sel.deviceIds.length === 0) {
          return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'selection.deviceIds 不能为空', '/pressure/devices/selection/deviceIds') };
        }
        for (const id of sel.deviceIds) {
          if (typeof id !== 'string' || seen.has(id)) {
            return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'selection.deviceIds 须为不重复的字符串数组', '/pressure/devices/selection/deviceIds') };
          }
          if (!sceneDevs.some((d) => d.deviceId === id)) {
            return { ok: false, response: ds2Err(404, 'NOT_FOUND', `场景 ${sceneId} 中未找到设备: ${id}`, '/pressure/devices/selection/deviceIds') };
          }
          seen.add(id);
          resolvedDeviceIds.push(id);
        }
      } else {
        if (sel.groupIds.length === 0) {
          return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'selection.groupIds 不能为空', '/pressure/devices/selection/groupIds') };
        }
        const sceneGroups = groupsByScene[sceneId] || [];
        for (const gid of sel.groupIds) {
          const g = sceneGroups.find((x) => x.groupId === gid);
          if (!g) {
            return { ok: false, response: ds2Err(404, 'NOT_FOUND', `场景 ${sceneId} 中未找到分组: ${gid}`, '/pressure/devices/selection/groupIds') };
          }
          for (const did of g.deviceIds) {
            if (!seen.has(did) && sceneDevs.some((d) => d.deviceId === did)) {
              seen.add(did);
              resolvedDeviceIds.push(did);
            }
          }
        }
      }
      for (const did of resolvedDeviceIds) {
        const dev = sceneDevs.find((d) => d.deviceId === did);
        targets.push({ kind: 'DEVICE', id: did, sceneId });
        for (const u of dev?.status?.uppers || []) {
          affected.push({ kind: 'BINDING', id: u.bindingId, sceneId, deviceId: did });
        }
        if ((dev?.status?.channels || []).some((ch) => (ch.activeStreams || 0) > 0)) {
          sessions.push(`sess-${did}`);
        }
      }
      if (sessions.length > 0) warnings.push('将保持所选设备原有在线会话');
      plannedCount = resolvedDeviceIds.length;
    } else {
      return { ok: false, response: ds2Err(400, 'SCHEMA_INVALID', 'devices.source 须为 TEMPORARY 或 EXISTING', '/pressure/devices/source') };
    }

    return { ok: true, pressure: p, plannedCount, resolvedDeviceIds, targets, affected, sessions, allocations, issues, warnings };
  }

  const transport: DS2Transport = async (req: DS2TransportRequest) => {
    const opId = req.operation.operationId;
    const params = extractParams(req.operation.path, req.url);
    const body = req.bodyText ? JSON.parse(req.bodyText) : undefined;
    requestLog.push({ operationId: opId, method: req.method, url: req.url, headers: { ...req.headers }, body });

    const mode = req.headers['X-DS-Mode'];
    const sceneId = params.sceneId || 'scene-default';

    if (mode === 'PREVIEW' && !['configureSettings', 'applySettings', 'restore', 'deleteBackup', 'startPressure', 'createDevice', 'configureDevice', 'applyDevice', 'copyDevice', 'deleteTemplate', 'applyTemplate', 'deleteDevice', 'injectFault'].includes(opId)) {
      return jsonRes(
        200,
        makePlan(opId, {
          changes: [{ field: 'action', summary: `预览操作 ${opId}` }],
          warnings: opId === 'restore' ? ['覆盖恢复将停止全部活动场景与任务，且当前存在但备份中没有的对象将被移除'] : [],
        }),
      );
    }

    switch (opId) {
      case 'instance':
        return jsonRes(200, instance);
      case 'capabilities':
        return jsonRes(200, {
          protocols: [
            { protocol: 'GB28181', version: '2016', level: 'CONDITIONAL', notes: '注册/心跳/目录/点播/回放/云台/报警/订阅' },
            { protocol: 'GB28181', version: '2022', level: 'CONDITIONAL', notes: 'GB18030 基础适配，扩展项按项验证' },
            { protocol: 'GB28181', version: '2011', level: 'UNVERIFIED', notes: '尚未独立互操作验证' },
            { protocol: 'ONVIF', version: 'Profile S', level: 'CONDITIONAL', notes: 'Device/Media1/PTZ/Events/RTSP' },
            { protocol: 'ONVIF', version: 'Profile G', level: 'CONDITIONAL', notes: '模拟录像查询与回放' },
            { protocol: 'ONVIF', version: 'Profile T', level: 'UNSUPPORTED', notes: '未实现 Media2 动作' },
            { protocol: 'ONVIF', version: 'Profile M', level: 'UNVERIFIED', notes: '不支持标准元数据流' },
          ],
        });
      case 'operation':
        return jsonRes(200, operations[params.operationId] || makeOp('unknown', { operationId: params.operationId }));
      case 'operations':
        return jsonRes(200, { items: Object.values(operations).slice(-50) });
      case 'scenes':
        return jsonRes(200, { items: scenes });
      case 'scene': {
        const s = scenes.find((x) => x.sceneId === sceneId);
        return s ? jsonRes(200, s) : jsonRes(404, { error: { code: 'NOT_FOUND', message: '场景不存在' } });
      }
      case 'workspace': {
        const s = scenes.find((x) => x.sceneId === sceneId) || scenes[0];
        const devs = devicesByScene[s.sceneId] || [];
        const running = devs.filter((d) => d.status.power === 'ON' || d.status.power === 'RUNNING').length;
        const alerts =
          s.sceneId === 'scene-default'
            ? [
                {
                  id: 'alert-port-5061',
                  level: 'WARNING',
                  code: 'RESOURCE_CONFLICT',
                  message: 'IPC-001 备用端口 5061 已被「级联测试」场景的 MOB-101 占用',
                  sceneId: 'scene-default',
                  deviceId: 'dev-ipc-001',
                  port: 5061,
                  bindIp: '127.0.0.1',
                  protocol: 'GB28181',
                  ownerSceneId: 'scene-cascade',
                  ownerDeviceId: 'dev-mob-101',
                  ownerName: 'MOB-101 车载单兵',
                },
                {
                  id: 'alert-upper-b',
                  level: 'ERROR',
                  code: 'AUTH_FAILED',
                  message: 'IPC-001 门口枪机 → 外部上级乙 注册被拒绝（401 Unauthorized）',
                  sceneId: 'scene-default',
                  deviceId: 'dev-ipc-001',
                  bindingId: 'bind-ipc-2',
                },
              ]
            : [];
        const ws: DS2Workspace = {
          scene: { ...s, deviceCount: devs.length, peerCount: (peersByScene[s.sceneId] || []).length },
          configured: devs.length,
          running,
          offline: devs.length - running,
          alerts,
          recentOperationIds: Object.keys(operations).slice(-5),
          activeStreams: devs.reduce((a, d) => a + (d.status.activeStreams || 0), 0),
        };
        return jsonRes(200, ws);
      }
      case 'createScene': {
        // Mirror the strict server schema: {name, template?}, additionalProperties=false; autoStart goes via editScene.
        const unknownField = Object.keys(body || {}).find((k) => k !== 'name' && k !== 'template');
        if (unknownField) {
          return jsonRes(400, {
            runId: instance.runId,
            requestId: req.headers['Idempotency-Key'] || 'mock-req',
            at: nowIso(),
            effect: 'NONE',
            error: { code: 'INVALID_INPUT', message: `不允许未知字段 ${unknownField}`, phase: 'VALIDATE', retryable: false, field: `/${unknownField}` },
          });
        }
        if (typeof body?.name !== 'string' || !body.name.trim()) {
          return jsonRes(400, {
            runId: instance.runId,
            requestId: req.headers['Idempotency-Key'] || 'mock-req',
            at: nowIso(),
            effect: 'NONE',
            error: { code: 'INVALID_INPUT', message: '场景名称不能为空白', phase: 'VALIDATE', retryable: false, field: '/name' },
          });
        }
        const tpl = (body?.template || 'EMPTY') as string;
        const VALID_TEMPLATES = new Set(['EMPTY', 'DEMO', 'GB28181', 'ONVIF', 'DUAL', 'NVR', 'CASCADE', 'MOBILE', 'ALARM', 'FAULT', 'LOAD']);
        if (!VALID_TEMPLATES.has(tpl)) {
          return jsonRes(400, {
            runId: instance.runId,
            requestId: req.headers['Idempotency-Key'] || 'mock-req',
            at: nowIso(),
            effect: 'NONE',
            error: { code: 'INVALID_INPUT', message: `不支持的场景模板: ${tpl}`, phase: 'VALIDATE', retryable: false, field: '/template' },
          });
        }
        const id = `scene-${Date.now().toString(36)}-${opSeq}`;
        const makePeer = (peerId: string, name: string, role: string): DS2Peer => ({
          saved: { name, source: 'LOCAL', role },
          active: { name, source: 'LOCAL', role },
          revision: 1,
          activeRevision: 1,
          applyState: 'ACTIVE',
          status: { peerId, sceneId: id, name, source: 'LOCAL', role, state: 'STOPPED', credentialReady: true },
        });
        const newPeers: DS2Peer[] = [];
        const newDevs: DS2Device[] = [];
        const addDualPeers = () => {
          newPeers.push(makePeer(`${id}-gb-upper`, '本地国标上级', 'GB_UPPER'));
          newPeers.push(makePeer(`${id}-onvif-cli`, '本地 ONVIF 客户端', 'ONVIF_CLIENT'));
        };
        switch (tpl) {
          case 'EMPTY':
            break;
          case 'DEMO':
            addDualPeers();
            newDevs.push(makeDevice(`${id}-d1`, id, '示例双协议云台球机', 'PTZ_DOME', { power: 'STOPPED', protocols: ['GB28181', 'ONVIF'] }));
            break;
          case 'GB28181':
            newPeers.push(makePeer(`${id}-gb-upper`, '本地国标上级', 'GB_UPPER'));
            newDevs.push(makeDevice(`${id}-d1`, id, '国标模拟枪机', 'IPC', { power: 'STOPPED', protocols: ['GB28181'] }));
            break;
          case 'ONVIF':
            newPeers.push(makePeer(`${id}-onvif-cli`, '本地 ONVIF 客户端', 'ONVIF_CLIENT'));
            newDevs.push(makeDevice(`${id}-d1`, id, 'ONVIF 模拟枪机', 'IPC', { power: 'STOPPED', protocols: ['ONVIF'], uppers: [] }));
            break;
          case 'DUAL':
            addDualPeers();
            newDevs.push(makeDevice(`${id}-d1`, id, '双协议模拟 IPC', 'IPC', { power: 'STOPPED', protocols: ['GB28181', 'ONVIF'] }));
            break;
          case 'NVR':
            addDualPeers();
            newDevs.push(makeDevice(`${id}-d1`, id, '关联模拟 IPC', 'IPC', { power: 'STOPPED', protocols: ['GB28181', 'ONVIF'] }));
            newDevs.push(makeDevice(`${id}-d2`, id, '混合通道 NVR', 'NVR', { power: 'STOPPED', protocols: ['GB28181', 'ONVIF'], channelCount: 4 }));
            break;
          case 'CASCADE':
            newPeers.push(makePeer(`${id}-gb-upper`, '本地国标上级', 'GB_UPPER'));
            newPeers.push(makePeer(`${id}-gb-lower`, '本地模拟下级', 'GB_LOWER'));
            newDevs.push(makeDevice(`${id}-d1`, id, '下级国标 IPC', 'IPC', { power: 'STOPPED', protocols: ['GB28181'], uppers: [] }));
            break;
          case 'MOBILE':
            addDualPeers();
            newDevs.push(makeDevice(`${id}-d1`, id, '移动轨迹终端', 'MOBILE', { power: 'STOPPED', protocols: ['GB28181', 'ONVIF'] }));
            break;
          case 'ALARM':
            addDualPeers();
            newDevs.push(makeDevice(`${id}-d1`, id, '报警模拟 IPC', 'IPC', { power: 'STOPPED', protocols: ['GB28181', 'ONVIF'] }));
            break;
          case 'FAULT':
            addDualPeers();
            newDevs.push(makeDevice(`${id}-d1`, id, '故障模拟 IPC', 'IPC', { power: 'STOPPED', protocols: ['GB28181', 'ONVIF'] }));
            break;
          case 'LOAD':
            newPeers.push(makePeer(`${id}-gb-upper`, '压测本地上级', 'GB_UPPER'));
            break;
        }
        const created: DS2Scene = {
          sceneId: id,
          name: body.name,
          revision: 1,
          autoStart: false,
          demo: tpl === 'DEMO',
          state: 'STOPPED',
          deviceCount: newDevs.length,
          peerCount: newPeers.length,
          templateId: tpl,
        };
        scenes.push(created);
        devicesByScene[id] = newDevs;
        groupsByScene[id] = [];
        peersByScene[id] = newPeers;
        labsByScene[id] = [];
        sessionsByScene[id] = [];
        capturesByScene[id] = [];
        eventsByScene[id] = [];
        const op = makeOp('createScene', { sceneId: id, results: [{ target: { kind: 'SCENE', sceneId: id, id } }] });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'runScene': {
        const s = scenes.find((x) => x.sceneId === sceneId);
        if (!s) return jsonRes(404, { runId: instance.runId, effect: 'NONE', error: { code: 'NOT_FOUND', message: '场景不存在' } });
        if (req.headers['If-Match'] !== `"${s.revision}"`) {
          return jsonRes(412, { runId: instance.runId, effect: 'NONE', error: { code: 'STALE_REVISION', message: '版本已变化', currentRevision: s.revision } });
        }
        if (mode !== 'EXECUTE' || !req.headers['X-DS-Plan'] || !plans[req.headers['X-DS-Plan']]) {
          return jsonRes(428, { runId: instance.runId, effect: 'NONE', error: { code: 'PLAN_REQUIRED', message: '启停场景须先预览并传入 X-DS-Plan' } });
        }
        const action = body?.action;
        if (action !== 'START' && action !== 'STOP') {
          return jsonRes(400, { runId: instance.runId, effect: 'NONE', error: { code: 'INVALID_INPUT', message: 'action 须为 START 或 STOP', field: '/action' } });
        }
        s.state = action === 'START' ? 'RUNNING' : 'STOPPED';
        const op = makeOp('runScene', { sceneId: s.sceneId, results: [{ target: { kind: 'SCENE', sceneId: s.sceneId, id: s.sceneId } }] });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'editScene': {
        const s = scenes.find((x) => x.sceneId === sceneId);
        if (!s) return jsonRes(404, { runId: instance.runId, effect: 'NONE', error: { code: 'NOT_FOUND', message: '场景不存在' } });
        if (req.headers['If-Match'] !== `"${s.revision}"`) {
          return jsonRes(412, { runId: instance.runId, effect: 'NONE', error: { code: 'STALE_REVISION', message: '版本已变化', currentRevision: s.revision } });
        }
        if (typeof body?.name === 'string') s.name = body.name;
        if (typeof body?.autoStart === 'boolean') s.autoStart = body.autoStart;
        s.revision += 1;
        const op = makeOp('editScene', { sceneId: s.sceneId, results: [{ target: { kind: 'SCENE', sceneId: s.sceneId, id: s.sceneId } }] });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'copyScene': {
        const src = scenes.find((x) => x.sceneId === sceneId);
        const id = `scene-copy-${Date.now().toString(36)}`;
        const copiedDevs = (devicesByScene[sceneId] || []).map((d, idx) =>
          makeDevice(`${d.deviceId}-copy-${idx}`, id, d.saved.name, d.saved.kind as 'IPC' | 'PTZ_DOME' | 'MOBILE' | 'NVR', {
            power: 'STOPPED',
            port: body?.identity === 'PRESERVE' ? (d.saved.network?.sipPort as number) : 5100 + idx * 2,
          }),
        );
        scenes.push({
          sceneId: id,
          name: body?.name || `${src?.name || '场景'} 副本`,
          revision: 1,
          autoStart: false,
          demo: false,
          state: 'STOPPED',
          deviceCount: copiedDevs.length,
          peerCount: (peersByScene[sceneId] || []).length,
        });
        devicesByScene[id] = copiedDevs;
        groupsByScene[id] = [];
        peersByScene[id] = structuredClone(peersByScene[sceneId] || []);
        labsByScene[id] = [];
        sessionsByScene[id] = [];
        capturesByScene[id] = [];
        eventsByScene[id] = [];
        const op = makeOp('copyScene', { sceneId: id, results: [{ target: { kind: 'SCENE', sceneId: id, id } }] });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'demo': {
        let demoScene = scenes.find((s) => s.demo);
        if (!demoScene) {
          demoScene = {
            sceneId: 'scene-demo',
            name: '快速体验环境',
            revision: 1,
            autoStart: false,
            demo: true,
            state: 'RUNNING',
            deviceCount: 1,
            peerCount: 1,
          };
          scenes.push(demoScene);
          devicesByScene['scene-demo'] = [makeDevice('dev-demo-1', 'scene-demo', '体验 IPC-01', 'PTZ_DOME', { port: 5090 })];
          peersByScene['scene-demo'] = [
            {
              peerId: 'peer-demo-upper',
              sceneId: 'scene-demo',
              revision: 1,
              activeRevision: 1,
              applyState: 'ACTIVE',
              saved: { name: '体验本地测试上级', source: 'LOCAL', role: body?.protocol === 'ONVIF' ? 'ONVIF_CLIENT' : 'GB_UPPER' },
              active: { name: '体验本地测试上级', source: 'LOCAL', role: body?.protocol === 'ONVIF' ? 'ONVIF_CLIENT' : 'GB_UPPER' },
              status: { state: 'RUNNING' },
            },
          ];
          labsByScene['scene-demo'] = [];
          sessionsByScene['scene-demo'] = [];
          capturesByScene['scene-demo'] = [];
          eventsByScene['scene-demo'] = [];
        }
        const lab: DS2Lab = {
          labId: `lab-demo-${Date.now().toString(36)}`,
          sceneId: 'scene-demo',
          viewId: body?.viewId || 'view-web',
          pair: {
            protocol: body?.protocol || 'GB28181',
            initiator: { kind: 'PEER', id: 'peer-demo-upper', name: '体验本地测试上级' },
            responder: { kind: 'DEVICE', id: 'dev-demo-1', name: '体验 IPC-01' },
            channelId: 'ch-dev-demo-1-01',
          },
          openedAt: nowIso(),
          sessionIds: [],
          activeFaultIds: [],
          captureIds: [],
          externalView: {},
        };
        labsByScene['scene-demo'].push(lab);
        const op = makeOp('demo', { sceneId: 'scene-demo', labId: lab.labId, deviceId: 'dev-demo-1' });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'devices':
        return jsonRes(200, { items: structuredClone(devicesByScene[sceneId] || []) });
      case 'device': {
        const d = (devicesByScene[sceneId] || []).find((x) => (x.status?.deviceId || x.deviceId) === params.deviceId);
        return d ? jsonRes(200, structuredClone(d)) : jsonRes(404, { error: { code: 'NOT_FOUND', message: '设备不存在' } });
      }
      case 'createDevice': {
        // Strict mirror of DS2CreateDevice (openapi.json) + DeviceService.requiresPreviewForCreate.
        const CREATE_KEYS = new Set(['templateId', 'templateRevision', 'overrides', 'channelCount', 'startNow']);
        const OVERRIDE_KEYS = new Set([
          'name', 'kind', 'identity', 'network', 'protocols', 'uppers', 'profiles', 'channels',
          'media', 'archive', 'clock', 'alarmRules', 'faultRules', 'track', 'groupIds', 'autoStart', 'onvifCredentialRef',
        ]);
        const UPPER_KEYS = new Set(['peerId', 'gbId', 'grants', 'credentialRef', 'version', 'expiresSeconds', 'heartbeatSeconds', 'reconnect', 'transport', 'realm']);
        const NETWORK_KEYS = new Set(['mode', 'bindIp', 'listenerId', 'advertisedIp', 'sipPort', 'soapPort', 'rtspPort', 'discoveryPort', 'transport']);
        const b = (body && typeof body === 'object' ? body : {}) as Record<string, unknown>;
        const badTop = Object.keys(b).find((k) => !CREATE_KEYS.has(k));
        if (badTop) return ds2Err(400, 'SCHEMA_INVALID', `不允许未知字段 ${badTop}`, `/${badTop}`);
        if (typeof b.templateId !== 'string' || !b.templateId.trim()) {
          return ds2Err(400, 'SCHEMA_INVALID', '缺少必填字段 templateId', '/templateId');
        }
        const tpl = templates.find((t) => t.templateId === b.templateId);
        if (!tpl) return ds2Err(404, 'NOT_FOUND', `未找到模板: ${b.templateId}`, '/templateId');
        if (tpl.value?.type !== 'DEVICE') return ds2Err(400, 'INVALID_INPUT', 'createDevice 必须引用 DEVICE 类型模板', '/templateId');

        const ovRaw = b.overrides;
        if (ovRaw !== undefined) {
          if (!ovRaw || typeof ovRaw !== 'object' || Array.isArray(ovRaw)) {
            return ds2Err(400, 'SCHEMA_INVALID', 'overrides 必须是对象', '/overrides');
          }
          const ovKeys = Object.keys(ovRaw as Record<string, unknown>);
          if (ovKeys.length === 0) return ds2Err(400, 'SCHEMA_INVALID', 'overrides 至少包含一个字段', '/overrides');
          const badOv = ovKeys.find((k) => !OVERRIDE_KEYS.has(k));
          if (badOv) return ds2Err(400, 'SCHEMA_INVALID', `overrides 不允许未知字段 ${badOv}`, `/overrides/${badOv}`);
        }
        const ov = (ovRaw || {}) as Record<string, unknown>;
        const tplVal = (tpl.value || {}) as Record<string, unknown>;
        const tplDefs = (tplVal.defaults || {}) as Record<string, unknown>;

        const effKind = ov.kind !== undefined ? ov.kind : tplVal.kind || 'IPC';
        if (effKind !== 'IPC' && effKind !== 'NVR') {
          return ds2Err(400, 'SCHEMA_INVALID', `kind 仅允许 IPC 或 NVR，收到 ${String(effKind)}`, '/overrides/kind');
        }
        if (ov.name !== undefined && (typeof ov.name !== 'string' || !ov.name.trim())) {
          return ds2Err(400, 'INVALID_INPUT', '设备名称不能为空白', '/overrides/name');
        }
        const effProtocols = ov.protocols !== undefined ? ov.protocols : tplDefs.protocols || ['GB28181', 'ONVIF'];
        if (
          !Array.isArray(effProtocols) ||
          effProtocols.length === 0 ||
          new Set(effProtocols).size !== effProtocols.length ||
          effProtocols.some((p) => p !== 'GB28181' && p !== 'ONVIF')
        ) {
          return ds2Err(400, 'INVALID_INPUT', 'protocols 必须为 GB28181/ONVIF 的非空去重数组', '/overrides/protocols');
        }
        const hasGb = effProtocols.includes('GB28181');
        const hasOnvif = effProtocols.includes('ONVIF');
        const effProfiles = ov.profiles !== undefined ? ov.profiles : tplDefs.profiles || [];
        if (
          !Array.isArray(effProfiles) ||
          effProfiles.some((p) => !['S', 'T', 'G', 'M'].includes(String(p))) ||
          (hasOnvif && effProfiles.length === 0)
        ) {
          return ds2Err(400, 'INVALID_INPUT', '启用 ONVIF 时 profiles 必须为 S/T/G/M 的非空数组', '/overrides/profiles');
        }

        const issues: Array<{ code: string; message: string; field: string }> = [];
        let effUppers: Array<Record<string, unknown>> = [];
        if (ov.uppers !== undefined) {
          if (!Array.isArray(ov.uppers)) return ds2Err(400, 'SCHEMA_INVALID', 'uppers 必须是数组', '/overrides/uppers');
          if (!hasGb && ov.uppers.length > 0) return ds2Err(400, 'INVALID_INPUT', '禁用国标时 uppers 必须为空', '/overrides/uppers');
          const seen = new Set<string>();
          for (let i = 0; i < ov.uppers.length; i++) {
            const up = ov.uppers[i] as Record<string, unknown>;
            if (!up || typeof up !== 'object' || typeof up.peerId !== 'string' || !up.peerId.trim()) {
              return ds2Err(400, 'SCHEMA_INVALID', 'uppers[].peerId 必填', `/overrides/uppers/${i}/peerId`);
            }
            const badUp = Object.keys(up).find((k) => !UPPER_KEYS.has(k));
            if (badUp) return ds2Err(400, 'SCHEMA_INVALID', `uppers 不允许未知字段 ${badUp}`, `/overrides/uppers/${i}/${badUp}`);
            if (up.version !== undefined && !['2011', '2016', '2022'].includes(String(up.version))) {
              return ds2Err(400, 'SCHEMA_INVALID', `不支持的国标版本 ${String(up.version)}`, `/overrides/uppers/${i}/version`);
            }
            if (seen.has(up.peerId)) return ds2Err(400, 'INVALID_INPUT', `重复的 peerId: ${up.peerId}`, `/overrides/uppers/${i}/peerId`);
            seen.add(up.peerId);
            effUppers.push(up);
          }
        }

        let effNetwork: Record<string, unknown> = { mode: 'SHARED_IP', bindIp: '127.0.0.1' };
        if (ov.network !== undefined) {
          const net = ov.network as Record<string, unknown>;
          if (!net || typeof net !== 'object' || Array.isArray(net)) {
            return ds2Err(400, 'SCHEMA_INVALID', 'network 必须是对象', '/overrides/network');
          }
          const badNet = Object.keys(net).find((k) => !NETWORK_KEYS.has(k));
          if (badNet) return ds2Err(400, 'SCHEMA_INVALID', `network 不允许未知字段 ${badNet}`, `/overrides/network/${badNet}`);
          if (!['SHARED_IP', 'DEDICATED_IP', 'SHARED_LISTENER'].includes(String(net.mode))) {
            return ds2Err(400, 'SCHEMA_INVALID', 'network.mode 无效', '/overrides/network/mode');
          }
          if (net.mode === 'DEDICATED_IP' && (typeof net.bindIp !== 'string' || !net.bindIp.trim())) {
            issues.push({ code: 'INVALID_INPUT', message: 'DEDICATED_IP 必须提供 bindIp', field: '/overrides/network/bindIp' });
          }
          if (net.mode === 'SHARED_LISTENER' && (typeof net.listenerId !== 'string' || !net.listenerId.trim())) {
            issues.push({ code: 'INVALID_INPUT', message: 'SHARED_LISTENER 必须提供 listenerId', field: '/overrides/network/listenerId' });
          }
          effNetwork = { ...net };
        }

        if (mode === 'PREVIEW') {
          return jsonRes(200, makePlan('createDevice', { executable: issues.length === 0, issues }));
        }
        if (mode !== 'EXECUTE') {
          return ds2Err(428, 'PLAN_REQUIRED', '该操作必须显式传入 X-DS-Mode: EXECUTE', '/X-DS-Mode');
        }
        const needsPlan = !tpl.builtIn || ov.identity !== undefined || ov.network !== undefined || ov.uppers !== undefined || ov.channels !== undefined;
        if (needsPlan) {
          const planId = req.headers['X-DS-Plan'];
          const plan = planId ? plans[planId] : undefined;
          if (!plan || plan.action !== 'createDevice' || !plan.executable) {
            return ds2Err(428, 'PLAN_REQUIRED', '自定义模板或显式 identity/network/uppers/channels 需要先执行 PREVIEW 并传入 X-DS-Plan', '/X-DS-Plan');
          }
        }
        if (issues.length > 0) {
          return ds2Err(400, issues[0].code, issues[0].message, issues[0].field);
        }

        const list = (devicesByScene[sceneId] ||= []);
        const deviceId = `D${list.length + 1}`;
        const startNow = b.startNow !== false;
        const chCount = typeof b.channelCount === 'number' ? b.channelCount : Number(tplVal.channelCount || 1);
        const tplChannels = Array.isArray(tplDefs.channels) ? (tplDefs.channels as Array<Record<string, unknown>>) : [];
        const channelsCfg = Array.from({ length: Math.max(1, chCount) }, (_, idx) => {
          const base = tplChannels[idx] ? structuredClone(tplChannels[idx]) : {
            channelId: `C${idx + 1}`,
            name: chCount === 1 ? '主通道' : `通道 ${idx + 1}`,
            enabled: true,
            source: { type: 'BUILTIN' },
            capabilities: ['AUDIO', 'EVENTS', 'REPLAY'],
          };
          return base;
        });
        const channelsState = channelsCfg.map((c) => ({
          channelId: String(c.channelId),
          name: String(c.name || c.channelId),
          source: (c.source && typeof c.source === 'object' ? String((c.source as Record<string, unknown>).type || 'BUILTIN') : String(c.source || 'BUILTIN')),
          online: startNow,
          capabilities: Array.isArray(c.capabilities) ? c.capabilities.map(String) : [],
          activeStreams: 0,
          recording: false,
        }));
        const name = typeof ov.name === 'string' && ov.name.trim() ? ov.name.trim() : `${tpl.name}-${deviceId}`;
        const config = {
          name,
          kind: effKind,
          identity: {
            manufacturer: 'DeviceSimulator',
            model: effKind,
            serial: `SN-${deviceId}`,
            mac: '02:11:22:33:44:55',
            ...(hasGb ? { gbId: addBigIntGbId('34020000001320000001', list.length) } : {}),
            ...(hasOnvif ? { onvifUuid: `urn:uuid:00000000-0000-4000-8000-${deviceId.padStart(12, '0')}` } : {}),
          },
          network: effNetwork,
          protocols: effProtocols,
          uppers: effUppers as unknown as DS2Device['saved']['uppers'],
          profiles: effProfiles as string[],
          channels: channelsCfg as unknown as DS2Device['saved']['channels'],
          media: structuredClone((tplDefs.media || settings.active.media || {}) as Record<string, unknown>),
          archive: structuredClone((tplDefs.archive || { enabled: true, capacityBytes: 1073741824, health: 'HEALTHY', windows: [], gaps: [] }) as Record<string, unknown>),
          clock: structuredClone((tplDefs.clock || { offsetMs: 0, timeZone: 'UTC' }) as Record<string, unknown>),
          alarmRules: [],
          faultRules: [],
          groupIds: [],
          autoStart: false,
        };
        const created: DS2Device = {
          saved: structuredClone(config),
          active: structuredClone(config),
          revision: 1,
          activeRevision: 1,
          applyState: 'ACTIVE',
          status: {
            deviceId,
            sceneId,
            generation: startNow ? 1 : 0,
            name,
            kind: effKind,
            power: startNow ? 'ON' : 'OFF',
            network: 'UP',
            gb: hasGb ? (startNow ? 'READY' : 'STOPPED') : 'STOPPED',
            onvif: hasOnvif ? (startNow ? 'READY' : 'STOPPED') : 'STOPPED',
            bindings: effUppers.map((u, idx) => ({
              bindingId: `B-${deviceId}-${idx + 1}`,
              peerId: String(u.peerId),
              state: startNow ? 'REGISTERED' : 'IDLE',
            })),
            channels: channelsState,
          },
        };
        list.push(created);
        const sc = scenes.find((s) => s.sceneId === sceneId);
        if (sc) sc.deviceCount = list.length;
        const op = makeOp('createDevice', {
          sceneId,
          deviceId,
          results: [{ state: 'SUCCEEDED', effect: startNow ? 'APPLIED' : 'SAVED', target: { kind: 'DEVICE', id: deviceId, sceneId } }],
        });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'configureDevice': {
        const CFG_KEYS = new Set(['patch', 'apply']);
        const PATCH_KEYS = new Set([
          'name', 'network', 'protocols', 'uppers', 'profiles', 'channels',
          'media', 'archive', 'clock', 'alarmRules', 'faultRules', 'track', 'groupIds', 'autoStart', 'onvifCredentialRef',
        ]);
        const b = (body && typeof body === 'object' ? body : {}) as Record<string, unknown>;
        const badTop = Object.keys(b).find((k) => !CFG_KEYS.has(k));
        if (badTop) return ds2Err(400, 'INVALID_INPUT', `不允许未知字段 ${badTop}`, `/${badTop}`);
        if (!b.patch || typeof b.patch !== 'object' || Array.isArray(b.patch) || Object.keys(b.patch).length === 0) {
          return ds2Err(400, 'INVALID_INPUT', 'patch 必须为非空对象', '/patch');
        }
        if (!['NOW', 'LATER'].includes(String(b.apply))) {
          return ds2Err(400, 'INVALID_INPUT', 'apply 必须是 NOW 或 LATER', '/apply');
        }
        const patch = b.patch as Record<string, unknown>;
        const badPatch = Object.keys(patch).find((k) => !PATCH_KEYS.has(k));
        if (badPatch) return ds2Err(400, 'INVALID_INPUT', `patch 不允许未知字段 ${badPatch}`, `/patch/${badPatch}`);
        const d = (devicesByScene[sceneId] || []).find((x) => (x.status?.deviceId || x.deviceId) === params.deviceId);
        if (!d) return ds2Err(404, 'NOT_FOUND', `未找到设备: ${params.deviceId}`);
        if (!req.headers['If-Match']) return ds2Err(400, 'INVALID_INPUT', '缺少必填请求头 If-Match', '/If-Match');
        if (req.headers['If-Match'] !== `"${d.revision}"`) {
          const savedCfg = (d.saved || {}) as Record<string, unknown>;
          const changes = Object.entries(patch)
            .filter(([k, v]) => JSON.stringify(savedCfg[k]) !== JSON.stringify(v))
            .map(([k, v]) => {
              const redact = /password|secret|token|authorization|credential|contentbase64/i.test(k);
              const fmt = (val: unknown) => {
                if (val === undefined || val === null) return undefined;
                if (redact) return '***';
                const s = typeof val === 'string' ? val : JSON.stringify(val);
                return s.length > 120 ? `${s.slice(0, 120)}...` : s;
              };
              const before = fmt(savedCfg[k]);
              const after = fmt(v);
              return { path: `/${k}`, ...(before !== undefined ? { before } : {}), ...(after !== undefined ? { after } : {}) };
            });
          return jsonRes(412, {
            runId: instance.runId,
            effect: 'NONE',
            error: {
              code: 'STALE_REVISION',
              message: '配置已被其他入口修改',
              phase: 'VALIDATE',
              retryable: false,
              next: '重新读取最新配置、合并差异后换新键提交',
              currentRevision: d.revision,
              changes,
            },
          });
        }
        if (patch.network && typeof patch.network === 'object' && 'onvifPort' in (patch.network as Record<string, unknown>)) {
          return ds2Err(400, 'INVALID_INPUT', 'network 不允许未知字段 onvifPort（请使用 soapPort）', '/patch/network/onvifPort');
        }
        if (patch.archive && typeof patch.archive === 'object' && 'retentionHours' in (patch.archive as Record<string, unknown>)) {
          return ds2Err(400, 'INVALID_INPUT', 'archive 不允许未知字段 retentionHours', '/patch/archive/retentionHours');
        }
        if (patch.clock && typeof patch.clock === 'object' && 'offsetSeconds' in (patch.clock as Record<string, unknown>)) {
          return ds2Err(400, 'INVALID_INPUT', 'clock 不允许未知字段 offsetSeconds（请使用 offsetMs）', '/patch/clock/offsetSeconds');
        }
        if (patch.profiles !== undefined && !Array.isArray(patch.profiles)) {
          return ds2Err(400, 'INVALID_INPUT', 'profiles 必须是 S/T/G/M 数组', '/patch/profiles');
        }
        if (mode === 'PREVIEW') {
          return jsonRes(200, makePlan('configureDevice', { requiresConfirmation: false }));
        }
        if (mode !== 'EXECUTE' || !req.headers['X-DS-Plan'] || plans[req.headers['X-DS-Plan']]?.action !== 'configureDevice') {
          return ds2Err(428, 'PLAN_REQUIRED', 'configureDevice 必须先 PREVIEW 并携带 X-DS-Plan');
        }
        const mergeObj = (base: unknown, inc: unknown) => ({
          ...(base && typeof base === 'object' ? (base as Record<string, unknown>) : {}),
          ...(inc && typeof inc === 'object' ? (inc as Record<string, unknown>) : {}),
        });
        const nextSaved = structuredClone(d.saved) as Record<string, unknown>;
        for (const [k, v] of Object.entries(patch)) {
          if (k === 'media' || k === 'archive' || k === 'clock') nextSaved[k] = mergeObj(nextSaved[k], v);
          else nextSaved[k] = structuredClone(v);
        }
        d.saved = nextSaved as DS2Device['saved'];
        d.revision += 1;
        if (b.apply === 'LATER') {
          d.applyState = 'PENDING';
        } else {
          d.active = structuredClone(d.saved);
          d.activeRevision = d.revision;
          d.applyState = 'ACTIVE';
        }
        const op = makeOp('configureDevice', { sceneId, deviceId: d.status?.deviceId || d.deviceId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'applyDevice': {
        const b = (body && typeof body === 'object' ? body : {}) as Record<string, unknown>;
        const d = (devicesByScene[sceneId] || []).find((x) => (x.status?.deviceId || x.deviceId) === params.deviceId);
        if (!d) return ds2Err(404, 'NOT_FOUND', `未找到设备: ${params.deviceId}`);
        if (!req.headers['If-Match']) return ds2Err(400, 'INVALID_INPUT', '缺少必填请求头 If-Match', '/If-Match');
        if (req.headers['If-Match'] !== `"${d.revision}"`) {
          return jsonRes(412, { runId: instance.runId, effect: 'NONE', error: { code: 'STALE_REVISION', message: '设备版本已过期', currentRevision: d.revision } });
        }
        if (b.revision !== d.revision || !['APPLY', 'DISCARD'].includes(String(b.action))) {
          return ds2Err(400, 'INVALID_INPUT', 'applyDevice 必须传匹配的 revision 和 action(APPLY|DISCARD)');
        }
        if (mode === 'PREVIEW') {
          return jsonRes(200, makePlan('applyDevice', { requiresConfirmation: false }));
        }
        if (mode !== 'EXECUTE' || !req.headers['X-DS-Plan'] || plans[req.headers['X-DS-Plan']]?.action !== 'applyDevice') {
          return ds2Err(428, 'PLAN_REQUIRED', 'applyDevice 必须先 PREVIEW 并携带 X-DS-Plan');
        }
        if (b.action === 'DISCARD') {
          d.saved = structuredClone(d.active);
        } else {
          d.active = structuredClone(d.saved);
        }
        d.revision += 1;
        d.activeRevision = d.revision;
        d.applyState = 'ACTIVE';
        const op = makeOp('applyDevice', { sceneId, deviceId: params.deviceId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'copyDevice': {
        const list = (devicesByScene[sceneId] ||= []);
        const src = list.find((x) => (x.status?.deviceId || x.deviceId) === params.deviceId);
        if (!src) return ds2Err(404, 'NOT_FOUND', `未找到设备: ${params.deviceId}`);
        if (!req.headers['If-Match']) return ds2Err(400, 'INVALID_INPUT', '缺少必填请求头 If-Match', '/If-Match');
        if (req.headers['If-Match'] !== `"${src.revision}"`) {
          return jsonRes(412, { runId: instance.runId, effect: 'NONE', error: { code: 'STALE_REVISION', message: '设备版本已过期', currentRevision: src.revision } });
        }
        const b = (body && typeof body === 'object' ? body : {}) as Record<string, unknown>;
        if (typeof b.name !== 'string' || !b.name.trim()) return ds2Err(400, 'INVALID_INPUT', 'name 必填', '/name');
        if (mode === 'PREVIEW') {
          return jsonRes(200, makePlan('copyDevice', { requiresConfirmation: false }));
        }
        if (mode !== 'EXECUTE' || !req.headers['X-DS-Plan'] || plans[req.headers['X-DS-Plan']]?.action !== 'copyDevice') {
          return ds2Err(428, 'PLAN_REQUIRED', 'copyDevice 必须先 PREVIEW 并携带 X-DS-Plan');
        }
        const newId = `D${list.length + 1 + opSeq}`;
        const copyCfg = structuredClone(src.saved);
        copyCfg.name = b.name.trim();
        list.push({
          saved: structuredClone(copyCfg),
          active: structuredClone(copyCfg),
          revision: 1,
          activeRevision: 1,
          applyState: 'ACTIVE',
          status: { ...structuredClone(src.status), deviceId: newId, name: copyCfg.name, power: 'OFF', gb: 'STOPPED', onvif: 'STOPPED' },
        });
        const sc = scenes.find((s) => s.sceneId === sceneId);
        if (sc) sc.deviceCount = list.length;
        const op = makeOp('copyDevice', { sceneId, deviceId: newId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'power': {
        const d = (devicesByScene[sceneId] || []).find((x) => (x.status?.deviceId || x.deviceId) === params.deviceId);
        if (d) {
          const contractShape = d.status.power === 'ON' || d.status.power === 'OFF';
          const onVal = contractShape ? 'ON' : 'RUNNING';
          const offVal = contractShape ? 'OFF' : 'STOPPED';
          d.status.power = body?.action === 'STOP' ? offVal : onVal;
          d.status.online = d.status.power === onVal;
        }
        const op = makeOp('power', { sceneId, deviceId: params.deviceId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'deleteDevice': {
        const list = devicesByScene[sceneId] || [];
        const d = list.find((x) => (x.status?.deviceId || x.deviceId) === params.deviceId);
        if (!d) return ds2Err(404, 'NOT_FOUND', `未找到设备: ${params.deviceId}`);
        if (!req.headers['If-Match']) return ds2Err(400, 'INVALID_INPUT', '缺少必填请求头 If-Match', '/If-Match');
        if (req.headers['If-Match'] !== `"${d.revision}"`) {
          return jsonRes(412, { runId: instance.runId, effect: 'NONE', error: { code: 'STALE_REVISION', message: '设备版本已过期', currentRevision: d.revision } });
        }
        if (body?.confirm !== 'DELETE') return ds2Err(400, 'INVALID_INPUT', 'confirm 必须为 DELETE', '/confirm');
        if (mode === 'PREVIEW') {
          return jsonRes(200, makePlan('deleteDevice', { requiresConfirmation: true }));
        }
        if (req.headers['X-DS-Confirm'] && req.headers['X-DS-Confirm'] !== 'YES') {
          return ds2Err(400, 'INVALID_INPUT', 'X-DS-Confirm 仅允许传入 YES', '/X-DS-Confirm');
        }
        if (mode !== 'EXECUTE' || !req.headers['X-DS-Plan'] || !plans[req.headers['X-DS-Plan']] || req.headers['X-DS-Confirm'] !== 'YES') {
          return ds2Err(428, 'PLAN_REQUIRED', '删除设备必须先预览并携带 X-DS-Plan 与 X-DS-Confirm: YES');
        }
        devicesByScene[sceneId] = list.filter((x) => (x.status?.deviceId || x.deviceId) !== params.deviceId);
        const sc = scenes.find((s) => s.sceneId === sceneId);
        if (sc) sc.deviceCount = devicesByScene[sceneId].length;
        const op = makeOp('deleteDevice', { sceneId, deviceId: params.deviceId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'applyTemplate': {
        const APPLY_KEYS = new Set(['templateId', 'templateRevision', 'apply', 'faultScope']);
        const b = (body && typeof body === 'object' ? body : {}) as Record<string, unknown>;
        const bad = Object.keys(b).find((k) => !APPLY_KEYS.has(k));
        if (bad) return ds2Err(400, 'INVALID_INPUT', `不允许未知字段 ${bad}`, `/${bad}`);
        if (typeof b.templateId !== 'string' || !b.templateId || typeof b.templateRevision !== 'number' || !['NOW', 'LATER'].includes(String(b.apply))) {
          return ds2Err(400, 'INVALID_INPUT', 'applyTemplate 缺少必填字段 templateId/templateRevision/apply');
        }
        const d = (devicesByScene[sceneId] || []).find((x) => (x.status?.deviceId || x.deviceId) === params.deviceId);
        if (!d) return ds2Err(404, 'NOT_FOUND', `未找到设备: ${params.deviceId}`);
        if (!req.headers['If-Match']) return ds2Err(400, 'INVALID_INPUT', '缺少必填请求头 If-Match', '/If-Match');
        if (req.headers['If-Match'] !== `"${d.revision}"`) {
          const tpl = templates.find((t) => t.templateId === b.templateId);
          const tplType = String(tpl?.value?.type || '');
          const savedCfg = (d.saved || {}) as Record<string, unknown>;
          const changes: Array<{ path: string; before?: string; after?: string }> = [];
          if (tpl && tplType === 'TRACK' && tpl.value?.track) {
            const nextStr = JSON.stringify(tpl.value.track);
            const curStr = JSON.stringify(savedCfg.track);
            if (curStr !== nextStr) {
              changes.push({
                path: '/track',
                ...(savedCfg.track !== undefined ? { before: curStr.slice(0, 120) } : {}),
                after: nextStr.slice(0, 120),
              });
            }
          } else if (tpl && tplType === 'FAULT' && tpl.value?.fault && b.faultScope) {
            const curRules = Array.isArray(savedCfg.faultRules) ? savedCfg.faultRules : [];
            const nextRules = [...curRules, { target: b.faultScope, rule: tpl.value.fault }];
            changes.push({
              path: '/faultRules',
              before: JSON.stringify(curRules).slice(0, 120),
              after: JSON.stringify(nextRules).slice(0, 120),
            });
          } else if (tpl && tplType === 'DEVICE') {
            const defs = (tpl.value?.defaults || {}) as Record<string, unknown>;
            for (const key of ['media', 'archive', 'clock']) {
              if (defs[key] !== undefined && JSON.stringify(savedCfg[key]) !== JSON.stringify(defs[key])) {
                changes.push({
                  path: `/${key}`,
                  ...(savedCfg[key] !== undefined ? { before: JSON.stringify(savedCfg[key]).slice(0, 120) } : {}),
                  after: JSON.stringify(defs[key]).slice(0, 120),
                });
              }
            }
          }
          return jsonRes(412, {
            runId: instance.runId,
            effect: 'NONE',
            error: {
              code: 'STALE_REVISION',
              message: '配置已被其他入口修改',
              phase: 'VALIDATE',
              retryable: false,
              next: '重新读取最新配置、合并差异后换新键提交',
              currentRevision: d.revision,
              changes,
            },
          });
        }
        const tpl = templates.find((t) => t.templateId === b.templateId);
        if (!tpl) return ds2Err(404, 'NOT_FOUND', `未找到模板: ${b.templateId}`, '/templateId');
        const tplType = String(tpl.value?.type || '');
        if (tplType === 'FAULT' && !b.faultScope) return ds2Err(400, 'INVALID_INPUT', '应用故障模板必须指定 faultScope', '/faultScope');
        if (tplType !== 'FAULT' && b.faultScope !== undefined) return ds2Err(400, 'INVALID_INPUT', '非故障模板禁止传入 faultScope', '/faultScope');
        if (mode === 'PREVIEW') {
          return jsonRes(200, makePlan('applyTemplate', { requiresConfirmation: false }));
        }
        if (mode !== 'EXECUTE' || !req.headers['X-DS-Plan'] || plans[req.headers['X-DS-Plan']]?.action !== 'applyTemplate') {
          return ds2Err(428, 'PLAN_REQUIRED', 'applyTemplate 必须先 PREVIEW 并携带 X-DS-Plan');
        }
        if (tplType === 'TRACK' && tpl.value?.track) {
          d.saved.track = structuredClone(tpl.value.track) as Record<string, unknown>;
        } else if (tplType === 'FAULT' && tpl.value?.fault) {
          d.saved.faultRules = [...(d.saved.faultRules || []), { target: structuredClone(b.faultScope), rule: structuredClone(tpl.value.fault) }];
        } else if (tplType === 'DEVICE') {
          const defs = (tpl.value?.defaults || {}) as Record<string, unknown>;
          if (defs.media) d.saved.media = structuredClone(defs.media) as Record<string, unknown>;
          if (defs.archive) d.saved.archive = structuredClone(defs.archive) as Record<string, unknown>;
          if (defs.clock) d.saved.clock = structuredClone(defs.clock) as Record<string, unknown>;
        }
        d.revision += 1;
        if (b.apply === 'LATER') {
          d.applyState = 'PENDING';
        } else {
          d.active = structuredClone(d.saved);
          d.activeRevision = d.revision;
          d.applyState = 'ACTIVE';
        }
        const op = makeOp('applyTemplate', { sceneId, deviceId: params.deviceId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'track': {
        const d = (devicesByScene[sceneId] || []).find((x) => (x.status?.deviceId || x.deviceId) === params.deviceId);
        if (!d) return ds2Err(404, 'NOT_FOUND', `未找到设备: ${params.deviceId}`);
        const track = (d.active?.track || d.saved?.track) as { mode?: string; points?: Array<Record<string, unknown>> } | undefined;
        if (!track) return ds2Err(422, 'PRECONDITION', '设备未配置移动轨迹');
        const pts = Array.isArray(track.points) ? track.points : [];
        const mode = String(track.mode || 'FIXED');
        const cur = (d.status.trajectory as { state?: string; mode?: string; pointIndex?: number } | undefined) || {
          state: 'STOPPED',
          mode,
          pointIndex: 0,
        };
        const action = String((body as Record<string, unknown> | undefined)?.action || '');
        if (action === 'START') {
          const nextIdx = Math.min((cur.pointIndex ?? 0) + (pts.length > 1 ? 1 : 0), Math.max(0, pts.length - 1));
          d.status.trajectory = { state: 'MOVING', mode, pointIndex: nextIdx };
          if (pts[nextIdx]) d.status.position = structuredClone(pts[nextIdx]);
        } else if (action === 'PAUSE') {
          d.status.trajectory = { ...cur, state: 'PAUSED', mode };
        } else if (action === 'STOP') {
          d.status.trajectory = { state: 'STOPPED', mode, pointIndex: 0 };
          if (pts[0]) d.status.position = structuredClone(pts[0]);
        } else {
          return ds2Err(400, 'INVALID_INPUT', `无效轨迹动作: ${action}`, '/action');
        }
        const op = makeOp('track', { sceneId, deviceId: params.deviceId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'groups':
        return jsonRes(200, { items: groupsByScene[sceneId] || [] });
      case 'templates': {
        const q = new URL(req.url, 'http://127.0.0.1').searchParams;
        const ALLOWED_TPL_QUERY = new Set(['type', 'name', 'cursor', 'limit']);
        for (const k of q.keys()) {
          if (!ALLOWED_TPL_QUERY.has(k)) {
            return ds2Err(400, 'INVALID_INPUT', `不支持的查询参数 ${k}（请使用 type）`, `/${k}`);
          }
        }
        const typeFilter = q.get('type');
        const nameFilter = q.get('name');
        const items = templates.filter((t) => {
          if (typeFilter && t.value?.type !== typeFilter) return false;
          if (nameFilter && !t.name.includes(nameFilter) && t.templateId !== nameFilter) return false;
          return true;
        });
        return jsonRes(200, { items, total: items.length, asOf: nowIso() });
      }
      case 'template': {
        const tpl = templates.find((t) => t.templateId === params.templateId);
        return tpl ? jsonRes(200, tpl) : ds2Err(404, 'NOT_FOUND', `未找到模板: ${params.templateId}`);
      }
      case 'createTemplate': {
        const b = (body && typeof body === 'object' ? body : {}) as Record<string, unknown>;
        const bad = Object.keys(b).find((k) => k !== 'name' && k !== 'value');
        if (bad) return ds2Err(400, 'INVALID_INPUT', `不允许未知字段 ${bad}`, `/${bad}`);
        if (typeof b.name !== 'string' || !b.name.trim()) return ds2Err(400, 'INVALID_INPUT', '模板名称不能为空白', '/name');
        const val = (b.value && typeof b.value === 'object' && !Array.isArray(b.value) ? b.value : null) as Record<string, unknown> | null;
        if (!val || !['DEVICE', 'TRACK', 'FAULT'].includes(String(val.type))) {
          return ds2Err(400, 'INVALID_INPUT', 'value.type 必须是 DEVICE/TRACK/FAULT', '/value/type');
        }
        if (val.type === 'DEVICE' && (!['IPC', 'NVR'].includes(String(val.kind)) || typeof val.channelCount !== 'number' || !val.defaults || typeof val.defaults !== 'object')) {
          return ds2Err(400, 'INVALID_INPUT', 'DEVICE 模板必须包含 kind(IPC|NVR)、channelCount 与 defaults', '/value');
        }
        if (val.type === 'TRACK' && (!val.track || typeof val.track !== 'object')) {
          return ds2Err(400, 'INVALID_INPUT', 'TRACK 模板必须包含 track 对象', '/value/track');
        }
        if (val.type === 'FAULT' && (!val.fault || typeof val.fault !== 'object')) {
          return ds2Err(400, 'INVALID_INPUT', 'FAULT 模板必须包含 fault 对象', '/value/fault');
        }
        const id = `T${templates.filter((t) => !t.builtIn).length + 1 + opSeq}`;
        const doc: DS2Template = {
          templateId: id,
          name: b.name.trim(),
          revision: 1,
          builtIn: false,
          value: structuredClone(val),
        };
        templates.push(doc);
        const op = makeOp('createTemplate', { results: [{ state: 'SUCCEEDED', effect: 'SAVED', target: { kind: 'TEMPLATE', id } }] });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'copyTemplate': {
        const src = templates.find((t) => t.templateId === params.templateId);
        if (!src) return ds2Err(404, 'NOT_FOUND', `未找到模板: ${params.templateId}`);
        if (!req.headers['If-Match']) return ds2Err(400, 'INVALID_INPUT', '缺少必填请求头 If-Match', '/If-Match');
        if (req.headers['If-Match'] !== `"${src.revision}"`) {
          return jsonRes(412, { runId: instance.runId, effect: 'NONE', error: { code: 'STALE_REVISION', message: '模板版本已过期', currentRevision: src.revision } });
        }
        const b = (body && typeof body === 'object' ? body : {}) as Record<string, unknown>;
        const bad = Object.keys(b).find((k) => k !== 'name');
        if (bad) return ds2Err(400, 'INVALID_INPUT', `不允许未知字段 ${bad}`, `/${bad}`);
        if (typeof b.name !== 'string' || !b.name.trim()) return ds2Err(400, 'INVALID_INPUT', '模板名称不能为空白', '/name');
        const id = `T${templates.filter((t) => !t.builtIn).length + 1 + opSeq}`;
        templates.push({ templateId: id, name: b.name.trim(), revision: 1, builtIn: false, value: structuredClone(src.value) });
        const op = makeOp('copyTemplate', { results: [{ state: 'SUCCEEDED', effect: 'SAVED', target: { kind: 'TEMPLATE', id } }] });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'editTemplate': {
        const idx = templates.findIndex((t) => t.templateId === params.templateId);
        if (idx < 0) return ds2Err(404, 'NOT_FOUND', `未找到模板: ${params.templateId}`);
        const cur = templates[idx];
        if (cur.builtIn) return ds2Err(403, 'TARGET_DENIED', '内置模板只读，不能直接修改');
        if (!req.headers['If-Match']) return ds2Err(400, 'INVALID_INPUT', '缺少必填请求头 If-Match', '/If-Match');
        if (req.headers['If-Match'] !== `"${cur.revision}"`) {
          return jsonRes(412, { runId: instance.runId, effect: 'NONE', error: { code: 'STALE_REVISION', message: '模板版本已过期', currentRevision: cur.revision } });
        }
        const b = (body && typeof body === 'object' ? body : {}) as Record<string, unknown>;
        const bad = Object.keys(b).find((k) => k !== 'name' && k !== 'value');
        if (bad) return ds2Err(400, 'INVALID_INPUT', `不允许未知字段 ${bad}`, `/${bad}`);
        if (typeof b.name !== 'string' || !b.name.trim() || !b.value || typeof b.value !== 'object') {
          return ds2Err(400, 'INVALID_INPUT', 'name 和 value 必填');
        }
        templates[idx] = { ...cur, name: b.name.trim(), revision: cur.revision + 1, value: structuredClone(b.value as Record<string, unknown>) };
        const op = makeOp('editTemplate', { results: [{ state: 'SUCCEEDED', effect: 'SAVED', target: { kind: 'TEMPLATE', id: cur.templateId } }] });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'deleteTemplate': {
        const idx = templates.findIndex((t) => t.templateId === params.templateId);
        if (idx < 0) return ds2Err(404, 'NOT_FOUND', `未找到模板: ${params.templateId}`);
        const cur = templates[idx];
        if (cur.builtIn) return ds2Err(403, 'TARGET_DENIED', '内置模板不可删除');
        if (!req.headers['If-Match']) return ds2Err(400, 'INVALID_INPUT', '缺少必填请求头 If-Match', '/If-Match');
        if (req.headers['If-Match'] !== `"${cur.revision}"`) {
          return jsonRes(412, { runId: instance.runId, effect: 'NONE', error: { code: 'STALE_REVISION', message: '模板版本已过期', currentRevision: cur.revision } });
        }
        if (body?.confirm !== 'DELETE') return ds2Err(400, 'INVALID_INPUT', 'confirm 必须为 DELETE', '/confirm');
        if (mode === 'PREVIEW') {
          return jsonRes(200, makePlan('deleteTemplate', { requiresConfirmation: true, warnings: ['删除模板不会修改已应用该模板的现有设备'] }));
        }
        if (req.headers['X-DS-Confirm'] && req.headers['X-DS-Confirm'] !== 'YES') {
          return ds2Err(400, 'INVALID_INPUT', 'X-DS-Confirm 仅允许传入 YES', '/X-DS-Confirm');
        }
        if (mode !== 'EXECUTE' || !req.headers['X-DS-Plan'] || plans[req.headers['X-DS-Plan']]?.action !== 'deleteTemplate' || req.headers['X-DS-Confirm'] !== 'YES') {
          return ds2Err(428, 'PLAN_REQUIRED', '删除模板必须先预览并携带 X-DS-Plan 与 X-DS-Confirm: YES');
        }
        templates.splice(idx, 1);
        const op = makeOp('deleteTemplate', { results: [{ state: 'SUCCEEDED', effect: 'APPLIED', target: { kind: 'TEMPLATE', id: cur.templateId } }] });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'peers':
        return jsonRes(200, { items: peersByScene[sceneId] || [] });
      case 'relations': {
        const devs = devicesByScene[sceneId] || [];
        const rels: DS2Relation[] = [];
        for (const d of devs) {
          for (const u of d.status.uppers || []) {
            rels.push({
              relationId: `rel-${d.deviceId}-${u.peerId}`,
              pair: {
                protocol: 'GB28181',
                initiator: { kind: 'DEVICE', id: d.deviceId, name: d.saved.name },
                responder: { kind: 'PEER', id: u.peerId, name: u.peerName || u.peerId },
                channelId: d.status.channels?.[0]?.channelId,
              },
              source: u.peerId.includes('ext') ? 'EXTERNAL' : 'LOCAL',
              state: u.state,
              eligible: true,
              lastAt: u.lastHeartbeatAt,
              issue: u.issue,
            });
          }
          if (d.saved.protocols.includes('ONVIF')) {
            rels.push({
              relationId: `rel-onvif-${d.deviceId}`,
              pair: {
                protocol: 'ONVIF',
                initiator: { kind: 'PEER', id: 'peer-onvif-client-local', name: '本地 ONVIF 客户端' },
                responder: { kind: 'DEVICE', id: d.deviceId, name: d.saved.name },
                channelId: d.status.channels?.[0]?.channelId,
              },
              source: 'LOCAL',
              state: 'READY',
              eligible: true,
              lastAt: nowIso(),
            });
          }
        }
        return jsonRes(200, { items: rels });
      }
      case 'labs':
        return jsonRes(200, { items: labsByScene[sceneId] || [] });
      case 'openLab':
      case 'quickPair': {
        // Contract shapes: openLab {viewId, pair}; quickPair {target, protocol, role, viewId}.
        const list = (labsByScene[sceneId] ||= []);
        let pair = body?.pair;
        if (!pair) {
          const t = body?.target || {};
          const deviceId = t.kind === 'CHANNEL' ? t.deviceId : t.id;
          const channelId = t.kind === 'CHANNEL' ? t.id : 'ch-dev-ipc-001-01';
          const protocol = body?.protocol || 'GB28181';
          const peerId = protocol === 'ONVIF' ? 'peer-onvif-client-local' : 'peer-gb-upper-local';
          const dev = { kind: 'DEVICE', id: deviceId || 'dev-ipc-001', sceneId };
          const peer = { kind: 'PEER', id: peerId, sceneId };
          pair = protocol === 'ONVIF'
            ? { protocol, initiator: peer, responder: dev, channelId }
            : { protocol, initiator: dev, responder: peer, channelId };
        }
        const viewId = body?.viewId || 'view-web';
        const same = list.find((l) => !l.closedAt && l.viewId === viewId && JSON.stringify(l.pair) === JSON.stringify(pair));
        const lab: DS2Lab = same || {
          labId: `lab-${Date.now().toString(36)}-${list.length}`,
          sceneId,
          viewId,
          pair,
          openedAt: nowIso(),
          sessionIds: [],
          activeFaultIds: [],
          captureIds: [],
          externalView: {},
        };
        if (!same) list.push(lab);
        const op = makeOp(opId, { sceneId, labId: lab.labId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'closeLab': {
        const lab = (labsByScene[sceneId] || []).find((l) => l.labId === params.labId);
        if (lab) lab.closedAt = nowIso();
        const op = makeOp('closeLab', { sceneId, labId: params.labId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'injectFault': {
        if (mode === 'PREVIEW') {
          return jsonRes(200, makePlan('injectFault', { requiresConfirmation: false }));
        }
        const faultId = `fault-${++evSeq}`;
        const channelId = body?.target?.channelId;
        activeFaults[faultId] = { deviceId: params.deviceId, channelId, type: body?.rule?.type };
        const op = makeOp('injectFault', { sceneId, deviceId: params.deviceId, faultId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'recoverFault': {
        delete activeFaults[params.faultId];
        const op = makeOp('recoverFault', { sceneId, deviceId: params.deviceId, faultId: params.faultId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'query': {
        const op = makeOp('query', { sceneId, labId: params.labId });
        queryResults[op.operationId] = {
          operationId: op.operationId,
          type: body?.type || 'CATALOG',
          complete: true,
          total: 1,
          entries: [{ name: 'ch-dev-ipc-001-01', online: true }],
        };
        pushEvidence(sceneId, params.labId, op.operationId, undefined, `Query ${body?.type || 'CATALOG'}`, 'CONFIRMED', 'BUSINESS');
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'queryResult':
        return jsonRes(200, queryResults[params.operationId] || { operationId: params.operationId, type: 'CATALOG', complete: true, total: 0, entries: [] });
      case 'play': {
        // Contract body: {media:{type,...}, observationMs?, transport?}; a STREAM_LOSS fault on the lab channel
        // suppresses media and yields an honest FIRST_PACKET timeout.
        const lab = (labsByScene[sceneId] || []).find((l) => l.labId === params.labId);
        const devTarget = lab?.pair.initiator?.kind === 'DEVICE' ? lab.pair.initiator : lab?.pair.responder;
        const deviceId = String(devTarget?.id || 'dev-ipc-001');
        const channelId = String(lab?.pair.channelId || 'ch-dev-ipc-001-01');
        const timedOut = Object.values(activeFaults).some(
          (f) => f.deviceId === deviceId && f.type === 'STREAM_LOSS' && (!f.channelId || f.channelId === channelId),
        );
        const sessId = `sess-${Date.now().toString(36)}-${evSeq}`;
        const op = makeOp('play', { sceneId, labId: params.labId, sessionId: sessId, state: timedOut ? 'FAILED' : 'SUCCEEDED' });
        if (timedOut) op.issue = { code: 'TIMEOUT', message: '观察窗口内未收到首包 RTP (packets=0)', phase: 'FIRST_PACKET' } as DS2Operation['issue'];
        const sess: DS2Session = {
          runId: instance.runId,
          sessionId: sessId,
          operationId: op.operationId,
          sceneId,
          generation: 1,
          labId: params.labId,
          target: { kind: 'CHANNEL', id: channelId, sceneId, deviceId },
          type: body?.media?.type || 'LIVE',
          state: timedOut ? 'FAILED' : 'ACTIVE',
          protocol: lab?.pair.protocol || 'GB28181',
          stream: body?.media?.stream || 'MAIN',
          startedAt: nowIso(),
          sender: { packets: timedOut ? 0 : 120, bytes: timedOut ? 0 : 184320 },
          receiver: timedOut ? { packets: 0, bytes: 0 } : { packets: 118, bytes: 181200 },
          receiverObservation: 'OBSERVED',
          stages: [
            { phase: 'SIGNAL', state: 'SUCCEEDED', elapsedMs: 18 },
            { phase: 'SEND', state: timedOut ? 'FAILED' : 'SUCCEEDED', elapsedMs: 46 },
            { phase: 'FIRST_PACKET', state: timedOut ? 'TIMEOUT' : 'SUCCEEDED', elapsedMs: timedOut ? undefined : 88, windowMs: body?.observationMs ?? 3000 },
            { phase: 'DECODE', state: timedOut ? 'NOT_STARTED' : 'SUCCEEDED', elapsedMs: timedOut ? undefined : 145 },
            { phase: 'PRESENT', state: timedOut ? 'NOT_STARTED' : 'UNCONFIRMED' },
          ] as unknown as DS2Session['stages'],
        };
        if (timedOut) sess.issue = op.issue;
        (sessionsByScene[sceneId] ||= []).push(sess);
        lab?.sessionIds.push(sessId);
        pushEvidence(sceneId, params.labId, op.operationId, sessId, `Play ${sess.type}`, 'SENT', 'SIGNAL');
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'sessions':
        return jsonRes(200, { items: sessionsByScene[sceneId] || [] });
      case 'stopSession': {
        const s = (sessionsByScene[sceneId] || []).find((x) => x.sessionId === params.sessionId);
        if (s) {
          s.state = 'RELEASED';
          s.endedAt = nowIso();
        }
        const op = makeOp('stopSession', { sceneId, sessionId: params.sessionId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'openPreview': {
        const previewId = `prev-${Date.now().toString(36)}`;
        const prev: DS2Preview = {
          previewId,
          viewId: body?.viewId || 'view-web',
          source: body?.source || { mode: 'LOCAL' },
          expiresAt: new Date(Date.now() + 30_000).toISOString(),
          state: 'ACTIVE',
          mediaPath: `/sim/v2/scenes/${sceneId}/previews/${previewId}/content`,
        };
        previews[previewId] = prev;
        const op = makeOp('openPreview', { sceneId, previewId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'preview':
        return jsonRes(200, previews[params.previewId] || { previewId: params.previewId, viewId: 'view-web', source: { mode: 'LOCAL' }, expiresAt: nowIso(), state: 'ACTIVE' });
      case 'timeline': {
        const labFilter = new URLSearchParams(req.url.split('?')[1] || '').get('labId');
        const evs = (eventsByScene[sceneId] || []).filter((e) => !labFilter || e.labId === labFilter);
        return jsonRes(200, {
          items: evs,
          earliestSeq: evs.length ? 1 : 0,
          lastSeq: evs.length ? evs[evs.length - 1].seq : 0,
          nextAfter: evs.length ? evs[evs.length - 1].seq : 0,
          history: 'COMPLETE',
        });
      }
      case 'captures': {
        const sp = new URLSearchParams(req.url.split('?')[1] || '');
        const state = sp.get('state');
        return jsonRes(200, {
          items: (capturesByScene[sceneId] || []).filter((c) => c.labId === params.labId && (!state || c.state === state)),
        });
      }
      case 'stopCapture': {
        const cap = (capturesByScene[sceneId] || []).find((c) => c.captureId === params.captureId);
        if (cap) {
          cap.state = 'STOPPED';
          cap.endedAt = nowIso();
        }
        const op = makeOp('stopCapture', { sceneId, labId: params.labId, captureId: params.captureId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'noteManualStep': {
        const op = makeOp('noteManualStep', { sceneId, labId: params.labId });
        pushEvidence(sceneId, params.labId, op.operationId, undefined, `Manual step: ${body?.intent || 'VERIFY_RESULT'}`, 'LOCAL', 'PRESENT');
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'startCapture': {
        const cap: DS2Capture = {
          captureId: `cap-${Date.now().toString(36)}`,
          labId: params.labId,
          viewId: body?.viewId || 'view-web',
          state: 'RECORDING',
          startedAt: nowIso(),
          operationIds: [],
          operationCount: 0,
        };
        (capturesByScene[sceneId] ||= []).push(cap);
        const op = makeOp('startCapture', { sceneId, labId: params.labId, captureId: cap.captureId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'extract':
        return jsonRes(200, {
          labId: params.labId,
          range: { start: nowIso(), end: nowIso() },
          availability: 'COMPLETE',
          steps: [
            {
              seq: 1,
              action: 'play',
              operationId: 'op-play',
              owner: 'SIMULATOR',
              at: nowIso(),
              observed: [{ phase: 'FIRST_PACKET', state: 'SUCCEEDED' }, { phase: 'DECODE', state: 'SUCCEEDED' }],
              suggestions: ['断言 session.stages 中 FIRST_PACKET 与 DECODE 为 SUCCEEDED'],
            },
          ],
          missingIds: [],
          evidence: [],
        });
      case 'tasks':
        return jsonRes(200, { items: tasks });
      case 'startPressure': {
        const checked = validatePressureRequest(sceneId, body);
        if (!checked.ok) return checked.response;
        const bodyKey = JSON.stringify(body);
        if (mode === 'PREVIEW') {
          const plan = makePlan('startPressure', {
            executable: checked.issues.length === 0,
            targets: checked.targets as DS2Plan['targets'],
            sessions: checked.sessions as unknown as DS2Plan['sessions'],
            changes: [
              {
                path: '/pressure',
                after: `${checked.pressure.devices.source === 'TEMPORARY' ? '临时生成' : '复用已有'} · ${checked.pressure.role} · 目标 ${checked.pressure.peerId} · 计划 ${checked.plannedCount} 台`,
              },
            ],
            issues: checked.issues,
            warnings: checked.warnings,
            requiresRestart: false,
            requiresConfirmation: false,
            allocations: checked.allocations.length > 0 ? checked.allocations : undefined,
            totalAllocations: checked.pressure.devices.source === 'TEMPORARY' ? checked.plannedCount : undefined,
            affected: (checked.affected.length > 0 ? checked.affected : undefined) as DS2Plan['affected'],
            applies: 'IMMEDIATE',
          });
          pressurePlans[plan.planId] = {
            sceneId,
            bodyKey,
            executable: plan.executable,
            plannedCount: checked.plannedCount,
          };
          return jsonRes(200, plan);
        }
        const planId = req.headers['X-DS-Plan'];
        if (mode !== 'EXECUTE' || !planId || !pressurePlans[planId]) {
          return ds2Err(428, 'PRECONDITION_REQUIRED', '执行压测前必须先预览并携带有效的 X-DS-Plan');
        }
        const savedPlan = pressurePlans[planId];
        if (savedPlan.sceneId !== sceneId || savedPlan.bodyKey !== bodyKey) {
          return ds2Err(409, 'PLAN_MISMATCH', '请求内容与预览计划不一致，请重新预览');
        }
        if (!savedPlan.executable) {
          return ds2Err(422, 'PLAN_NOT_EXECUTABLE', '预览计划存在冲突或校验问题，不可执行');
        }
        if (checked.issues.length > 0) {
          const first = checked.issues[0];
          const status = first.code === 'RESOURCE_CONFLICT' ? 409 : 422;
          return ds2Err(status, first.code, first.message, first.field);
        }
        const tId = `task-press-${Date.now().toString(36)}`;
        const source = String(checked.pressure.devices.source);
        const identityPolicy = source === 'EXISTING' ? 'EXISTING' : String(checked.pressure.devices.identityPolicy || 'FIXED');
        const op = makeOp('startPressure', { sceneId, taskId: tId });
        tasks.unshift({
          taskId: tId,
          sceneId,
          operationId: op.operationId,
          type: 'PRESSURE',
          state: 'RUNNING',
          identityPolicy,
          startedAt: nowIso(),
          counts: {
            planned: checked.plannedCount,
            executed: 0,
            passed: 0,
            failed: 0,
            skipped: 0,
            unconfirmed: 0,
            notStarted: checked.plannedCount,
            inProgress: 0,
          },
          pressure: checked.pressure,
          cleanup: {
            local: 'PENDING',
            remote: 'PENDING',
            restored: source === 'EXISTING' ? 'PENDING' : 'NOT_NEEDED',
            remaining: [],
          },
        });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'reports':
        return jsonRes(200, { items: reports });
      case 'markReport': {
        const r = reports.find((x) => x.reportId === params.reportId);
        if (r) {
          if (body?.favorite !== undefined) r.favorite = Boolean(body.favorite);
          if (body?.baseline !== undefined) r.baseline = Boolean(body.baseline);
          r.revision += 1;
        }
        return jsonRes(200, r || {});
      }
      case 'compareReports':
        return jsonRes(200, {
          baselineReportId: 'rep-001',
          targetReportId: params.reportId,
          conditionDiffs: [{ field: 'identityPolicy', baseline: 'FIXED', current: 'FRESH' }],
          regressions: [],
          recovered: [],
          incomparable: [],
        });
      case 'runtime': {
        const rt: DS2Runtime = {
          runId: instance.runId,
          sampleAt: nowIso(),
          resources: { cpuPercent: 14.2, memoryMb: 218, openFds: 96, activeSessions: 2, activeTasks: 0 },
          checks: [
            { name: '回环控制面安全校验', status: 'PASS', detail: '127.0.0.1 同源令牌已启用' },
            { name: '本地原子持久化存储', status: 'PASS', detail: 'stateDir/v2/ 可读写' },
            { name: '内置动态素材引擎', status: 'PASS', detail: '主辅码流就绪' },
          ],
          services: [
            { name: 'GB28181 SIP 引擎', state: 'RUNNING', protocol: 'GB28181', bind: '127.0.0.1:5060' },
            { name: 'ONVIF SOAP 服务', state: 'RUNNING', protocol: 'ONVIF', bind: '127.0.0.1:8060' },
            { name: 'RTSP 媒体服务', state: 'RUNNING', protocol: 'RTSP', bind: '127.0.0.1:8560' },
          ],
        };
        return jsonRes(200, rt);
      }
      case 'ports':
        return jsonRes(200, {
          items: [
            { bindIp: '127.0.0.1', port: 5060, transport: 'UDP', protocol: 'GB28181', purpose: 'SIP_SIGNAL', sceneId: 'scene-default', sceneName: '默认双协议场景', ownerId: 'dev-ipc-001', ownerName: 'IPC-001 门口枪机' },
            { bindIp: '127.0.0.1', port: 5061, transport: 'UDP', protocol: 'GB28181', purpose: 'SIP_SIGNAL', sceneId: 'scene-cascade', sceneName: '级联测试', ownerId: 'dev-mob-101', ownerName: 'MOB-101 车载单兵' },
            { bindIp: '127.0.0.1', port: 15060, transport: 'UDP', protocol: 'GB28181', purpose: 'PEER_UPPER', sceneId: 'scene-default', sceneName: '默认双协议场景', ownerId: 'peer-gb-upper-local', ownerName: '本地测试上级甲' },
          ],
        });
      case 'streams':
        return jsonRes(200, { items: Object.values(sessionsByScene).flat() });
      case 'logs':
        return jsonRes(200, {
          items: [
            { seq: 1, at: nowIso(), level: 'INFO', sceneId: 'scene-default', component: 'V2Router', message: '控制面已就绪（138 操作已注册，Authorization 已脱敏）' },
            { seq: 2, at: nowIso(), level: 'WARN', sceneId: 'scene-default', component: 'ResourceRegistry', message: '端口 5061 已被「级联测试」场景占用' },
          ],
          total: 2,
        });
      case 'settings':
        return jsonRes(200, structuredClone(settings));
      case 'configureSettings': {
        const expected = `"${settings.revision}"`;
        if (req.headers['If-Match'] !== expected) {
          const redactKey = (k: string) => /password|secret|token|authorization|credential|contentbase64/i.test(k);
          const fmt = (k: string, val: unknown): string | undefined => {
            if (val === undefined || val === null) return undefined;
            if (redactKey(k)) return '***';
            const s = typeof val === 'string' ? val : JSON.stringify(val);
            return s.length > 120 ? `${s.slice(0, 120)}...` : s;
          };
          const collect = (ptr: string, before: unknown, after: unknown, key: string, out: Array<{ path: string; before?: string; after?: string }>) => {
            if (JSON.stringify(before) === JSON.stringify(after)) return;
            if (before && after && typeof before === 'object' && typeof after === 'object' && !Array.isArray(before) && !Array.isArray(after)) {
              const bObj = before as Record<string, unknown>;
              const aObj = after as Record<string, unknown>;
              for (const k of Object.keys(bObj)) {
                const esc = k.replace(/~/g, '~0').replace(/\//g, '~1');
                if (!(k in aObj)) {
                  const bVal = fmt(k, bObj[k]);
                  out.push({ path: `${ptr}/${esc}`, ...(bVal !== undefined ? { before: bVal } : {}) });
                } else {
                  collect(`${ptr}/${esc}`, bObj[k], aObj[k], k, out);
                }
              }
              for (const k of Object.keys(aObj)) {
                if (!(k in bObj)) {
                  const esc = k.replace(/~/g, '~0').replace(/\//g, '~1');
                  const aVal = fmt(k, aObj[k]);
                  out.push({ path: `${ptr}/${esc}`, ...(aVal !== undefined ? { after: aVal } : {}) });
                }
              }
              return;
            }
            const bVal = fmt(key, before);
            const aVal = fmt(key, after);
            out.push({
              path: ptr || '/',
              ...(bVal !== undefined ? { before: bVal } : {}),
              ...(aVal !== undefined ? { after: aVal } : {}),
            });
          };
          const changes: Array<{ path: string; before?: string; after?: string }> = [];
          if (body?.config && typeof body.config === 'object' && !Array.isArray(body.config)) {
            collect('', settings.saved, body.config, '', changes);
          }
          if (changes.length === 0) {
            collect('', settings.active, settings.saved, '', changes);
          }
          return jsonRes(412, {
            runId: instance.runId,
            effect: 'NONE',
            error: {
              code: 'STALE_REVISION',
              message: '配置已被其他入口修改',
              phase: 'VALIDATE',
              retryable: false,
              next: '重新读取最新配置、合并差异后换新键提交',
              currentRevision: settings.revision,
              changes,
            },
          });
        }
        const unknown = Object.keys(body || {}).find((k) => k !== 'config' && k !== 'apply');
        if (unknown || !body?.config || typeof body.config !== 'object') {
          return jsonRes(400, {
            runId: instance.runId,
            effect: 'NONE',
            error: {
              code: 'INVALID_INPUT',
              message: unknown ? `不允许的字段 ${unknown}` : '缺少必填字段 config',
              field: unknown ? `/${unknown}` : '/config',
            },
          });
        }
        const cfg = body.config as Record<string, any>;
        const portIssue =
          Number(cfg.portFirst) >= Number(cfg.portLast)
            ? [{ code: 'INVALID_INPUT', message: 'portFirst 必须小于 portLast', field: '/config/portFirst' }]
            : [];
        if (mode === 'PREVIEW') {
          return jsonRes(
            200,
            makePlan('configureSettings', {
              executable: portIssue.length === 0,
              issues: portIssue,
              changes: [{ field: 'settings', summary: '更新系统设置' }],
            }),
          );
        }
        if (mode !== 'EXECUTE' || !req.headers['X-DS-Plan'] || !plans[req.headers['X-DS-Plan']]) {
          return jsonRes(428, {
            runId: instance.runId,
            effect: 'NONE',
            error: { code: 'PLAN_REQUIRED', message: '该操作必须显式传入 X-DS-Mode: EXECUTE 与有效 X-DS-Plan' },
          });
        }
        settings.saved = structuredClone(cfg);
        settings.revision += 1;
        if (body.apply === 'LATER') {
          settings.applyState = 'PENDING';
        } else {
          settings.active = structuredClone(settings.saved);
          settings.activeRevision = settings.revision;
          settings.applyState = 'ACTIVE';
        }
        const op = makeOp('configureSettings', { effect: body.apply === 'LATER' ? 'PENDING' : 'APPLIED' });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'applySettings': {
        if (!req.headers['If-Match']) {
          return jsonRes(400, { runId: instance.runId, effect: 'NONE', error: { code: 'INVALID_INPUT', message: '缺少必填请求头 If-Match', field: '/If-Match' } });
        }
        if (req.headers['If-Match'] !== `"${settings.revision}"` || body?.revision !== settings.revision) {
          return jsonRes(412, { runId: instance.runId, effect: 'NONE', error: { code: 'STALE_REVISION', message: '版本已过期', currentRevision: settings.revision } });
        }
        if (body?.action !== 'APPLY' && body?.action !== 'DISCARD') {
          return jsonRes(400, { runId: instance.runId, effect: 'NONE', error: { code: 'INVALID_INPUT', message: 'action 必须为 APPLY 或 DISCARD', field: '/action' } });
        }
        if (mode === 'PREVIEW') {
          return jsonRes(200, makePlan('applySettings', { changes: [{ field: 'applyState', summary: `${body.action} 待生效设置` }] }));
        }
        if (mode !== 'EXECUTE' || !req.headers['X-DS-Plan'] || !plans[req.headers['X-DS-Plan']]) {
          return jsonRes(428, { runId: instance.runId, effect: 'NONE', error: { code: 'PLAN_REQUIRED', message: '该操作必须显式传入 X-DS-Mode: EXECUTE 与有效 X-DS-Plan' } });
        }
        if (body.action === 'DISCARD') {
          settings.saved = structuredClone(settings.active);
        } else {
          settings.active = structuredClone(settings.saved);
        }
        settings.revision += 1;
        settings.activeRevision = settings.revision;
        settings.applyState = 'ACTIVE';
        const op = makeOp('applySettings');
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'backups':
        return jsonRes(200, { items: structuredClone(backups), total: backups.length, asOf: nowIso() });
      case 'backup': {
        const name = typeof body?.name === 'string' ? body.name : '';
        if (!name.trim()) {
          return jsonRes(400, {
            runId: instance.runId,
            effect: 'NONE',
            error: {
              code: 'INVALID_INPUT',
              message: 'name' in (body || {}) ? '格式不符合正则约束' : '缺少必填字段 name',
              field: '/name',
            },
          });
        }
        const bId = `bkp-${Date.now().toString(36)}`;
        backups.unshift({
          backupId: bId,
          name,
          createdAt: nowIso(),
          formatVersion: '2',
          sha256: 'f0e1d2c3b4a5968778695a4b3c2d1e0ff0e1d2c3b4a5968778695a4b3c2d1e0f',
          revision: settings.revision,
          sizeBytes: 51200,
          objects: [] as unknown as Record<string, unknown>,
        });
        const op = makeOp('backup', { effect: 'SAVED', results: [{ state: 'SUCCEEDED', effect: 'SAVED', target: { kind: 'BACKUP', id: bId } }] });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'restore': {
        const bk = backups.find((x) => x.backupId === params.backupId);
        if (!bk) {
          return jsonRes(404, { runId: instance.runId, effect: 'NONE', error: { code: 'NOT_FOUND', message: `未找到备份: ${params.backupId}` } });
        }
        if (!body?.sha256 || body?.confirm !== 'RESTORE') {
          return jsonRes(400, {
            runId: instance.runId,
            effect: 'NONE',
            error: { code: 'INVALID_INPUT', message: '缺少必填字段 sha256 或 confirm', field: !body?.sha256 ? '/sha256' : '/confirm' },
          });
        }
        if (mode === 'PREVIEW') {
          return jsonRes(
            200,
            makePlan('restore', {
              requiresRestart: true,
              requiresConfirmation: true,
              warnings: ['覆盖恢复将停止全部活动场景与任务，且不复活旧会话'],
            }),
          );
        }
        if (req.headers['X-DS-Confirm'] && req.headers['X-DS-Confirm'] !== 'YES') {
          return jsonRes(400, { runId: instance.runId, effect: 'NONE', error: { code: 'INVALID_INPUT', message: 'X-DS-Confirm 仅允许传入 YES', field: '/X-DS-Confirm' } });
        }
        if (mode !== 'EXECUTE' || !req.headers['X-DS-Plan'] || !plans[req.headers['X-DS-Plan']] || req.headers['X-DS-Confirm'] !== 'YES') {
          return jsonRes(428, { runId: instance.runId, effect: 'NONE', error: { code: 'PLAN_REQUIRED', message: '破坏性操作必须显式携带 X-DS-Confirm: YES' } });
        }
        const op = makeOp('restore');
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'deleteBackup': {
        const idx = backups.findIndex((x) => x.backupId === params.backupId);
        if (idx < 0) {
          return jsonRes(404, { runId: instance.runId, effect: 'NONE', error: { code: 'NOT_FOUND', message: `未找到备份: ${params.backupId}` } });
        }
        const bk = backups[idx];
        if (!req.headers['If-Match']) {
          return jsonRes(400, { runId: instance.runId, effect: 'NONE', error: { code: 'INVALID_INPUT', message: '缺少必填请求头 If-Match', field: '/If-Match' } });
        }
        if (req.headers['If-Match'] !== `"${bk.revision}"`) {
          return jsonRes(412, { runId: instance.runId, effect: 'NONE', error: { code: 'STALE_REVISION', message: '备份版本已过期', currentRevision: bk.revision } });
        }
        if (body?.confirm !== 'DELETE') {
          return jsonRes(400, { runId: instance.runId, effect: 'NONE', error: { code: 'INVALID_INPUT', message: 'confirm 必须为 DELETE', field: '/confirm' } });
        }
        if (mode === 'PREVIEW') {
          return jsonRes(200, makePlan('deleteBackup', { requiresConfirmation: true }));
        }
        if (req.headers['X-DS-Confirm'] && req.headers['X-DS-Confirm'] !== 'YES') {
          return jsonRes(400, { runId: instance.runId, effect: 'NONE', error: { code: 'INVALID_INPUT', message: 'X-DS-Confirm 仅允许传入 YES', field: '/X-DS-Confirm' } });
        }
        if (mode !== 'EXECUTE' || !req.headers['X-DS-Plan'] || !plans[req.headers['X-DS-Plan']] || req.headers['X-DS-Confirm'] !== 'YES') {
          return jsonRes(428, { runId: instance.runId, effect: 'NONE', error: { code: 'PLAN_REQUIRED', message: '破坏性操作必须显式携带 X-DS-Confirm: YES' } });
        }
        backups.splice(idx, 1);
        const op = makeOp('deleteBackup');
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'recipes':
        return jsonRes(200, { items: [{ recipeId: 'rec-default-16', name: '16台 GB 固定身份压测模板', kind: 'PRESSURE', revision: 1, identityPolicy: 'FIXED', count: 16 }] });
      case 'credentials':
        return jsonRes(200, { items: [{ ref: 'cred-gb-upper-b', label: '外部上级乙凭据别名', protocol: 'GB28181' }] });
      case 'endpoints':
        return jsonRes(200, { items: [{ ref: 'voglander-dev-sip', protocol: 'GB28181', host: '127.0.0.1:5060', approved: true }] });
      default: {
        if (req.operation.isWrite) {
          const op = makeOp(opId, { sceneId });
          return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
        }
        return jsonRes(200, { items: [] });
      }
    }
  };

  return {
    transport,
    requestLog,
    reset: () => {
      runSeq += 1;
      initState();
    },
  };
}
