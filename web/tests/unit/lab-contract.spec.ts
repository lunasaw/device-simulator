import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it } from 'vitest';
import { DS2Client } from '@/api/client';
import { ds2Client } from '@/api/ds2';
import { createOfflineMockTransport } from '@/api/mock-transport';
import type { DS2Device, DS2Peer, DS2Session } from '@/api/types';
import { useLabStore } from '@/stores/lab';
import {
  STOP_BODY,
  alarmBody,
  bindingIdFor,
  buildLabPair,
  compareSessionIds,
  deviceIdOf,
  evidenceToTimelineItem,
  groupTimelineItems,
  historyScopeBody,
  isSessionLive,
  manualStepBody,
  peerIdOf,
  playBody,
  queryBody,
  queryResultFeedback,
  quickPairBody,
  receiverEvidenceOf,
  recordingWindowOf,
  registrationBody,
  registrationFeedback,
  streamLossFaultBody,
} from '@/views/lab/labContract';

// ------------------------------------------------------------------ minimal OpenAPI 3.0 schema validator
type Schema = Record<string, any>;
const oas = JSON.parse(readFileSync(resolve(__dirname, '../../../docs/contracts/product-v1/openapi.json'), 'utf-8'));
const ops: Record<string, any> = {};
for (const methods of Object.values(oas.paths as Record<string, Record<string, any>>)) {
  for (const m of ['get', 'post', 'put', 'patch', 'delete']) if (methods[m]?.operationId) ops[methods[m].operationId] = methods[m];
}

function deref(s: Schema): Schema {
  let cur = s;
  while (cur && cur.$ref) cur = oas.components.schemas[String(cur.$ref).split('/').pop()!];
  return cur;
}

function errorsOf(schema: Schema, value: unknown, path = ''): string[] {
  const s = deref(schema);
  if (!s) return [];
  if (s.allOf) return s.allOf.flatMap((x: Schema) => errorsOf(x, value, path));
  if (s.oneOf) {
    const ok = s.oneOf.filter((x: Schema) => errorsOf(x, value, path).length === 0).length;
    return ok === 1 ? [] : [`${path || '/'}: matches ${ok} oneOf branches`];
  }
  if (s.anyOf) return s.anyOf.some((x: Schema) => errorsOf(x, value, path).length === 0) ? [] : [`${path}: no anyOf branch`];
  const out: string[] = [];
  if (s.enum && !s.enum.includes(value)) out.push(`${path}: ${JSON.stringify(value)} not in enum`);
  const t = s.type;
  if (t === 'object' || s.properties) {
    if (typeof value !== 'object' || value === null || Array.isArray(value)) return [`${path}: not an object`];
    const obj = value as Record<string, unknown>;
    for (const r of s.required || []) if (!(r in obj)) out.push(`${path}/${r}: required`);
    for (const [k, v] of Object.entries(obj)) {
      if (s.properties?.[k]) out.push(...errorsOf(s.properties[k], v, `${path}/${k}`));
      else if (s.additionalProperties === false) out.push(`${path}/${k}: additional property`);
      else if (typeof s.additionalProperties === 'object') out.push(...errorsOf(s.additionalProperties, v, `${path}/${k}`));
    }
  } else if (t === 'array') {
    if (!Array.isArray(value)) return [`${path}: not an array`];
    if (s.minItems !== undefined && value.length < s.minItems) out.push(`${path}: minItems`);
    value.forEach((v, i) => out.push(...errorsOf(s.items || {}, v, `${path}/${i}`)));
  } else if (t === 'string') {
    if (typeof value !== 'string') return [`${path}: not a string`];
    if (s.pattern && !new RegExp(s.pattern).test(value)) out.push(`${path}: pattern ${s.pattern}`);
    if (s.minLength !== undefined && value.length < s.minLength) out.push(`${path}: minLength`);
    if (s.maxLength !== undefined && value.length > s.maxLength) out.push(`${path}: maxLength`);
  } else if (t === 'integer') {
    if (!Number.isInteger(value)) return [`${path}: not an integer`];
    if (s.minimum !== undefined && (value as number) < s.minimum) out.push(`${path}: minimum`);
    if (s.maximum !== undefined && (value as number) > s.maximum) out.push(`${path}: maximum`);
  } else if (t === 'number') {
    if (typeof value !== 'number') return [`${path}: not a number`];
  } else if (t === 'boolean' && typeof value !== 'boolean') {
    out.push(`${path}: not a boolean`);
  }
  return out;
}

