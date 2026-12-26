import { DS2_OPERATION_LIST } from './catalog';
import type { DS2TransportRequest, DS2TransportResponse } from './client';
import type { DS2Device, DS2Lab, DS2Operation, DS2Peer, DS2Plan, DS2Scene, DS2Session, DS2Target } from './types';
import {
  allowed, check, credentials, endpoints, fields, found, isId, makePeer, peerConfig, ready, Refusal, requireRole,
  supported, type Json,
} from './mock-peer-config';
import {
  authorize, bindings, channelEntries, controllerActions, deviceTarget, findDevice, findPeer, labOf,
  managedActions, peerTarget, profiles, resolvePair, type DynamicRegistrationEntry, type Scene,
} from './mock-lab-access';
import { bindingOwner, checkListener, refresh, registration, registrations, setPower, syncBindings, updateDeviceStatus } from './mock-registrations';

interface OfflineState {
  runId: string;
  scenes: DS2Scene[];
  peers: Record<string, DS2Peer[]>;
  devices: Record<string, DS2Device[]>;
  labs: Record<string, DS2Lab[]>;
  sessions: Record<string, DS2Session[]>;
  events: Record<string, Json[]>;
  operations: Record<string, DS2Operation>;
  observationMs: () => number;
  nextSequence: () => number;
  makeOp: (action: string, extra: Partial<DS2Operation>) => DS2Operation;
  makePlan: (action: string, extra: Partial<DS2Plan>) => DS2Plan;
}

const now = () => new Date().toISOString();
const response = (status: number, value: unknown) => ({
  status, headers: { 'content-type': 'application/json' }, json: JSON.parse(JSON.stringify(value)),
});
export const safeLog = (obj: Json) => JSON.parse(JSON.stringify(obj, (key, value) =>
  /^(password|secret|authorization|x-ds-token|cookie)$/i.test(key) ? undefined : value));

export function canonical(input: unknown): string {
  return JSON.stringify(input, (_, value) => value && typeof value === 'object' && !Array.isArray(value)
    ? Object.fromEntries(Object.entries(value).sort(([a], [b]) => a.localeCompare(b))) : value);
}

const handled = new Set([
  'operations', 'device', 'peer', 'peers', 'createPeer', 'configurePeer', 'applyPeer', 'deletePeer', 'peerPower', 'discover',
  'registrations', 'relations', 'capabilities', 'endpoints', 'credentials', 'byRequest', 'operation',
  'openLab', 'quickPair', 'labView', 'closeLab', 'labs', 'labExternalView', 'timeline', 'evidence',
  'ports', 'alarm', 'alarms', 'channelPower', 'ptz', 'injectFault', 'recoverFault', 'openPreview', 'preview', 'previewLease', 'previewContent',
  'queryResult', 'sessions', 'session', 'subscriptions', 'noteManualStep', 'extract', 'channel', 'power', 'protocolPower',
  ...managedActions, ...controllerActions,
]);

function matches(q: Json, obj: Json, keys: string[]) {
  return keys.every(k => !q[k] || obj[k] === q[k]);
}
function matchesPair(q: Json, pair: DS2Lab['pair']) {
  return matches(q, pair, ['protocol', 'channelId']) &&
    (!q.deviceId || [pair.initiator, pair.responder].some(t => t?.kind === 'DEVICE' && t.id === q.deviceId)) &&
    (!q.peerId || [pair.initiator, pair.responder].some(t => t?.kind === 'PEER' && t.id === q.peerId));
}

function forSelection(s: Scene, q: Json) {
  if (q.labId) {
    const lab = labOf(s, q.labId);
    const res = resolvePair(s, lab.pair);
    allowed(matchesPair(q, lab.pair) && (!q.managedPeerId || ((res.peer || res.dynamic) && q.managedPeerId === res.managed.id)));
    return res;
  }
  ready(q.peerId && (q.deviceId || q.managedPeerId), '请选择双方或实验室');
  allowed(!(q.deviceId && q.managedPeerId));
  const controller = peerTarget(s.sceneId, q.peerId);
  const managed = q.deviceId ? deviceTarget(s.sceneId, q.deviceId) : peerTarget(s.sceneId, q.managedPeerId);
  const protocol = q.protocol ?? (findPeer(s, q.peerId).active.role === 'ONVIF_CLIENT' ? 'ONVIF' : 'GB28181');
  return resolvePair(s, { protocol, ...(protocol === 'ONVIF' ? { initiator: controller, responder: managed } :
    { initiator: managed, responder: controller }), channelId: q.channelId, leaseId: q.leaseId, profileToken: q.profileToken });
}

function quickController(s: Scene, role: string) {
  const choices = s.peers.filter(p => p.active.source === 'LOCAL' && p.active.role === role);
  if (choices.length > 1) throw new Refusal(409, 'AMBIGUOUS', '存在多个本地对端，请明确选择');
  return choices[0];
}

function capability(s: Scene, q: Json, action: string) {
  supported(!q.sipTransport || q.sipTransport === 'UDP');
  supported(q.version !== '2011' && q.profile !== 'M');
  const current = q.labId ? forSelection(s, q) : undefined;
  const peer = q.peerId ? findPeer(s, q.peerId) : current?.master;
  if (peer && !managedActions.includes(action)) requireRole(matches(q, peer.active, ['role', 'source']));
  if (q.deviceId) {
    const d = findDevice(s, q.deviceId);
    requireRole(!q.protocol || d.active.protocols.includes(q.protocol));
    supported(!q.networkMode || q.networkMode === d.active.network.mode);
  }
  if (q.managedPeerId && !current?.dynamic &&
      !(s.dynamicRegistrations || []).some(d => d.targetId === q.managedPeerId || d.linkedPeerId === q.managedPeerId)) {
    findPeer(s, q.managedPeerId);
  }
  if (action === 'quickPair' && (q.deviceId || q.managedPeerId)) {
    const role = q.role ?? peer?.active.role ?? (q.protocol === 'ONVIF' ? 'ONVIF_CLIENT' : 'GB_UPPER');
    const protocol = q.protocol ?? (role === 'ONVIF_CLIENT' ? 'ONVIF' : 'GB28181');
    requireRole((q.source ?? peer?.active.source) !== 'EXTERNAL' && role === (protocol === 'GB28181' ? 'GB_UPPER' : 'ONVIF_CLIENT'));
    if (q.deviceId) requireRole(findDevice(s, q.deviceId).active.protocols.includes(protocol));
    else {
      const managed = findPeer(s, q.managedPeerId);
      requireRole(protocol === 'GB28181' ? ['GB_DEVICE', 'GB_LOWER'].includes(String(managed.active.role))
        : managed.active.role === 'ONVIF_DEVICE');
    }
    quickController(s, role);
    return;
  }
  supported(action !== 'playbackControl');
  const remote = controllerActions.includes(action);
  const managed = managedActions.includes(action);
  if (remote || managed || action === 'openLab' || action === 'quickPair') {
    if (!q.labId && !q.peerId && !q.deviceId && !q.managedPeerId) {
      requireRole(!(remote && q.source === 'EXTERNAL') && !(managed && q.protocol === 'ONVIF'));
      if (remote && q.role) requireRole(['GB_UPPER', 'ONVIF_CLIENT'].includes(q.role));
      if (action === 'play') supported(q.mediaEngine !== 'ZLM' &&
        (!q.mediaTransport || (q.protocol === 'ONVIF' ? ['RTSP_TCP', 'RTSP_UDP'].includes(q.mediaTransport) : q.mediaTransport === 'UDP')));
      return;
    }
    const res = current ?? forSelection(s, q);
    const actor = managed ? { role: res.role, source: res.peer?.active.source ?? (res.dynamic ? 'EXTERNAL' : 'LOCAL') } : res.master.active;
    requireRole(matches(q, actor, ['source', 'role']));
    if (q.leaseId && res.binding?.leaseId !== q.leaseId) throw new Refusal(410, 'EXPIRED', '租约已失效');
    if (q.version) supported(res.gb && q.version === (res.master.active.version ?? '2016'));
    if (q.profile) supported(!res.gb && profiles(res).includes(q.profile));
    if (action === 'quickPair') requireRole(res.master.active.source === 'LOCAL');
    if (remote || managed) authorize(res, action, { transport: q.mediaTransport, mediaEngine: q.mediaEngine, profileToken: q.profileToken });
    return;
  }
  if (action === 'peerPower') allowed((peer?.active.source ?? q.source) !== 'EXTERNAL');
  if (action === 'discover' || action === 'registrations') {
    requireRole((peer?.active.role ?? q.role) === (action === 'discover' ? 'ONVIF_CLIENT' : 'GB_UPPER') &&
      (peer?.active.source ?? q.source) !== 'EXTERNAL');
    if (action === 'discover') ready(peer?.status.state === 'READY', '本地客户端未启动');
  }
  if (['power', 'injectFault', 'ptz', 'alarm', 'channelPower'].includes(action)) {
    const device = current?.device ?? (q.deviceId ? findDevice(s, q.deviceId) : undefined);
    requireRole(device);
    if (action !== 'power') {
      const id = current?.pair.channelId ?? q.channelId;
      const ch = device.status.channels?.find(c => c.channelId === id);
      ready(ch && (action === 'channelPower' || ch.online), '请选择有效的设备通道');
      if (action === 'ptz') supported(ch.capabilities.includes('PTZ'));
    }
  }
}

