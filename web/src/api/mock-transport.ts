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
    recording: { enabled: true, status: 'RECORDING', gaps: 1 },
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
      gbId: `340200000013200000${String(Math.abs(deviceId.length * 7) % 90 + 10)}`,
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
    profiles: { gb28181: '2016', onvif: ['S', 'G'] },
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

export function createOfflineMockTransport(): OfflineMockController {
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
  let tasks: DS2Task[];
  let reports: DS2Report[];
  let templates: DS2Template[];
  let backups: DS2Backup[];
  let settings: DS2SettingsState;
  let operations: Record<string, DS2Operation>;
  let plans: Record<string, DS2Plan>;
  let previews: Record<string, DS2Preview>;

  function initState() {
    requestLog.length = 0;
    const runId = `run-mock-${runSeq}`;
    instance = {
      instanceId: 'inst-mock-001',
      runId,
      version: '2.0.0',
      contractVersion: '2.0.0-rc.3',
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
        counts: { planned: 16, executed: 16, passed: 16, failed: 0, skipped: 0, unconfirmed: 0 },
        pressure: { role: 'GB_DEVICE', source: 'EPHEMERAL', ratePerSecond: 10, concurrency: 16, durationSeconds: 30 },
        cleanup: { local: 'CLEANED', remote: 'CONFIRMED', restored: 'NOT_NEEDED', remaining: [] },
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
    templates = [
      { templateId: 'tpl-ipc', name: '普通枪机', kind: 'DEVICE', revision: 1, builtIn: true, value: { kind: 'IPC', protocols: ['GB28181', 'ONVIF'] } },
      { templateId: 'tpl-ptz', name: '云台球机', kind: 'DEVICE', revision: 1, builtIn: true, value: { kind: 'PTZ_DOME', protocols: ['GB28181', 'ONVIF'] } },
      { templateId: 'tpl-mobile', name: '移动设备', kind: 'DEVICE', revision: 1, builtIn: true, value: { kind: 'MOBILE', protocols: ['GB28181'] } },
      { templateId: 'tpl-nvr-16', name: '16路 NVR', kind: 'DEVICE', revision: 1, builtIn: true, value: { kind: 'NVR', channelCount: 16, protocols: ['GB28181', 'ONVIF'] } },
      { templateId: 'tpl-track-city', name: '园区巡逻轨迹', kind: 'TRACK', revision: 1, builtIn: true, value: { mode: 'ROUTE', repeat: 'LOOP', speedMps: 5.5 } },
      { templateId: 'tpl-fault-hb', name: '心跳暂停 60s', kind: 'FAULT', revision: 1, builtIn: true, value: { scope: 'BINDING', type: 'HEARTBEAT_PAUSE', durationSeconds: 60 } },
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
        objects: { scenes: 3, devices: 4, reports: 2 },
      },
    ];
    settings = {
      revision: 1,
      activeRevision: 1,
      applyState: 'ACTIVE',
      active: {
        bindIp: '127.0.0.1',
        portRanges: { sip: '5060-5200', onvif: '8000-8200', media: '30000-31000' },
        gbDefaultVersion: '2016',
        mediaMode: 'ON_DEMAND',
        maxScenes: 16,
        maxDevices: 128,
        maxEphemeralDevices: 512,
        reportRetentionDays: 30,
        logLevel: 'INFO',
      },
      saved: {
        bindIp: '127.0.0.1',
        portRanges: { sip: '5060-5200', onvif: '8000-8200', media: '30000-31000' },
        gbDefaultVersion: '2016',
        mediaMode: 'ON_DEMAND',
        maxScenes: 16,
        maxDevices: 128,
        maxEphemeralDevices: 512,
        reportRetentionDays: 30,
        logLevel: 'INFO',
      },
    };
    operations = {};
    plans = {};
    previews = {};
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

  const transport: DS2Transport = async (req: DS2TransportRequest) => {
    const opId = req.operation.operationId;
    const params = extractParams(req.operation.path, req.url);
    const body = req.bodyText ? JSON.parse(req.bodyText) : undefined;
    requestLog.push({ operationId: opId, method: req.method, url: req.url, headers: { ...req.headers }, body });

    const mode = req.headers['X-DS-Mode'];
    const sceneId = params.sceneId || 'scene-default';

    if (mode === 'PREVIEW') {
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
        const running = devs.filter((d) => d.status.power === 'RUNNING').length;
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
        const id = `scene-${Date.now().toString(36)}`;
        const created: DS2Scene = {
          sceneId: id,
          name: body?.name || '新建场景',
          revision: 1,
          autoStart: Boolean(body?.autoStart),
          demo: false,
          state: 'STOPPED',
          deviceCount: 0,
          peerCount: 0,
          templateId: body?.templateId,
        };
        scenes.push(created);
        devicesByScene[id] = [];
        groupsByScene[id] = [];
        peersByScene[id] = [];
        labsByScene[id] = [];
        sessionsByScene[id] = [];
        capturesByScene[id] = [];
        eventsByScene[id] = [];
        const op = makeOp('createScene', { sceneId: id, results: [{ target: { kind: 'SCENE', sceneId: id, id } }] });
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
        return jsonRes(200, { items: devicesByScene[sceneId] || [] });
      case 'device': {
        const d = (devicesByScene[sceneId] || []).find((x) => x.deviceId === params.deviceId);
        return d ? jsonRes(200, d) : jsonRes(404, { error: { code: 'NOT_FOUND', message: '设备不存在' } });
      }
      case 'createDevice': {
        const list = (devicesByScene[sceneId] ||= []);
        const tpl = templates.find((t) => t.templateId === body?.templateId);
        const kind = (body?.kind || tpl?.value?.kind || 'PTZ_DOME') as 'IPC' | 'PTZ_DOME' | 'MOBILE' | 'NVR';
        const deviceId = `dev-${Date.now().toString(36)}`;
        const created = makeDevice(deviceId, sceneId, body?.name || `${tpl?.name || kind}-${list.length + 1}`, kind, {
          power: body?.startNow === false ? 'STOPPED' : 'RUNNING',
          protocols: body?.protocols || (tpl?.value?.protocols as string[]) || ['GB28181', 'ONVIF'],
          channelCount: body?.channelCount || (tpl?.value?.channelCount as number) || (kind === 'NVR' ? 16 : 1),
          port: body?.network?.sipPort || 5070 + list.length * 2,
        });
        list.push(created);
        const sc = scenes.find((s) => s.sceneId === sceneId);
        if (sc) sc.deviceCount = list.length;
        const op = makeOp('createDevice', { sceneId, deviceId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'configureDevice': {
        const d = (devicesByScene[sceneId] || []).find((x) => x.deviceId === params.deviceId);
        if (!d) return jsonRes(404, { error: { code: 'NOT_FOUND', message: '设备不存在' } });
        d.saved = { ...d.saved, ...(body?.config || body) };
        d.revision += 1;
        if (body?.apply === 'LATER') {
          d.applyState = 'PENDING';
        } else {
          d.active = structuredClone(d.saved);
          d.activeRevision = d.revision;
          d.applyState = 'ACTIVE';
        }
        const op = makeOp('configureDevice', { sceneId, deviceId: d.deviceId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'power': {
        const d = (devicesByScene[sceneId] || []).find((x) => x.deviceId === params.deviceId);
        if (d) {
          d.status.power = body?.action === 'STOP' ? 'STOPPED' : 'RUNNING';
          d.status.online = d.status.power === 'RUNNING';
        }
        const op = makeOp('power', { sceneId, deviceId: params.deviceId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'deleteDevice': {
        devicesByScene[sceneId] = (devicesByScene[sceneId] || []).filter((x) => x.deviceId !== params.deviceId);
        const sc = scenes.find((s) => s.sceneId === sceneId);
        if (sc) sc.deviceCount = devicesByScene[sceneId].length;
        const op = makeOp('deleteDevice', { sceneId, deviceId: params.deviceId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'groups':
        return jsonRes(200, { items: groupsByScene[sceneId] || [] });
      case 'templates':
        return jsonRes(200, { items: templates });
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
        const list = (labsByScene[sceneId] ||= []);
        const lab: DS2Lab = {
          labId: `lab-${Date.now().toString(36)}`,
          sceneId,
          viewId: body?.viewId || 'view-web',
          pair: body?.pair || {
            protocol: body?.protocol || 'GB28181',
            initiator: { kind: 'PEER', id: 'peer-gb-upper-local', name: '本地测试上级甲' },
            responder: { kind: 'DEVICE', id: body?.deviceId || 'dev-ipc-001', name: 'IPC-001 门口枪机' },
            channelId: body?.channelId || 'ch-dev-ipc-001-01',
          },
          openedAt: nowIso(),
          sessionIds: [],
          activeFaultIds: [],
          captureIds: [],
          externalView: {},
        };
        list.push(lab);
        const op = makeOp(opId, { sceneId, labId: lab.labId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'play': {
        const sessId = `sess-${Date.now().toString(36)}`;
        const isExternal = Boolean(body?.externalReceiver);
        const simulateTimeout = Boolean(body?.simulateTimeout);
        const sess: DS2Session = {
          runId: instance.runId,
          sessionId: sessId,
          operationId: `op-play-${sessId}`,
          sceneId,
          generation: 1,
          labId: params.labId,
          target: { kind: 'CHANNEL', deviceId: body?.deviceId || 'dev-ipc-001', channelId: body?.channelId || 'ch-dev-ipc-001-01' },
          type: body?.type || 'LIVE',
          state: simulateTimeout ? 'FIRST_PACKET_TIMEOUT' : 'STREAMING',
          protocol: body?.protocol || 'GB28181',
          stream: body?.stream || 'MAIN',
          startedAt: nowIso(),
          sender: { packets: 120, bytes: 184320, bitrateKbps: 1024 },
          receiver: isExternal ? undefined : simulateTimeout ? { packets: 0, bytes: 0 } : { packets: 118, bytes: 181200, firstFrameMs: 145 },
          receiverObservation: isExternal ? 'UNOBSERVABLE' : 'LOCAL',
          stages: [
            { name: 'SIGNAL', state: 'SUCCEEDED', durationMs: 18 },
            { name: 'SEND', state: 'SUCCEEDED', durationMs: 46 },
            { name: 'FIRST_PACKET', state: isExternal ? 'UNCONFIRMED' : simulateTimeout ? 'TIMEOUT' : 'SUCCEEDED', durationMs: simulateTimeout ? 3000 : 88 },
            { name: 'DECODE', state: isExternal ? 'UNCONFIRMED' : simulateTimeout ? 'NOT_STARTED' : 'SUCCEEDED', durationMs: simulateTimeout ? undefined : 145 },
            { name: 'PRESENT', state: 'UNCONFIRMED' },
          ],
        };
        (sessionsByScene[sceneId] ||= []).push(sess);
        (eventsByScene[sceneId] ||= []).push({
          evidenceId: `ev-${++evSeq}`,
          seq: evSeq,
          at: nowIso(),
          operationId: sess.operationId,
          sessionId: sessId,
          labId: params.labId,
          action: 'PLAY',
          protocol: sess.protocol,
          direction: 'OUTBOUND',
          from: '本地测试上级甲',
          to: 'IPC-001',
          messageName: 'INVITE / 200 OK / ACK',
          summary: isExternal ? '设备已发流，接收端结果未确认' : simulateTimeout ? '信令与发流成功，等待接收首包超时' : '点播成功，已收到首包并完成首帧解码',
          status: simulateTimeout ? 'TIMEOUT' : isExternal ? 'UNCONFIRMED' : 'SUCCEEDED',
          durationMs: 145,
          stages: sess.stages,
          isHeartbeat: false,
          raw: 'INVITE sip:34020000001310000001@127.0.0.1:5060 SIP/2.0\nv=0\ns=Play',
        });
        const op = makeOp('play', { sceneId, labId: params.labId, sessionId: sessId });
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'sessions':
        return jsonRes(200, { items: sessionsByScene[sceneId] || [] });
      case 'stopSession': {
        const s = (sessionsByScene[sceneId] || []).find((x) => x.sessionId === params.sessionId);
        if (s) {
          s.state = 'STOPPED';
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
        const evs = eventsByScene[sceneId] || [];
        return jsonRes(200, {
          items: evs,
          earliestSeq: evs.length ? 1 : 0,
          lastSeq: evs.length ? evs[evs.length - 1].seq : 0,
          nextAfter: evs.length ? evs[evs.length - 1].seq : 0,
          history: 'COMPLETE',
        });
      }
      case 'captures':
        return jsonRes(200, { items: capturesByScene[sceneId] || [] });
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
          range: { mode: 'SELECTION' },
          availability: 'COMPLETE',
          steps: [
            {
              order: 1,
              operationId: 'play',
              actor: 'LOCAL_PEER',
              summary: '发起实时点播',
              observed: { firstPacket: 'SUCCEEDED', decode: 'SUCCEEDED' },
              suggestions: ['断言 FIRST_PACKET === SUCCEEDED', '断言 DECODE === SUCCEEDED'],
            },
          ],
          missingIds: [],
          evidence: [],
        });
      case 'tasks':
        return jsonRes(200, { items: tasks });
      case 'startPressure': {
        const tId = `task-press-${Date.now().toString(36)}`;
        tasks.unshift({
          taskId: tId,
          sceneId,
          operationId: `op-${tId}`,
          type: 'PRESSURE',
          state: 'RUNNING',
          identityPolicy: body?.identityPolicy || 'FIXED',
          startedAt: nowIso(),
          counts: { planned: body?.count || 16, executed: 8, passed: 8, failed: 0, skipped: 0, unconfirmed: 0 },
          pressure: body,
          cleanup: { local: 'PENDING', remote: 'PENDING', restored: 'NOT_NEEDED', remaining: [] },
        });
        const op = makeOp('startPressure', { sceneId, taskId: tId });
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
        return jsonRes(200, settings);
      case 'configureSettings': {
        settings.saved = { ...settings.saved, ...(body?.settings || body) };
        settings.revision += 1;
        if (body?.apply === 'LATER') {
          settings.applyState = 'PENDING';
        } else {
          settings.active = structuredClone(settings.saved);
          settings.activeRevision = settings.revision;
          settings.applyState = 'ACTIVE';
        }
        const op = makeOp('configureSettings');
        return jsonRes(202, { runId: instance.runId, operationId: op.operationId, requestId: op.requestId, action: op.action, state: 'ACCEPTED', replayed: false, acceptedAt: op.acceptedAt });
      }
      case 'applySettings': {
        if (body?.action === 'DISCARD') {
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
        return jsonRes(200, { items: backups });
      case 'backup': {
        const bId = `bkp-${Date.now().toString(36)}`;
        backups.unshift({
          backupId: bId,
          name: body?.name || `本地备份 ${new Date().toLocaleTimeString()}`,
          createdAt: nowIso(),
          formatVersion: '2',
          sha256: 'f0e1d2c3b4a5968778695a4b3c2d1e0ff0e1d2c3b4a5968778695a4b3c2d1e0f',
          revision: settings.revision,
          sizeBytes: 51200,
          objects: { scenes: scenes.length, devices: Object.values(devicesByScene).flat().length, reports: reports.length },
        });
        const op = makeOp('backup');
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