function bodyErrors(operationId: string, body: unknown): string[] {
  const schema = ops[operationId]?.requestBody?.content?.['application/json']?.schema;
  if (!schema) return [`${operationId}: no request body schema`];
  return errorsOf(schema, body);
}

// ------------------------------------------------------------------ contract fixtures (shape of real backend output)
const device = {
  saved: { name: '演示国标球机', kind: 'IPC' },
  active: {},
  revision: 1,
  activeRevision: 1,
  applyState: 'ACTIVE',
  status: {
    deviceId: 'D1',
    sceneId: 'S2',
    power: 'ON',
    bindings: [{ bindingId: 'B1', peerId: 'P1' }],
    channels: [{ channelId: 'C1', online: true, capabilities: ['PTZ', 'AUDIO'], ptz: { pose: { panDeg: 10, tiltDeg: 5, zoom: 2 } } }],
    storage: { windows: [{ start: '2026-12-23T08:00:00Z', end: '2026-12-23T12:00:00Z' }] },
  },
} as unknown as DS2Device;
const peer = {
  saved: { name: '演示国标上级', source: 'LOCAL', role: 'GB_UPPER' },
  active: {},
  status: { peerId: 'P1', sceneId: 'S2', role: 'GB_UPPER' },
  revision: 1,
  activeRevision: 1,
  applyState: 'ACTIVE',
} as unknown as DS2Peer;