function capabilities(s: Scene, q: Json) {
  return DS2_OPERATION_LIST.filter(spec => !q.action || spec.operationId === q.action).map(spec => {
    const action = spec.operationId;
    const conditional = [...managedActions, ...controllerActions, 'discover', 'startPressure', 'checkCompatibility'].includes(action);
    const row = {
      action, method: spec.method, path: spec.path, parameters: [...spec.pathParams, ...spec.queryParams],
      prerequisites: conditional ? ['角色、授权、协议和目标就绪'] : [], example: 'sim v2 ' + action,
      support: conditional ? 'CONDITIONAL' : 'SUPPORTED', available: true,
    };
    if (Object.keys(q).every(k => ['limit', 'cursor', 'action'].includes(k))) return row;
    try {
      capability(s, q, action);
      return row;
    } catch (e) {
      if (!(e instanceof Refusal)) throw e;
      const support = q.version === '2011' || q.profile === 'M' ? 'UNVERIFIED' : e.code === 'UNSUPPORTED' ? 'UNSUPPORTED' : row.support;
      return { ...row, support, available: false, reason: e.message, code: e.code };
    }
  });
}

function relations(s: Scene, q: Json, runId: string) {
  const items: Json[] = [];
  for (const owner of [...s.devices, ...s.peers.filter(p => ['GB_DEVICE', 'GB_LOWER', 'ONVIF_DEVICE'].includes(String(p.active.role)))]) {
    for (const master of s.peers.filter(p => ['GB_UPPER', 'ONVIF_CLIENT'].includes(String(p.active.role)))) {
      const managed = bindingOwner(owner);
      const controller = peerTarget(s.sceneId, String(master.status.peerId));
      const gb = master.active.role === 'GB_UPPER';
      const pair = gb ? { protocol: 'GB28181', initiator: managed, responder: controller } :
        { protocol: 'ONVIF', initiator: controller, responder: managed };
      try {
        const res = resolvePair(s, pair);
        if (!matchesPair(q, { ...pair, channelId: q.channelId })) continue;
        if (gb && !res.binding && q.includeCandidates !== 'true' && owner.active.upperPeerId !== controller.id) continue;
        if (q.channelId && !channelEntries(res).some(e => e.target.id === q.channelId)) continue;
        const relationId = 'rel-' + managed.id + '-' + controller.id;
        if (q.relationId && q.relationId !== relationId) continue;
        const binding = res.binding;
        const state = binding?.state === 'REJECTED' ? 'FAILED' : binding?.state === 'EXPIRED' ? 'EXPIRED' :
          binding?.state === 'MANUAL_OFF' ? 'OFFLINE' :
          (gb ? binding?.state === 'REGISTERED' : res.device?.status.onvif === 'READY' && master.status.state === 'READY') ? 'READY' : 'UNTRIED';
        const source = master.active.source === 'EXTERNAL' || owner.active.source === 'EXTERNAL' ? 'EXTERNAL' : 'LOCAL';
        items.push({ relationId, pair, state, eligible: !binding || state === 'READY', bindingId: binding?.bindingId,
          issue: binding?.issue, source, ...(source === 'LOCAL' && binding && {
            origin: res.device ? 'LOCAL_DEVICE' : 'LOCAL_LOWER', resolvedRole: res.role,
            ...(binding.leaseId && { runId, upperGeneration: binding.upperGeneration, leaseId: binding.leaseId }),
          }) });
      } catch (e) {
        if (!(e instanceof Refusal)) throw e;
      }
    }
  }
  return items;
}