describe('Protocol Lab request bodies conform to the frozen DS2 OpenAPI', () => {
  it('reads ids from contract status fields and never binds across mismatched peers', () => {
    expect(deviceIdOf(device)).toBe('D1');
    expect(peerIdOf(peer)).toBe('P1');
    expect(bindingIdFor(device, 'P1')).toBe('B1');
    expect(bindingIdFor(device, 'P-OTHER')).toBe('');
    expect(bindingIdFor(device)).toBe('B1');
    expect(recordingWindowOf(device)).toEqual({ start: '2026-12-23T08:00:00Z', end: '2026-12-23T08:10:00Z' });
  });

  it('openLab / quickPair / closeLab', () => {
    const gbPair = buildLabPair('S2', 'GB28181', 'D1', 'P1', 'C1');
    expect(gbPair.initiator.kind).toBe('DEVICE');
    expect(bodyErrors('openLab', { viewId: 'view-abc', pair: gbPair })).toEqual([]);
    const onvifPair = buildLabPair('S3', 'ONVIF', 'D1', 'P2');
    expect(onvifPair.initiator.kind).toBe('PEER');
    expect(bodyErrors('openLab', { viewId: 'view-abc', pair: onvifPair })).toEqual([]);
    expect(bodyErrors('quickPair', quickPairBody('S2', 'view-abc', 'GB28181', 'D1', 'C1'))).toEqual([]);
    expect(bodyErrors('quickPair', quickPairBody('S3', 'view-abc', 'ONVIF', 'D1'))).toEqual([]);
    expect(quickPairBody('S3', 'v', 'ONVIF', 'D1').role).toBe('ONVIF_CLIENT');
    expect(bodyErrors('closeLab', { viewId: 'view-abc' })).toEqual([]);
    // Regression guard: display names in targets are rejected by the contract.
    expect(bodyErrors('openLab', { viewId: 'v', pair: { ...gbPair, initiator: { ...gbPair.initiator, name: 'x' } } })).not.toEqual([]);
  });

  it('query / play / stop / capture / manual step / history', () => {
    for (const t of ['CATALOG', 'DEVICE_INFO', 'PROFILES', 'STREAM_URI', 'POSITION', 'PRESETS', 'PTZ_STATUS', 'EVENTS']) {
      expect(bodyErrors('query', queryBody(t)), t).toEqual([]);
    }
    expect(bodyErrors('query', queryBody('RECORDINGS', recordingWindowOf(device)))).toEqual([]);
    expect(() => queryBody('RECORDINGS', null)).toThrow();
    expect(bodyErrors('play', playBody({}))).toEqual([]);
    expect(bodyErrors('play', playBody({ stream: 'SUB', observationMs: 2000 }))).toEqual([]);
    expect(bodyErrors('play', playBody({ type: 'REPLAY', window: recordingWindowOf(device) }))).toEqual([]);
    expect(bodyErrors('play', playBody({ type: 'DOWNLOAD', window: recordingWindowOf(device) }))).toEqual([]);
    expect(bodyErrors('play', playBody({ type: 'TALK' }))).toEqual([]);
    expect(bodyErrors('play', playBody({ type: 'BROADCAST' }))).toEqual([]);
    expect(bodyErrors('stopSession', STOP_BODY)).toEqual([]);
    expect(bodyErrors('stopCapture', STOP_BODY)).toEqual([]);
    expect(bodyErrors('startCapture', { viewId: 'view-abc' })).toEqual([]);
    expect(bodyErrors('noteManualStep', manualStepBody('view-abc', '  平台核对  '))).toEqual([]);
    expect(manualStepBody('v', '  a ').note).toBe('a');
    expect(bodyErrors('extract', historyScopeBody([]))).toEqual([]);
    expect(bodyErrors('extract', historyScopeBody(['op-1', 'op-1', '']))).toEqual([]);
    expect(historyScopeBody(['op-1', 'op-1'])).toEqual({ scope: 'SELECTION', operationIds: ['op-1'] });
    expect(bodyErrors('exportHistory', historyScopeBody(['op-2']))).toEqual([]);
  });

  it('device-side actions: registration / alarm / fault / ptz', () => {
    for (const a of ['REGISTER', 'UNREGISTER', 'PAUSE_HEARTBEAT', 'RESUME_HEARTBEAT'] as const) {
      expect(bodyErrors('registration', registrationBody(a, 'L1')), a).toEqual([]);
    }
    for (const t of ['MOTION', 'TAMPER', 'VIDEO_LOSS'] as const) expect(bodyErrors('alarm', alarmBody(t, 'L1'))).toEqual([]);
    expect(bodyErrors('injectFault', streamLossFaultBody('C1', 'L1', 30))).toEqual([]);
    expect(bodyErrors('recoverFault', { action: 'RECOVER' })).toEqual([]);
    expect(bodyErrors('remotePtz', { action: 'MOVE', pan: 0.5, tilt: 0, zoom: 0, timeoutMs: 800 })).toEqual([]);
    expect(bodyErrors('ptz', { command: { action: 'STOP' } })).toEqual([]);
    expect(bodyErrors('openPreview', { viewId: 'v', labId: 'L1', source: { source: 'LOCAL', deviceId: 'D1', channelId: 'C1', stream: 'MAIN' } })).toEqual([]);
    expect(bodyErrors('openPreview', { viewId: 'v', source: { source: 'RECEIVER', sessionId: 'M1' } })).toEqual([]);
    expect(bodyErrors('previewLease', { viewId: 'v', action: 'RELEASE' })).toEqual([]);
    expect(bodyErrors('subscribe', { type: 'EVENTS', leaseSeconds: 120 })).toEqual([]);
    expect(bodyErrors('subscriptionControl', { action: 'RENEW', leaseSeconds: 120 })).toEqual([]);
    expect(bodyErrors('subscriptionControl', { action: 'CANCEL' })).toEqual([]);
  });
});

describe('Protocol Lab reads contract sessions and evidence honestly', () => {
  const timeoutSession = {
    sessionId: 'M3',
    labId: 'L1',
    state: 'FAILED',
    receiverObservation: 'OBSERVED',
    stages: [
      { phase: 'SIGNAL', state: 'SUCCEEDED', elapsedMs: 10 },
      { phase: 'FIRST_PACKET', state: 'TIMEOUT', windowMs: 1500 },
      { phase: 'DECODE', state: 'NOT_STARTED' },
    ],
    issue: { code: 'TIMEOUT', message: '观察窗口内未收到首包 RTP (packets=0)' },
  } as unknown as DS2Session;

  it('maps stages by phase and keeps timeout evidence after the session fails', () => {
    expect(receiverEvidenceOf(timeoutSession)).toBe('TIMEOUT');
    expect(isSessionLive(timeoutSession)).toBe(false);
    expect(isSessionLive({ ...timeoutSession, state: 'ACTIVE' } as DS2Session)).toBe(true);
    expect(isSessionLive({ ...timeoutSession, state: 'RELEASED' } as DS2Session)).toBe(false);
    expect(receiverEvidenceOf({ ...timeoutSession, receiverObservation: 'UNAVAILABLE' } as DS2Session)).toBe('UNCONFIRMED');
  });

  it('turns DS2Evidence into timeline items with names, status and stage pills', () => {
    const item = evidenceToTimelineItem(
      {
        evidenceId: 'E4',
        seq: 4,
        message: 'Play LIVE',
        observation: 'SENT',
        protocol: 'SIP',
        phase: 'SIGNAL',
        elapsedMs: 1,
        operationId: 'op-11',
        sessionId: 'M3',
        actor: { kind: 'PEER', id: 'P1', sceneId: 'S2' },
        recipient: { kind: 'DEVICE', id: 'D1', sceneId: 'S2' },
      },
      (t) => (t?.kind === 'PEER' ? '演示国标上级' : '演示国标球机'),
      { M3: timeoutSession },
    );
    expect(item.action).toBe('Play LIVE');
    expect(item.status).toBe('TIMEOUT');
    expect(item.from).toBe('演示国标上级');
    expect(item.to).toBe('演示国标球机');
    expect(item.isHeartbeat).toBe(false);
    expect((item.stages as Array<{ name: string }>).map((s) => s.name)).toEqual(['SIGNAL', 'FIRST_PACKET', 'DECODE']);
    expect(evidenceToTimelineItem({ phase: 'HEARTBEAT', observation: 'RECEIVED' }, () => '', {}).isHeartbeat).toBe(true);
  });

  it('never reports empty catalog or failed query as verified success and gates PRESENT on live player evidence', () => {
    expect(
      queryResultFeedback('CATALOG', 'SUCCEEDED', { type: 'CATALOG', total: 0, complete: true, entries: [] }),
    ).toMatchObject({ level: 'warning', unverifiedEmptyCatalog: true });
    expect(
      queryResultFeedback('CATALOG', 'FAILED', {
        type: 'CATALOG',
        total: 0,
        complete: false,
        entries: [],
        issue: { code: 'UNREACHABLE', message: '未注册' },
      }),
    ).toMatchObject({ level: 'error', unverifiedEmptyCatalog: false });
    expect(
      queryResultFeedback('CATALOG', 'SUCCEEDED', { type: 'CATALOG', total: 1, complete: true, entries: [{ name: 'C1' }] }),
    ).toMatchObject({ level: 'success', unverifiedEmptyCatalog: false });

    const emptyCatEv = evidenceToTimelineItem(
      { evidenceId: 'E5', seq: 5, message: 'Query CATALOG (0 items)', observation: 'RECEIVED', protocol: 'SIP', phase: 'BUSINESS' },
      () => 'demo',
      {},
    );
    expect(emptyCatEv.status).toBe('UNCONFIRMED');
    expect(emptyCatEv.summary).toContain('0 条');

    const failCatEv = evidenceToTimelineItem(
      { evidenceId: 'E6', seq: 6, message: 'Query CATALOG failed', observation: 'SENT', protocol: 'SIP', phase: 'BUSINESS' },
      () => 'demo',
      {},
    );
    expect(failCatEv.status).toBe('FAILED');

    const liveSession = {
      sessionId: 'M9',
      labId: 'L1',
      state: 'ACTIVE',
      receiverObservation: 'OBSERVED',
      stages: [
        { phase: 'SIGNAL', state: 'SUCCEEDED' },
        { phase: 'DECODE', state: 'SUCCEEDED' },
        { phase: 'PRESENT', state: 'UNCONFIRMED' },
      ],
    } as unknown as DS2Session;
    const baseEv = { evidenceId: 'E9', seq: 9, message: 'Play LIVE', observation: 'SENT', protocol: 'SIP', phase: 'SIGNAL', sessionId: 'M9' };
    const withoutPlayer = evidenceToTimelineItem(baseEv, () => '', { M9: liveSession });
    expect((withoutPlayer.stages as Array<{ state: string }>)[2].state).toBe('UNCONFIRMED');

    const withPlayer = evidenceToTimelineItem(baseEv, () => '', { M9: liveSession }, {
      M9: { state: 'PRESENTED', width: 160, height: 96 },
    });
    expect((withPlayer.stages as Array<{ state: string; detail?: string }>)[2]).toMatchObject({
      state: 'PRESENTED',
      detail: '160×96',
    });

    const releasedSession = { ...liveSession, state: 'RELEASED' } as DS2Session;
    const afterRelease = evidenceToTimelineItem(baseEv, () => '', { M9: releasedSession }, {
      M9: { state: 'PRESENTED', width: 160, height: 96, historical: true },
    });
    expect((afterRelease.stages as Array<{ state: string; detail?: string }>)[2]).toMatchObject({
      state: 'PRESENTED_HISTORY',
      detail: '160×96',
    });

    const withoutHistoricalPresent = evidenceToTimelineItem(baseEv, () => '', { M9: releasedSession }, {});
    expect((withoutHistoricalPresent.stages as Array<{ state: string }>)[2].state).toBe('UNCONFIRMED');
  });

  it('validates registration feedback, session numeric sort, multi-row grouping, and honest presets/recordings feedback', () => {
    expect(compareSessionIds('M9', 'M10')).toBeLessThan(0);
    expect(compareSessionIds('M2', 'M10')).toBeLessThan(0);

    expect(
      registrationFeedback('REGISTER', 'SUCCEEDED', { state: 'REGISTERED', heartbeat: 'FRESH', lastAckAt: '2026-12-26T00:00:00Z' }),
    ).toMatchObject({ level: 'success' });
    expect(
      registrationFeedback('REGISTER', 'SUCCEEDED', { state: 'RECONNECTING', heartbeat: 'NONE' }),
    ).toMatchObject({ level: 'warning' });
    expect(
      registrationFeedback('REGISTER', 'FAILED', { state: 'REJECTED' }, 'SIP 403'),
    ).toMatchObject({ level: 'error' });

    expect(
      queryResultFeedback('PRESETS', 'SUCCEEDED', { type: 'PRESETS', total: 0, complete: true, entries: [] }),
    ).toMatchObject({ level: 'warning' });
    expect(
      queryResultFeedback('RECORDINGS', 'SUCCEEDED', {
        type: 'RECORDINGS',
        total: 1,
        complete: true,
        entries: [{ name: 'SEG-1', segment: { simulated: true } }],
      }),
    ).toMatchObject({ level: 'warning' });

    const rows = [
      evidenceToTimelineItem(
        {
          evidenceId: 'E10', seq: 10, operationId: 'op-play', sessionId: 'M5',
          message: 'INVITE (Play MAIN SDP)', observation: 'SENT', protocol: 'SIP', phase: 'SIGNAL', elapsedMs: 1,
          raw: 'INVITE sip:...', actor: { kind: 'PEER', id: 'P1' }, recipient: { kind: 'DEVICE', id: 'D1' },
        },
        (t) => (t?.kind === 'PEER' ? '上级' : '球机'),
        {},
      ),
      evidenceToTimelineItem(
        {
          evidenceId: 'E11', seq: 11, operationId: 'op-play', sessionId: 'M5',
          message: '200 OK (SDP)', observation: 'CONFIRMED', protocol: 'SIP', phase: 'SIGNAL', elapsedMs: 4,
          raw: 'SIP/2.0 200 OK...', actor: { kind: 'DEVICE', id: 'D1' }, recipient: { kind: 'PEER', id: 'P1' },
        },
        (t) => (t?.kind === 'PEER' ? '上级' : '球机'),
        {},
      ),
      evidenceToTimelineItem(
        {
          evidenceId: 'E12', seq: 12, operationId: 'op-play', sessionId: 'M5',
          message: 'RTP PS (12 pkts / 1 frames)', observation: 'CONFIRMED', protocol: 'RTP', phase: 'SEND', elapsedMs: 55,
          actor: { kind: 'DEVICE', id: 'D1' }, recipient: { kind: 'PEER', id: 'P1' },
        },
        (t) => (t?.kind === 'PEER' ? '上级' : '球机'),
        {},
      ),
    ];
    const grouped = groupTimelineItems(rows);
    expect(grouped).toHaveLength(1);
    expect(grouped[0].steps).toHaveLength(3);
    expect(grouped[0].durationMs).toBe(55);
    expect(grouped[0].evidenceIds).toEqual(['E10', 'E11', 'E12']);
    expect(String(grouped[0].action)).toContain('3 条交互');

    const localAlarm = evidenceToTimelineItem(
      {
        evidenceId: 'E20', seq: 20, operationId: 'op-al', message: 'Alarm MOTION (local only, no registered peer)',
        observation: 'LOCAL', protocol: 'CONTROL', phase: 'TRIGGER',
      },
      () => 'ONVIF球机',
      {},
    );
    expect(localAlarm.status).toBe('LOCAL');
    expect(localAlarm.summary).toContain('仅设备本地记录');

    const ptzSrc = readFileSync(resolve(__dirname, '../../src/components/PtzControlPanel.vue'), 'utf-8');
    const movePayloads = Array.from(ptzSrc.matchAll(/sendPtz\(\{[^}]*action:\s*'MOVE'[^}]*\}/g)).map((m) => m[0]);
    expect(movePayloads).toHaveLength(6);
    for (const p of movePayloads) {
      expect(p).toContain('pan:');
      expect(p).toContain('tilt:');
      expect(p).toContain('zoom:');
      expect(p).toContain('timeoutMs:');
    }
  });
});