export function createPeerLab(state: OfflineState) {
  const { runId, operations } = state;
  const ledger = new Map<string, { signature: string; op: DS2Operation }>();
  const plans = new Map<string, { signature: string; plan: DS2Plan }>();
  const results = new Map<string, Json>();
  const subscriptions = new Map<string, Json>();
  const previews = new Map<string, Json>();
  const faults = new Map<string, Json>();
  const alarms = new Map<string, Json>();
  const dynamicByScene: Record<string, DynamicRegistrationEntry[]> = {};
  let seq = 100;
  const nextId = () => 'mock-' + ++seq;
  const scene = (sceneId: string): Scene => ({
    sceneId, peers: state.peers[sceneId], devices: state.devices[sceneId], labs: state.labs[sceneId],
    dynamicRegistrations: (dynamicByScene[sceneId] ??= []),
  });
  const peers = () => Object.values(state.peers).flat();
  const devices = () => Object.values(state.devices).flat();
  function syncDevice(d: DS2Device, start = false) {
    updateDeviceStatus(d);
    syncBindings(scene(d.status.sceneId!), d, nextId, start);
  }
  function checkDeviceListener(cfg: Json, self?: DS2Device) {
    if (!cfg.protocols.includes('GB28181') || !cfg.network?.sipPort) return;
    checkListener({ source: 'LOCAL', role: 'GB_DEVICE', network: cfg.network }, peers(), devices().filter(d => d !== self));
  }
  function initScene(sceneId: string) {
    const s = scene(sceneId);
    for (const p of s.peers) {
      const running = p.status.state === 'READY';
      if (running) {
        p.status.generation = 0;
        setPower(p, true, peers(), devices());
      }
    }
    for (const d of s.devices) syncDevice(d, true);
    for (const p of s.peers) if (p.active.role === 'GB_LOWER' && p.active.source === 'LOCAL') syncBindings(s, p, nextId, true);
    refresh(s, runId);
  }

  async function handle(req: DS2TransportRequest, params: Record<string, string>, body: Json): Promise<DS2TransportResponse | undefined> {
    const action = req.operation.operationId;
    if (!handled.has(action)) return;
    const q = Object.fromEntries(new URLSearchParams(req.url.split('?')[1]));
    const sceneId = params.sceneId ?? q.sceneId ?? 'scene-default';
    const key = req.headers['Idempotency-Key'];
    const mode = req.headers['X-DS-Mode'];
    const rev = req.headers['If-Match'];
    const planId = req.headers['X-DS-Plan'];
    const confirm = req.headers['X-DS-Confirm'];
    const s = scene(sceneId);
    const sessions = state.sessions[sceneId];
    const events = state.events[sceneId];
    const { peerId, labId, deviceId, sessionId } = params;
    const ok = (value: unknown) => response(200, value);
    const page = (rows: unknown[]) => {
      const start = Number(q.cursor ?? 0);
      const size = Number(q.limit ?? 200);
      check(Number.isInteger(size) && size > 0 && size <= 200 && Number.isInteger(start) && start >= 0, '/limit');
      return ok({ items: rows.slice(start, start + size), asOf: now(), total: rows.length,
        nextCursor: start + size < rows.length ? String(start + size) : undefined });
    };
    let signature = '';
    let content = '';
    const receipt = (op: DS2Operation, replayed: boolean) => response(202, {
      runId, operationId: op.operationId, requestId: op.requestId, action, state: replayed ? op.state : 'ACCEPTED', replayed, acceptedAt: op.acceptedAt,
    });
    function accept(target: DS2Target, extra: Partial<DS2Operation> = {}) {
      const status = extra.state ?? 'SUCCEEDED';
      const effect = extra.effect ?? 'APPLIED';
      const op = state.makeOp(action, {
        sceneId, requestId: key, peerId, deviceId, labId, sessionId,
        targets: [target], stages: [], results: [{ state: status, effect, target }], ...extra,
      });
      ledger.set(key, { signature, op });
      return op;
    }
    function finish(target: DS2Target, extra: Partial<DS2Operation> = {}) {
      return receipt(accept(target, extra), false);
    }
    function record(op: DS2Operation | undefined, actor: DS2Target, recipient: DS2Target, message: string, phase: string, extra: Json = {}) {
      const seq = state.nextSequence();
      events.push({ evidenceId: 'ev-' + seq, seq, runId, sceneId, at: now(), elapsedMs: 0, actor, recipient,
        observation: 'LOCAL', protocol: 'CONTROL', message: '离线 Mock · ' + message, fields: [], phase,
        operationId: op?.operationId, labId: op?.labId, sessionId: op?.sessionId, ...extra });
    }
    function move(channel: NonNullable<DS2Device['status']['channels']>[number], command: Json) {
      supported(channel.capabilities.includes('PTZ'));
      supported(['GOTO', 'STOP', 'MOVE'].includes(command.action));
      fields(command, command.action === 'GOTO' ? ['action', 'pose'] : command.action === 'MOVE' ?
        ['action', 'pan', 'tilt', 'zoom', 'timeoutMs'] : ['action']);
      const pose = command.pose ?? channel.ptz?.pose ?? { panDeg: 0, tiltDeg: 0, zoom: 1 };
      if (command.action === 'GOTO') {
        fields(command.pose, ['panDeg', 'tiltDeg', 'zoom'], '/pose');
        check([pose.panDeg, pose.tiltDeg, pose.zoom].every(Number.isFinite) && Math.abs(pose.panDeg) <= 180 &&
          Math.abs(pose.tiltDeg) <= 90 && pose.zoom >= 1 && pose.zoom <= 100, '/pose');
      }
      if (command.action === 'MOVE') check([command.pan, command.tilt, command.zoom].every(v => Number.isFinite(v) && Math.abs(v) <= 1) &&
        Number.isInteger(command.timeoutMs) && command.timeoutMs > 0, '/timeoutMs');
      channel.ptz = { pose, moving: command.action === 'MOVE', direction: command.action, speed: Math.abs(command.pan ?? 0), presets: [] };
    }
    function uniqueIdentity(cfg: Json, self?: DS2Peer) {
      if (!cfg.gbId) return;
      const duplicate = s.peers.some(p => p !== self && [p.active, p.saved].some(c => c.source === cfg.source &&
        c.gbId === cfg.gbId && (cfg.source === 'LOCAL' || (cfg.upperPeerId && cfg.upperPeerId === c.upperPeerId))));
      if (duplicate) throw new Refusal(409, 'RESOURCE_CONFLICT', '国标身份已占用');
    }
    function plan(target: DS2Target, scope: unknown, changes: Json[] = []) {
      const fingerprint = canonical([content, scope]);
      if (mode === 'PREVIEW') {
        const plan = state.makePlan(action, { targets: [target], requiresConfirmation: req.operation.supportsConfirm, changes });
        plans.set(plan.planId, { plan, signature: fingerprint });
        return ok(plan);
      }
      if (mode !== 'EXECUTE' || !planId || (req.operation.supportsConfirm && confirm !== 'YES')) {
        throw new Refusal(428, 'PLAN_REQUIRED', '请先预览并按要求确认');
      }
      const item = plans.get(planId);
      if (!item || item.signature !== fingerprint || Date.parse(item.plan.expiresAt) <= Date.now()) {
        throw new Refusal(409, 'STALE_PLAN', '计划或作用范围已变化，请重新预览');
      }
      plans.delete(planId);
    }

    try {
      if (req.headers['X-DS-Run'] && req.headers['X-DS-Run'] !== runId) throw new Refusal(403, 'INSTANCE_MISMATCH', '运行实例已变化');
      const currentScene = found(state.scenes.find(row => row.sceneId === sceneId));
      for (const [id, fault] of faults) {
        if (fault.sceneId !== sceneId || fault.expiresAt > Date.now()) continue;
        faults.delete(id);
        const owner = s.labs.find(l => l.labId === fault.labId);
        if (owner) owner.activeFaultIds = owner.activeFaultIds.filter(faultId => faultId !== id);
      }
      if (req.operation.isAsync) {
        check(isId(key), '/Idempotency-Key');
        check(body && typeof body === 'object' && !Array.isArray(body), '/');
        check(!mode || req.operation.supportsPlan, '/X-DS-Mode');
        // Keep a request fingerprint for replay and plan comparison, never the original credential.
        const bytes = new TextEncoder().encode(canonical([req.method, req.url.split('?')[0], q, rev, body]));
        content = Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))).join('.');
        signature = canonical([content, mode, planId, confirm]);
        const previous = ledger.get(key);
        if (previous) {
          if (previous.signature !== signature) throw new Refusal(409, 'IDEMPOTENCY_CONFLICT', '同一请求键已用于其他输入');
          return receipt(previous.op, true);
        }
      }
      refresh(s, runId, (owner, binding) => {
        record(undefined, peerTarget(sceneId, binding.peerId), bindingOwner(owner), '注册租约 EXPIRED', 'REGISTER', {
          bindingId: binding.bindingId, leaseId: binding.leaseId, upperGeneration: binding.upperGeneration,
          origin: owner.status.deviceId ? 'LOCAL_DEVICE' : 'LOCAL_LOWER',
        });
      });
      switch (action) {
        case 'operations': return page(Object.values(operations).filter(op =>
          matches(q, op, ['sceneId', 'labId', 'sessionId', 'taskId', 'deviceId', 'peerId', 'action', 'state']) &&
          (!q.channelId || op.targets.some(t => t.kind === 'CHANNEL' && t.id === q.channelId))));
        case 'operation': return ok(found(Object.values(operations).find(op => op.operationId === params.operationId)));
        case 'byRequest': return ok(found(Object.values(operations).find(op => op.requestId === params.requestId)));
        case 'peers': return page(s.peers.map(p => p.status).filter(p =>
          matches(q, p, ['role', 'source']) && (!q.name || String(p.name).includes(q.name))));
        case 'ports': {
          const owners = [...peers(), ...devices()];
          return page(owners.flatMap(o => {
            const owner = bindingOwner(o);
            if (q.sceneId && owner.sceneId !== q.sceneId) return [];
            if (q.deviceId && (owner.kind !== 'DEVICE' || owner.id !== q.deviceId)) return [];
            const net = o.active.network as Json | undefined;
            const addr = (owner.kind === 'PEER' ? o.status.listenAddress : o.status.gb === 'READY' && net?.sipPort ?
              { ip: net.bindIp ?? '127.0.0.1', port: net.sipPort } : undefined) as Json | undefined;
            if (!addr || !matches(q, addr, ['ip']) || (q.port && Number(q.port) !== addr.port) ||
              (q.transport && q.transport !== 'UDP')) return [];
            return [{ ...addr, transport: 'UDP', shared: false, owners: [owner], state: 'LISTENING',
              purpose: owner.kind === 'PEER' ? 'SIP_PEER' : 'SIP_DEVICE' }];
          }));
        }
        case 'peer': return ok(findPeer(s, peerId));
        case 'credentials': return page(credentials.filter(c => (!q.protocol || q.protocol === 'ANY' || q.protocol === c.protocol) && q.ready !== 'false'));
        case 'endpoints': return page(endpoints.filter(e => !q.role || q.role === e.role));
        case 'capabilities': return page(capabilities(s, q));
        case 'relations': return page(relations(s, q, runId));
        case 'registrations': {
          const p = findPeer(s, peerId);
          requireRole(p.active.role === 'GB_UPPER' && p.active.source === 'LOCAL');
          return page(registrations(s, p, runId).filter(r => matches(q, r.state, ['bindingId', 'gbId'])));
        }
        case 'createPeer': {
          const regRef = body?.registrationRef;
          const cfg = peerConfig(body, s.peers, s.devices, seq + 1, undefined, { allowRegistrationRef: regRef !== undefined });
          if (regRef !== undefined) {
            const master = findPeer(s, cfg.upperPeerId);
            const dynList = s.dynamicRegistrations || [];
            const entry = dynList.find(item =>
              item.sceneId === sceneId &&
              item.upperPeerId === cfg.upperPeerId &&
              (item.targetId === regRef.target.id || item.linkedPeerId === regRef.target.id) &&
              item.leaseId === regRef.leaseId &&
              item.runId === regRef.runId &&
              item.upperGeneration === regRef.upperGeneration,
            );
            if (!entry || regRef.target.sceneId !== sceneId || entry.deviceGbId !== cfg.gbId ||
                entry.state !== 'REGISTERED' || Date.parse(entry.expiresAt) <= Date.now() ||
                master.status.state !== 'READY' || master.status.generation !== entry.upperGeneration) {
              throw new Refusal(410, 'EXPIRED', '动态注册租约已过期或不属于当前上级代次', '/registrationRef');
            }
            if (entry.resolvedRole && entry.resolvedRole !== cfg.role) {
              throw new Refusal(422, 'ROLE_MISMATCH', '角色冲突：当前租约已确认为 ' + entry.resolvedRole, '/role');
            }
            const matchesExisting = s.peers.filter(p =>
              p.active.source === 'EXTERNAL' &&
              p.active.gbId === cfg.gbId &&
              (!p.active.upperPeerId || p.active.upperPeerId === cfg.upperPeerId),
            );
            if (matchesExisting.length > 1) {
              throw new Refusal(409, 'AMBIGUOUS', '存在多个匹配的外部档案，请先清理冲突档案');
            }
            if (matchesExisting.length === 1) {
              const existing = matchesExisting[0];
              if (existing.active.role !== cfg.role) {
                throw new Refusal(422, 'ROLE_MISMATCH', '角色冲突：已有外部档案角色为 ' + String(existing.active.role), '/role');
              }
              const existingId = String(existing.status.peerId);
              entry.origin = 'EXTERNAL_PEER';
              entry.resolvedRole = cfg.role;
              entry.linkedPeerId = existingId;
              refresh(s, runId);
              return finish(peerTarget(sceneId, existingId), { peerId: existingId, effect: 'APPLIED' });
            }
            const id = nextId();
            const p = makePeer(sceneId, id, cfg);
            s.peers.push(p);
            entry.origin = 'EXTERNAL_PEER';
            entry.resolvedRole = cfg.role;
            entry.linkedPeerId = id;
            currentScene.peerCount = s.peers.length;
            refresh(s, runId);
            return finish(peerTarget(sceneId, id), { peerId: id, effect: 'SAVED' });
          }
          uniqueIdentity(cfg);
          checkListener(cfg, peers(), devices());
          const id = nextId();
          const p = makePeer(sceneId, id, cfg);
          s.peers.push(p);
          if (cfg.role === 'GB_LOWER' && cfg.source === 'LOCAL') syncBindings(s, p, nextId);
          currentScene.peerCount = s.peers.length;
          return finish(peerTarget(sceneId, id), { peerId: id, effect: 'SAVED' });
        }
        case 'peerPower':
        case 'discover': {
          const p = findPeer(s, peerId);
          if (action === 'discover') {
            requireRole(p.active.source === 'LOCAL' && p.active.role === 'ONVIF_CLIENT');
            ready(p.status.state === 'READY', '客户端尚未就绪');
            fields(body, ['targetRef', 'timeoutMs', 'labId']);
            if (body.labId) {
              const res = resolvePair(s, labOf(s, body.labId).pair);
              requireRole(!res.gb && res.master === p);
            }
            allowed(body.targetRef === 'loopback');
            check(Number.isInteger(body.timeoutMs) && body.timeoutMs > 0, '/timeoutMs');
            p.status.discoveredCount = 1;
          } else {
            allowed(p.active.source === 'LOCAL');
            fields(body, ['action']);
            check(['START', 'STOP', 'RESTART'].includes(body.action), '/action');
            if (body.action !== 'START' || p.status.state !== 'READY') {
              setPower(p, body.action !== 'STOP', peers(), devices());
              if (p.active.role === 'GB_LOWER') syncBindings(s, p, nextId, true);
            }
          }
          refresh(s, runId);
          return finish(peerTarget(sceneId, peerId));
        }
        case 'configurePeer':
        case 'applyPeer':
        case 'deletePeer': {
          const p = findPeer(s, peerId);
          const target = peerTarget(sceneId, peerId);
          check(rev, '/If-Match');
          if (rev !== '"' + p.revision + '"') {
            throw new Refusal(412, 'STALE_REVISION', '请重新读取测试端配置', undefined,
              { currentRevision: p.revision, changes: [{ path: '/revision', after: String(p.revision) }] });
          }
          const attached = s.labs.filter(l => !l.closedAt && matchesPair({ peerId }, l.pair)).map(l => l.labId);
          const scope = [p.revision, p.status.generation, p.status.state, attached, p.status.associations,
            sessions.filter(row => row.peerId === peerId && row.state !== 'RELEASED').map(row => row.sessionId)];
          if (action === 'deletePeer') {
            fields(body, ['confirm']);
            check(body.confirm === 'DELETE', '/confirm');
            const linked = [...s.peers, ...s.devices].some(o => [o.saved, o.active].some((cfg: Json) =>
              cfg.upperPeerId === peerId || cfg.uppers?.some((u: Json) => u.peerId === peerId)));
            if (linked || attached.length) throw new Refusal(409, planId ? 'STALE_PLAN' : 'BUSY', '仍有绑定或观察视图引用该测试端');
            const preview = plan(target, scope, [{ path: '/peer', before: p.active.name }]);
            if (preview) return preview;
            s.peers.splice(s.peers.indexOf(p), 1);
            currentScene.peerCount = s.peers.length;
            return finish(target);
          }
          let next: Json;
          if (action === 'configurePeer') {
            fields(body, ['apply', 'config']);
            check(['NOW', 'LATER'].includes(body.apply), '/apply');
            next = peerConfig(body.config, s.peers, s.devices, seq + 1, p.saved);
          } else {
            fields(body, ['action', 'revision']);
            check(body.revision === p.revision && ['APPLY', 'DISCARD'].includes(body.action), '/revision');
            ready(p.applyState === 'PENDING', '没有待生效配置');
            next = body.action === 'APPLY' ? p.saved : p.active;
          }
          uniqueIdentity(next, p);
          if (next.role === 'GB_LOWER' && next.source === 'LOCAL' && action === 'applyPeer') {
            const { passwordConfigured, credentialReady, ...input } = next;
            peerConfig(input, s.peers, s.devices, seq + 1, next);
          }
          const running = p.status.state === 'READY';
          const deferred = body.apply === 'LATER';
          if (!deferred) checkListener(next, peers(), devices(), p);
          const changes = Object.keys({ ...p.saved, ...next }).filter(k => canonical(p.saved[k]) !== canonical(next[k]))
            .map(k => ({ path: '/config/' + k }));
          const preview = plan(target, scope, changes);
          if (preview) return preview;
          p.saved = structuredClone(next);
          p.revision++;
          p.applyState = deferred ? 'PENDING' : 'ACTIVE';
          if (!deferred) {
            p.active = structuredClone(next);
            p.activeRevision = p.revision;
            if (running && body.action !== 'DISCARD') setPower(p, true, peers(), devices());
            if (next.role === 'GB_LOWER' && next.source === 'LOCAL') syncBindings(s, p, nextId, running);
          }
          refresh(s, runId);
          return finish(target, { effect: deferred ? 'PENDING' : 'APPLIED' });
        }
        case 'power':
        case 'protocolPower': {
          const d = findDevice(s, deviceId);
          check(['START', 'STOP', 'RESTART'].includes(body.action), '/action');
          fields(body, ['action']);
          const start = body.action !== 'STOP';
          if (start && params.protocol !== 'ONVIF') checkDeviceListener(d.active, d);
          if (action === 'power') {
            if (start && (d.status.power !== 'ON' || body.action === 'RESTART')) d.status.generation = Number(d.status.generation) + 1;
            updateDeviceStatus(d, start ? 'ON' : 'OFF');
          } else {
            requireRole(d.active.protocols.includes(params.protocol));
            ready(d.status.power === 'ON', '设备已关机');
            d.status[params.protocol === 'GB28181' ? 'gb' : 'onvif'] = start ? 'READY' : 'STOPPED';
          }
          if (params.protocol !== 'ONVIF') syncBindings(s, d, nextId, true);
          return finish(deviceTarget(sceneId, deviceId));
        }
        case 'device':
        case 'channel': {
          // Keep legacy aliases private to the list fixture. Details use rc.4 channel sources and state.
          const d = findDevice(s, deviceId);
          const { uppers, onvifState, online, activeFaults, activeStreams, ...status } = d.status;
          const channels = d.status.channels?.map(({ name, code, ...c }) => ({
            ...c, source: d.active.channels.find(row => row.channelId === c.channelId)?.source,
          })) ?? [];
          if (action === 'channel') return ok(found(channels.find(c => c.channelId === params.channelId)));
          const faultIds = [...faults].filter(([, f]) => f.deviceId === deviceId && f.sceneId === sceneId).map(([id]) => id);
          const sessionIds = sessions.filter(session => session.target.deviceId === deviceId && !session.endedAt).map(session => session.sessionId);
          return ok({ saved: d.saved, active: d.active, revision: d.revision, activeRevision: d.activeRevision, applyState: d.applyState,
            status: { ...status, channels, uptimeMs: 0, faultIds, sessionIds } });
        }
        case 'channelPower':
        case 'ptz':
        case 'alarm':
        case 'alarms': {
          const d = findDevice(s, deviceId);
          const { channelId } = params;
          const channel = found(d.status.channels?.find(c => c.channelId === channelId));
          const target = { kind: 'CHANNEL', id: channelId, sceneId, deviceId };
          if (body?.labId) {
            const lab = labOf(s, body.labId);
            allowed(resolvePair(s, lab.pair).device === d && lab.pair.channelId === channelId);
          }
          const channelAlarms = [...alarms.values()].filter(a => a.sceneId === sceneId && a.deviceId === deviceId && a.channelId === channelId);
          if (action === 'alarms') return page(channelAlarms.map(({ sceneId, deviceId, ...row }) => row));
          ready(d.status.power === 'ON', '设备已关机');
          if (action === 'channelPower') {
            fields(body, ['online', 'labId']);
            check(typeof body.online === 'boolean', '/online');
            channel.online = body.online;
            return finish(target, { labId: body.labId });
          }
          ready(channel.online, '通道已离线');
          if (action === 'ptz') {
            fields(body, ['command', 'labId']);
            check(body.command, '/command');
            move(channel, body.command);
            return finish(target, { labId: body.labId });
          }
          if (body.action === 'CLEAR') {
            const alarm = found(channelAlarms.find(a => a.alarmId === body.alarmId));
            alarm.state = 'CLEARED';
            alarm.changedAt = now();
            return finish(target, { labId: body.labId, alarmId: body.alarmId });
          }
          fields(body, ['action', 'type', 'labId']);
          check(body.action === 'TRIGGER' && ['MOTION', 'TAMPER', 'VIDEO_LOSS', 'INPUT', 'STORAGE'].includes(body.type), '/type');
          const alarmId = nextId();
          alarms.set(alarmId, { sceneId, deviceId, channelId, alarmId, type: body.type, state: 'ACTIVE', changedAt: now(), deliveries: [] });
          const op = accept(target, { alarmId, labId: body.labId });
          for (const binding of bindings(d)) {
            if (binding.state !== 'REGISTERED' || !binding.sharedChannels.some(c => c.channelId === channelId)) continue;
            const master = findPeer(s, binding.peerId);
            master.status.alarmCount = Number(master.status.alarmCount ?? 0) + 1;
            master.status.lastInteractionAt = now();
            const associated = body.labId && resolvePair(s, labOf(s, body.labId).pair).master === master;
            record(op, target, peerTarget(sceneId, binding.peerId), '本地报警 ' + body.type, 'NOTIFY',
              { bindingId: binding.bindingId, labId: associated ? body.labId : undefined });
          }
          return receipt(op, false);
        }
        case 'registration':
        case 'lowerRegistration': {
          fields(body, ['action', 'labId']);
          check(['REGISTER', 'UNREGISTER', 'PAUSE_HEARTBEAT', 'RESUME_HEARTBEAT'].includes(body.action), '/action');
          const owner = deviceId ? findDevice(s, deviceId) : findPeer(s, peerId);
          requireRole(deviceId ? (owner as DS2Device).active.protocols.includes('GB28181') :
            owner.active.source === 'LOCAL' && owner.active.role === 'GB_LOWER');
          const b = found(bindings(owner).find(b => b.bindingId === params.bindingId));
          const master = findPeer(s, b.peerId);
          const actor = bindingOwner(owner);
          const recipient = peerTarget(sceneId, b.peerId);
          const pair = body.labId ? labOf(s, body.labId).pair : { protocol: 'GB28181', initiator: actor, responder: recipient };
          const res = resolvePair(s, pair);
          authorize(res, action);
          allowed(res.owner === owner && res.binding === b);
          if (body.action.endsWith('HEARTBEAT')) ready(b.state === 'REGISTERED', '该绑定没有有效注册');
          const priorLease = b.leaseId;
          const issue = registration(owner, b, master, body.action, nextId);
          const op = accept({ kind: 'BINDING', sceneId, id: b.bindingId, peerId: peerId || undefined, deviceId }, {
            labId: body.labId, peerId: b.peerId, ...(issue && { state: 'FAILED', effect: 'NONE', issue }),
          });
          const meta = { bindingId: b.bindingId, origin: deviceId ? 'LOCAL_DEVICE' : 'LOCAL_LOWER',
            generation: b.generation, upperGeneration: master.status.generation || undefined };
          if (body.action === 'REGISTER') {
            record(op, actor, recipient, 'REGISTER', 'REGISTER', meta);
            if (master.active.authMode === 'DIGEST' && !issue) record(op, recipient, actor, '401 Digest 质询', 'AUTH', meta);
            if (issue?.code === 'UNREACHABLE') record(op, actor, recipient, issue.message ?? '未收到注册应答', 'REGISTER', meta);
            else record(op, recipient, actor, issue?.message ?? '200 OK', 'REGISTER', { ...meta, leaseId: b.leaseId });
          } else {
            const unregister = body.action === 'UNREGISTER';
            record(op, actor, recipient, unregister ? 'UNREGISTER Expires=0' : body.action,
              unregister ? 'REGISTER' : 'HEARTBEAT', { ...meta, leaseId: priorLease });
          }
          master.status.lastInteractionAt = now();
          refresh(s, runId);
          return receipt(op, false);
        }
        case 'labs': return page(s.labs.filter(l => matches(q, l, ['viewId', 'relationId']) && matchesPair(q, l.pair) &&
          (!q.sessionId || l.sessionIds.includes(q.sessionId))));
        case 'labView': return ok(labOf(s, labId, false));
        case 'openLab':
        case 'quickPair': {
          check(isId(body.viewId), '/viewId');
          let pair = body.pair;
          let prepared: DS2Peer | undefined;
          if (action === 'quickPair') {
            fields(body, ['protocol', 'target', 'role', 'viewId']);
            const { protocol, target, role } = body;
            requireRole(protocol === 'GB28181' ? role === 'GB_UPPER' : protocol === 'ONVIF' && role === 'ONVIF_CLIENT');
            check(target && isId(target.id), '/target');
            allowed(target.sceneId === sceneId);
            const channel = target.kind === 'CHANNEL';
            if (channel) {
              check(!!target.deviceId !== !!target.peerId, '/target');
              allowed(!target.channelId || target.channelId === target.id);
            }
            const managed = channel ? { ...target, kind: target.deviceId ? 'DEVICE' : 'PEER', id: target.deviceId || target.peerId } : target;
            const owner = managed.kind === 'DEVICE' ? findDevice(s, managed.id) : findPeer(s, managed.id);
            requireRole(managed.kind === 'DEVICE' ? (owner as DS2Device).active.protocols.includes(protocol) :
              managed.kind === 'PEER' && (protocol === 'GB28181' ? ['GB_DEVICE', 'GB_LOWER'].includes(String(owner.active.role)) :
                owner.active.role === 'ONVIF_DEVICE'));
            const selected = quickController(s, role);
            if (!selected) {
              const cfg = peerConfig({ name: '本地 ' + role, role, source: 'LOCAL' }, s.peers, s.devices, seq + 1);
              prepared = makePeer(sceneId, 'mock-' + (seq + 1), cfg);
            }
            const controller = peerTarget(sceneId, String((selected ?? prepared!).status.peerId));
            pair = { protocol, ...(protocol === 'GB28181' ? { initiator: managed, responder: controller } :
              { initiator: controller, responder: managed }), channelId: channel ? target.id : target.channelId };
          } else fields(body, ['viewId', 'pair']);
          const res = resolvePair(prepared ? { ...s, peers: [...s.peers, prepared] } : s, pair);
          if (prepared) {
            nextId();
            setPower(prepared, true, peers(), devices());
            s.peers.push(prepared);
            currentScene.peerCount = s.peers.length;
          }
          let lab = s.labs.find(l => !l.closedAt && l.viewId === body.viewId &&
            l.bindingId === res.binding?.bindingId && canonical(l.pair) === canonical(pair));
          if (!lab) {
            lab = {
              sceneId, labId: nextId(), viewId: body.viewId, pair, openedAt: now(), sessionIds: [],
              captureIds: [], activeFaultIds: [], subscriptionIds: [], bindingId: res.binding?.bindingId,
              ...(res.dynamic ? {
                runId: res.dynamic.runId,
                upperGeneration: res.dynamic.upperGeneration,
                leaseId: res.dynamic.leaseId,
                origin: res.dynamic.origin,
                resolvedRole: (res.dynamic.resolvedRole ?? pair.managedRole) as 'GB_DEVICE' | 'GB_LOWER' | undefined,
              } : {}),
              externalView: (res.master.active.source === 'EXTERNAL' ? 'UNSELECTED' : 'NOT_APPLICABLE') as unknown as DS2Lab['externalView'],
            };
            s.labs.push(lab);
          }
          return finish({ kind: 'LAB', id: lab.labId, sceneId }, { labId: lab.labId, viewId: lab.viewId, peerId: res.controller.id });
        }
        case 'closeLab':
        case 'labExternalView':
        case 'noteManualStep': {
          const lab = labOf(s, labId);
          allowed(lab.viewId === body.viewId);
          if (action === 'closeLab') fields(body, ['viewId']);
          if (action === 'labExternalView') fields(body, ['viewId', 'state']);
          const target = { kind: 'LAB', id: labId, sceneId };
          if (action === 'closeLab') {
            lab.closedAt = now();
            for (const id of lab.previewIds ?? []) {
              const preview = previews.get(id);
              if (preview) preview.state = 'RELEASED';
            }
          }
          else {
            const res = resolvePair(s, lab.pair);
            requireRole(res.master.active.source === 'EXTERNAL');
            if (action === 'noteManualStep') {
              const op = accept(target);
              record(op, res.controller, res.managed, '人工标注，未确认', 'PRESENT');
              return receipt(op, false);
            }
            check(['UNSELECTED', 'AVAILABLE', 'UNAVAILABLE', 'EXPIRED'].includes(body.state), '/state');
            lab.externalView = body.state;
          }
          return finish(target);
        }
        case 'query':
        case 'remotePtz':
        case 'remoteDevice':
        case 'subscribe':
        case 'play': {
          const lab = labOf(s, labId);
          const res = resolvePair(s, lab.pair);
          const entry = authorize(res, action, body);
          const { device, dynamic, controller, managed, binding, gb } = res;
          const d = device;
          const channel = d?.status.channels?.find(c => c.channelId === entry?.target.id);
          const control = (target: DS2Target, extra: Partial<DS2Operation> = {}) => {
            const op = accept(target, { peerId: controller.id, deviceId: d ? managed.id : undefined, initiatedBy: 'LOCAL_CONTROLLER', ...extra });
            record(op, controller, target, action, 'REQUEST', {
              bindingId: binding?.bindingId,
              ...(dynamic ? { leaseId: dynamic.leaseId, upperGeneration: dynamic.upperGeneration, origin: dynamic.origin } : {}),
            });
            return op;
          };
          if (action === 'query') {
            fields(body, ['type', 'profileToken', 'stream', 'timeoutMs']);
            const catalog = ['CATALOG', 'PROFILES'].includes(body.type);
            supported(catalog || ['DEVICE_INFO', 'STATUS', 'SERVICES', 'CAPABILITIES', 'TIME', 'PTZ_STATUS'].includes(body.type));
            const entries = catalog ? channelEntries(res) : body.type === 'PTZ_STATUS' ?
              [{ ...entry, pose: channel?.ptz ?? { pose: { panDeg: 0, tiltDeg: 0, zoom: 1 }, moving: false, direction: 'STOP', speed: 0, presets: [] } }]
              : [{ target: managed, name: d?.active.name ?? res.peer?.active.name ?? dynamic?.deviceGbId ?? managed.id, online: true,
                fields: [{ key: 'protocol', value: lab.pair.protocol }, { key: 'type', value: body.type }] }];
            const op = control(managed);
            results.set(op.operationId, {
              operationId: op.operationId, type: body.type, entries, total: entries.length,
              complete: dynamic && catalog ? (dynamic.catalogComplete ?? true) : true,
              ...(dynamic ? { leaseId: dynamic.leaseId, upperGeneration: dynamic.upperGeneration } : {}),
            });
            return receipt(op, false);
          }
          if (action === 'remotePtz') {
            if (channel) move(channel, body);
            else {
              supported(['GOTO', 'STOP', 'MOVE'].includes(body.action));
              fields(body, body.action === 'GOTO' ? ['action', 'pose'] : body.action === 'MOVE' ?
                ['action', 'pan', 'tilt', 'zoom', 'timeoutMs'] : ['action']);
            }
            return receipt(control(entry!.target), false);
          }
          if (action === 'remoteDevice') {
            fields(body, body.action === 'SET_TIME' ? ['action', 'at'] : body.action === 'FACTORY_RESET' ? ['action', 'confirm'] : ['action']);
            supported(['SET_TIME', 'RESTART'].includes(body.action));
            if (body.action === 'SET_TIME') check(Number.isFinite(Date.parse(body.at)), '/at');
            const preview = plan(managed, [d!.revision, d!.status.generation, res.master.status.generation, binding?.leaseId, lab.sessionIds]);
            if (preview) return preview;
            if (body.action === 'RESTART') {
              d!.status.generation = Number(d!.status.generation) + 1;
              syncDevice(d!, true);
            } else d!.status.deviceTime = body.at;
            return receipt(control(managed), false);
          }
          if (action === 'subscribe') {
            fields(body, ['type', 'leaseSeconds', 'intervalSeconds']);
            if (body.intervalSeconds !== undefined) check(Number.isInteger(body.intervalSeconds) && body.intervalSeconds > 0, '/intervalSeconds');
            requireRole(gb ? ['ALARM', 'CATALOG', 'POSITION'].includes(body.type) : body.type === 'EVENTS');
            check(Number.isInteger(body.leaseSeconds) && body.leaseSeconds > 0 && body.leaseSeconds <= 2147483647, '/leaseSeconds');
            const subscriptionId = nextId();
            subscriptions.set(subscriptionId, { subscriptionId, labId, target: managed, type: body.type,
              state: 'ACTIVE', expiresAt: new Date(Date.now() + body.leaseSeconds * 1000).toISOString() });
            (lab.subscriptionIds ??= []).push(subscriptionId);
            return receipt(control(managed, { subscriptionId }), false);
          }
          fields(body, ['media', 'transport', 'mediaEngine', 'tcpMode', 'observationMs']);
          fields(body.media, ['type', 'stream', 'profileToken'], '/media');
          supported(body.media.type === 'LIVE');
          check(['MAIN', 'SUB'].includes(body.media.stream ?? 'MAIN'), '/media/stream');
          const windowMs = body.observationMs ?? state.observationMs();
          check(Number.isInteger(windowMs) && windowMs > 0 && windowMs <= 3600000, '/observationMs');
          // Simulate a complete local observation window only under a matching, active channel fault.
          // No sender, decoder or presentation data is available in this transport.
          const deadline = Date.now() + windowMs;
          const loss = !!d && [...faults.values()].some(f => f.sceneId === sceneId && f.deviceId === managed.id &&
            f.channelId === entry!.target.id && f.expiresAt >= deadline);
          const issue = loss ? { code: 'TIMEOUT', message: '离线 Mock 模拟断流', phase: 'FIRST_PACKET',
            retryable: true, next: '恢复断流故障' } : undefined;
          const id = nextId();
          const stages = ['SIGNAL', 'SEND', 'FIRST_PACKET', 'DECODE', 'PRESENT'].map(phase =>
            loss && phase === 'FIRST_PACKET'
              ? { phase, state: 'TIMEOUT', observer: controller, windowMs, elapsedMs: windowMs, issue }
              : { phase, state: loss && ['DECODE', 'PRESENT'].includes(phase) ? 'NOT_STARTED' : 'UNCONFIRMED' }
          ) as unknown as DS2Session['stages'];
          const op = control(entry!.target, { sessionId: id, state: loss ? 'FAILED' : 'UNCONFIRMED',
            effect: loss ? 'PARTIAL' : 'UNKNOWN', issue, stages, mediaEngine: 'BUILTIN' });
          sessions.push({ runId, sceneId, labId, sessionId: id, generation: Number(d?.status.generation ?? 1),
            operationId: op.operationId, target: entry!.target, peerId: controller.id, initiatedBy: 'LOCAL_CONTROLLER',
            type: 'LIVE', protocol: lab.pair.protocol, transport: body.transport ?? (gb ? 'UDP' : 'RTSP_TCP'),
            mediaEngine: 'BUILTIN', state: loss ? 'FAILED' : 'NEGOTIATING', stream: body.media.stream ?? 'MAIN',
            bindingId: binding?.bindingId, leaseId: binding?.leaseId, upperGeneration: dynamic?.upperGeneration,
            profileToken: entry!.profileToken,
            receiverObservation: loss ? 'OBSERVED' : 'UNAVAILABLE', issue, startedAt: now(), stages });
          lab.sessionIds.push(id);
          return receipt(op, false);
        }
        case 'injectFault':
        case 'recoverFault': {
          const d = findDevice(s, deviceId);
          const lab = body.labId ? labOf(s, body.labId) : undefined;
          if (lab) allowed(resolvePair(s, lab.pair).device === d);
          if (action === 'recoverFault') {
            const fault = found(faults.get(params.faultId));
            allowed(fault.deviceId === deviceId && fault.sceneId === sceneId && fault.labId === body.labId);
            faults.delete(params.faultId);
            if (lab) lab.activeFaultIds = lab.activeFaultIds.filter(id => id !== params.faultId);
            return finish({ kind: 'FAULT', id: params.faultId, deviceId, sceneId }, { faultId: params.faultId });
          }
          supported(body.rule?.type === 'STREAM_LOSS' && body.target?.scope === 'CHANNEL' && body.rule.schedule?.trigger === 'MANUAL');
          const duration = body.rule.durationSeconds;
          check(duration === undefined || (Number.isInteger(duration) && duration > 0), '/rule/durationSeconds');
          const channelId = body.target.channelId;
          ready(d.status.channels?.some(c => c.channelId === channelId), '通道不存在');
          if (lab) allowed(lab.pair.channelId === channelId);
          const target = { kind: 'CHANNEL', id: channelId, deviceId, sceneId };
          const preview = plan(target, [d.revision, d.status.generation, lab?.sessionIds]);
          if (preview) return preview;
          const faultId = nextId();
          const expiresAt = duration === undefined ? Infinity : Date.now() + duration * 1000;
          faults.set(faultId, { deviceId, sceneId, channelId, labId: body.labId, expiresAt });
          lab?.activeFaultIds.push(faultId);
          return finish(target, { faultId, labId: body.labId });
        }
        case 'openPreview': {
          fields(body, ['viewId', 'source', 'labId']);
          check(isId(body.viewId) && body.source, '/viewId');
          const lab = body.labId ? labOf(s, body.labId) : undefined;
          if (lab) allowed(lab.viewId === body.viewId);
          const src = body.source;
          if (src.source === 'LOCAL') {
            fields(src, ['source', 'deviceId', 'channelId', 'stream']);
            const d = findDevice(s, src.deviceId);
            if (lab) allowed(resolvePair(s, lab.pair).device === d && lab.pair.channelId === src.channelId);
            ready(d.status.channels?.some(c => c.channelId === src.channelId && c.online), '通道不可预览');
          } else {
            check(['RECEIVER', 'AUDIO'].includes(src.source), '/source');
            fields(src, ['source', 'sessionId', 'direction']);
            const session = found(sessions.find(row => row.sessionId === src.sessionId));
            if (lab) allowed(session.labId === lab.labId);
          }
          const previewId = nextId();
          previews.set(previewId, { sceneId, previewId, viewId: body.viewId, labId: body.labId, source: src,
            state: 'UNAVAILABLE', expiresAt: new Date(Date.now() + 30000).toISOString() });
          if (lab) (lab.previewIds ??= []).push(previewId);
          return finish({ kind: 'PREVIEW', id: previewId, sceneId }, { previewId, labId: body.labId, state: 'UNCONFIRMED' });
        }
        case 'preview':
        case 'previewContent':
        case 'previewLease': {
          const item = found(previews.get(params.previewId));
          allowed(item.sceneId === sceneId && (action === 'previewLease' ? body.viewId : q.viewId) === item.viewId);
          if (Date.parse(item.expiresAt) <= Date.now()) item.state = 'RELEASED';
          if (action === 'preview') {
            const { sceneId: owner, ...view } = item;
            return ok(view);
          }
          if (action === 'previewContent') throw new Refusal(422, 'PRECONDITION', '离线回放无真实媒体');
          check(['RENEW', 'RELEASE'].includes(body.action), '/action');
          if (body.action === 'RELEASE') item.state = 'RELEASED';
          else {
            ready(item.state !== 'RELEASED', '租约已结束');
            item.expiresAt = new Date(Date.now() + 30000).toISOString();
          }
          return finish({ kind: 'PREVIEW', id: item.previewId, sceneId }, { previewId: item.previewId });
        }
        case 'queryResult': {
          const op = operations[params.operationId];
          if (op?.sceneId !== sceneId || op.labId !== labId) throw new Refusal(404, 'NOT_FOUND', '没有相符的查询');
          return ok(found(results.get(params.operationId)));
        }
        case 'sessions': return page(sessions.filter(row => matches(q, row, ['labId', 'peerId', 'taskId']) &&
          (!q.deviceId || row.target.deviceId === q.deviceId) && (!q.channelId || row.target.id === q.channelId) &&
          (!q.active || (q.active === 'true') === !row.endedAt)));
        case 'session': return ok(found(sessions.find(row => row.sessionId === sessionId)));
        case 'stopSession':
        case 'playbackControl': {
          const session = found(sessions.find(row => row.sessionId === sessionId));
          requireRole(session.initiatedBy === 'LOCAL_CONTROLLER');
          if (action === 'playbackControl') supported(false);
          fields(body, ['action']);
          check(body.action === 'STOP', '/action');
          session.state = 'RELEASED';
          session.endedAt ??= now();
          session.cleanup = { local: 'RELEASED', remote: 'NOT_NEEDED', restored: 'NOT_NEEDED', remaining: [] };
          return finish({ kind: 'SESSION', id: sessionId, sceneId }, { cleanup: session.cleanup, labId: session.labId });
        }
        case 'subscriptions':
        case 'subscriptionControl': {
          const rows = [...subscriptions.values()].filter(row => row.target.sceneId === sceneId);
          for (const row of rows) if (row.state === 'ACTIVE' && Date.parse(row.expiresAt) <= Date.now()) row.state = 'EXPIRED';
          if (action === 'subscriptions') return page(rows.filter(row => matches(q, row, ['labId', 'subscriptionId', 'type'])));
          const row = found(rows.find(row => row.subscriptionId === params.subscriptionId));
          ready(row.state === 'ACTIVE', '订阅已失效');
          fields(body, body.action === 'CANCEL' ? ['action'] : ['action', 'leaseSeconds']);
          if (body.action === 'CANCEL') row.state = 'CANCELLED';
          else {
            authorize(resolvePair(s, labOf(s, row.labId, false).pair), action);
            check(body.action === 'RENEW' && Number.isInteger(body.leaseSeconds) && body.leaseSeconds > 0 && body.leaseSeconds <= 2147483647, '/leaseSeconds');
            row.expiresAt = new Date(Date.now() + body.leaseSeconds * 1000).toISOString();
          }
          return finish({ kind: 'SUBSCRIPTION', id: row.subscriptionId, sceneId }, { subscriptionId: row.subscriptionId });
        }
        case 'evidence': return ok(found(events.find(e => e.evidenceId === params.evidenceId)));
        case 'timeline': {
          const limit = Number(q.limit ?? 50);
          const after = Number(q.after ?? 0);
          check(Number.isInteger(limit) && limit >= 1 && limit <= 200 && Number.isInteger(after) && after >= 0, '/after');
          const items = events.filter(e => e.seq > after &&
            matches(q, e, ['labId', 'operationId', 'sessionId', 'bindingId', 'taskId', 'correlation']) &&
            (!q.peerId || [e.actor, e.recipient].some(t => t.kind === 'PEER' && t.id === q.peerId)) &&
            (!q.deviceId || [e.actor, e.recipient].some(t => t.deviceId === q.deviceId || (t.kind === 'DEVICE' && t.id === q.deviceId))) &&
            (!q.channelId || e.recipient.channelId === q.channelId || (e.actor.kind === 'CHANNEL' && e.actor.id === q.channelId)) &&
            (q.includeHeartbeat === 'true' || e.phase !== 'HEARTBEAT') &&
            (!q.since || Date.parse(q.since) <= Date.parse(e.at)) && (!q.until || Date.parse(q.until) >= Date.parse(e.at))).slice(0, limit);
          return ok({ items, earliestSeq: events[0]?.seq ?? 0, lastSeq: events.at(-1)?.seq ?? 0,
            nextAfter: items.at(-1)?.seq ?? after, history: 'COMPLETE' });
        }
        case 'extract': {
          const lab = labOf(s, labId, false);
          const evidence = events.filter(e => e.labId === labId && (!body?.operationIds || body.operationIds.includes(e.operationId)));
          const steps = evidence.map(e => ({
            seq: e.seq, action: operations[e.operationId].action, actor: e.actor, target: e.recipient, at: e.at,
            operationId: e.operationId, parameters: [], evidenceIds: [e.evidenceId], sessionId: e.sessionId,
            owner: operations[e.operationId].action === 'noteManualStep' ? 'MANUAL' : 'SIMULATOR',
            observed: [{ phase: e.phase, state: 'UNCONFIRMED' }], suggestions: [],
          }));
          return ok({ labId, range: { start: lab.openedAt, end: lab.closedAt ?? now() }, availability: 'COMPLETE', steps, missingIds: [], evidence });
        }
      }
    } catch (e) {
      if (!(e instanceof Refusal)) throw e;
      return response(e.status, { runId, requestId: key ?? nextId(), at: now(), effect: 'NONE',
        error: { code: e.code, message: e.message, field: e.field, phase: 'VALIDATE', retryable: false, next: '请核对请求和当前配置', ...e.extra } });
    }
  }
  function registerExternalDynamic(input: {
    sceneId: string;
    upperPeerId: string;
    deviceGbId: string;
    targetId?: string;
    resolvedRole?: 'GB_DEVICE' | 'GB_LOWER';
    remoteAddress?: { ip: string; port: number };
    transport?: 'UDP' | 'TCP';
    authenticated?: boolean;
    expiresSeconds?: number;
    catalogComplete?: boolean;
    catalogChannels?: DynamicRegistrationEntry['catalogChannels'];
  }): DynamicRegistrationEntry {
    const s = scene(input.sceneId);
    const master = findPeer(s, input.upperPeerId);
    const upperGeneration = Number(master.status.generation || 1);
    const targetId = input.targetId || nextId();
    const bindingId = 'dyn-bind-' + ++seq;
    const leaseId = 'dyn-lease-' + ++seq;
    const timestamp = now();
    const entry: DynamicRegistrationEntry = {
      targetId,
      sceneId: input.sceneId,
      upperPeerId: input.upperPeerId,
      deviceGbId: input.deviceGbId,
      bindingId,
      leaseId,
      runId,
      upperGeneration,
      origin: 'DYNAMIC_EXTERNAL',
      resolvedRole: input.resolvedRole,
      authenticated: input.authenticated ?? master.active.authMode === 'DIGEST',
      state: 'REGISTERED',
      heartbeat: 'FRESH',
      remoteAddress: input.remoteAddress ?? { ip: '127.0.0.50', port: 15060 },
      transport: input.transport ?? 'UDP',
      expiresAt: new Date(Date.now() + (input.expiresSeconds ?? 3600) * 1000).toISOString(),
      lastHeartbeatAt: timestamp,
      lastAckAt: timestamp,
      alarmCount: 0,
      catalogComplete: input.catalogComplete,
      catalogChannels: input.catalogChannels ?? [],
    };
    s.dynamicRegistrations!.push(entry);
    const evIdSeq = state.nextSequence();
    state.events[input.sceneId].push({
      evidenceId: 'ev-' + evIdSeq,
      seq: evIdSeq,
      runId,
      sceneId: input.sceneId,
      at: timestamp,
      elapsedMs: 4,
      actor: peerTarget(input.sceneId, targetId),
      recipient: peerTarget(input.sceneId, input.upperPeerId),
      observation: 'RECEIVED',
      protocol: 'SIP',
      phase: 'REGISTER',
      bindingId,
      leaseId,
      upperGeneration,
      origin: 'DYNAMIC_EXTERNAL',
      fields: [{ key: 'gbId', value: input.deviceGbId }],
      message: '动态注册 REGISTER 200 OK',
    });
    refresh(s, runId);
    return entry;
  }

  function expireExternalDynamic(sceneId: string, leaseId: string) {
    const s = scene(sceneId);
    const entry = (s.dynamicRegistrations || []).find(item => item.leaseId === leaseId);
    if (!entry) return;
    entry.state = 'EXPIRED';
    entry.heartbeat = 'STALE';
    entry.expiresAt = new Date(Date.now() - 1000).toISOString();
    refresh(s, runId);
  }

  function recordExternalInboundSession(input: {
    sceneId: string;
    deviceId?: string;
    managedPeerId?: string;
    channelId: string;
    peerId: string;
    protocol: 'GB28181' | 'ONVIF';
    labId?: string;
    sender?: { packets: number; bytes: number; kbps: number; firstPacketAt?: string };
    transport?: 'UDP' | 'TCP' | 'RTSP_TCP' | 'RTSP_UDP';
  }): DS2Session {
    const sessionId = 'inb-' + ++seq;
    const target: DS2Target = input.deviceId
      ? { kind: 'CHANNEL', id: input.channelId, channelId: input.channelId, sceneId: input.sceneId, deviceId: input.deviceId }
      : { kind: 'CHANNEL', id: input.channelId, channelId: input.channelId, sceneId: input.sceneId, peerId: input.managedPeerId };
    const op = state.makeOp('play', {
      sceneId: input.sceneId,
      peerId: input.peerId,
      deviceId: input.deviceId,
      labId: input.labId,
      sessionId,
      initiatedBy: 'EXTERNAL_INBOUND',
      mediaEngine: 'BUILTIN',
      state: 'UNCONFIRMED',
      effect: 'APPLIED',
      targets: [target],
    });
    const stages = [
      { phase: 'SIGNAL', state: 'SUCCEEDED', elapsedMs: 12 },
      { phase: 'SEND', state: input.sender ? 'SUCCEEDED' : 'UNCONFIRMED', elapsedMs: 18 },
      { phase: 'FIRST_PACKET', state: 'UNCONFIRMED' },
      { phase: 'DECODE', state: 'UNCONFIRMED' },
      { phase: 'PRESENT', state: 'UNCONFIRMED' },
    ] as unknown as DS2Session['stages'];
    const session: DS2Session = {
      runId,
      sessionId,
      operationId: op.operationId,
      sceneId: input.sceneId,
      generation: 1,
      ...(input.labId ? { labId: input.labId } : {}),
      target,
      type: 'LIVE',
      peerId: input.peerId,
      state: 'ACTIVE',
      stages,
      ...(input.sender ? { sender: input.sender } : {}),
      stream: 'MAIN',
      startedAt: now(),
      protocol: input.protocol,
      transport: input.transport ?? (input.protocol === 'ONVIF' ? 'RTSP_TCP' : 'UDP'),
      receiverObservation: 'UNAVAILABLE',
      initiatedBy: 'EXTERNAL_INBOUND',
      mediaEngine: 'BUILTIN',
    };
    state.sessions[input.sceneId].push(session);
    const evIdSeq = state.nextSequence();
    state.events[input.sceneId].push({
      evidenceId: 'ev-' + evIdSeq,
      seq: evIdSeq,
      runId,
      sceneId: input.sceneId,
      at: now(),
      elapsedMs: 12,
      actor: peerTarget(input.sceneId, input.peerId),
      recipient: target,
      observation: 'RECEIVED',
      protocol: input.protocol === 'ONVIF' ? 'RTSP' : 'SIP',
      phase: 'SIGNAL',
      operationId: op.operationId,
      sessionId,
      ...(input.labId ? { labId: input.labId } : {}),
      initiatedBy: 'EXTERNAL_INBOUND',
      fields: [],
      message: input.protocol === 'ONVIF' ? '外部入站 RTSP PLAY' : '外部入站 INVITE / ACK',
    });
    return session;
  }

  return {
    handle,
    initScene,
    syncDevice,
    checkDeviceListener,
    registerExternalDynamic,
    expireExternalDynamic,
    recordExternalInboundSession,
  };
}