describe('Lab store against the offline mock', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
  });

  it('opens via quickPair with the contract body, lists only own-view labs, and closes', async () => {
    const mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
    try {
      const store = useLabStore();
      const op = await ds2Client.executeAndWait('quickPair', {
        pathParams: { sceneId: 'scene-default' },
        body: quickPairBody('scene-default', 'view-a', 'GB28181', 'dev-ipc-001', 'ch-01'),
      });
      await store.focusLab('scene-default', op.labId, 'view-a');
      expect(store.tabs).toHaveLength(1);
      expect(store.activeLabId).toBe(op.labId);

      await store.loadSceneLabs('scene-default', { viewId: 'view-a' });
      const sent = mock.requestLog.find((r) => r.operationId === 'labs');
      expect(sent?.url).toContain('viewId=view-a');

      await store.closeTab('scene-default', op.labId as string, 'view-a');
      expect(store.tabs).toHaveLength(0);
      const closeReq = mock.requestLog.find((r) => r.operationId === 'closeLab');
      expect(bodyErrors('closeLab', closeReq?.body)).toEqual([]);
    } finally {
      ds2Client.setTransport(null);
    }
  });

  it('resets timeline cursor when switching to an empty scene so seq=1 is never skipped', async () => {
    const requestedUrls: string[] = [];
    ds2Client.setTransport(async (req) => {
      requestedUrls.push(req.url);
      if (req.operation.operationId === 'labs') {
        return { status: 200, headers: {}, json: { items: [] } };
      }
      if (req.operation.operationId === 'sessions') {
        return { status: 200, headers: {}, json: { items: [] } };
      }
      if (req.operation.operationId === 'timeline') {
        if (req.url.includes('/S2/')) {
          return { status: 200, headers: {}, json: { items: [{ evidenceId: 'E1', seq: 1 }], earliestSeq: 1, lastSeq: 1, nextAfter: 1 } };
        }
        return { status: 200, headers: {}, json: { items: [], earliestSeq: 0, lastSeq: 0, nextAfter: 0 } };
      }
      return { status: 200, headers: {}, json: {} };
    });
    try {
      const store = useLabStore();
      await store.loadSceneLabs('S2', { viewId: 'v1' });
      expect(store.timelineMeta.nextAfter).toBe(1);

      await store.loadSceneLabs('S3', { viewId: 'v1' });
      expect(store.timelineMeta.nextAfter).toBe(0);
      expect(store.events).toHaveLength(0);

      await store.refresh();
      const s3TimelineUrls = requestedUrls.filter((u) => u.includes('/S3/events'));
      expect(s3TimelineUrls.every((u) => !u.includes('after=1'))).toBe(true);
    } finally {
      ds2Client.setTransport(null);
    }
  });

  it('client stays isolated from other tests', () => {
    expect(new DS2Client().getState().token).toBe('');
  });
});
