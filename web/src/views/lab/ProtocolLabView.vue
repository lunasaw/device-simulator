<script setup lang="ts">
import {
  Circle,
  FlaskConical,
  Play,
  Plus,
  RotateCcw,
  Search,
  Square,
  X,
  Zap,
} from 'lucide-vue-next';
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { message } from 'ant-design-vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import { DS2ApiError } from '@/api/client';
import type { DS2Capture, DS2Device, DS2Extract, DS2ListResponse, DS2Operation, DS2Peer, DS2Session } from '@/api/types';
import PreviewPlayer from '@/components/PreviewPlayer.vue';
import PtzControlPanel from '@/components/PtzControlPanel.vue';
import TimelinePanel from '@/components/TimelinePanel.vue';
import { useInstanceStore } from '@/stores/instance';
import { type LabSpecialty, type LabTabState, useLabStore } from '@/stores/lab';
import { useSceneStore } from '@/stores/scene';
import { useWorkspaceStore } from '@/stores/workspace';
import {
  GB_QUERY_TYPES,
  MANUAL_INTENTS,
  MANUAL_INTENT_LABELS,
  ONVIF_QUERY_TYPES,
  QUERY_LABELS,
  STOP_BODY,
  alarmBody,
  bindingFor,
  bindingIdFor,
  buildLabPair,
  channelOf,
  channelSupportsPtz,
  channelsOf,
  compareSessionIds,
  defaultQueryType,
  deviceIdOf,
  deviceNameOf,
  evidenceToTimelineItem,
  firstChannelId,
  groupTimelineItems,
  historyScopeBody,
  isDeviceOn,
  isExternalPeer,
  isSessionLive,
  manualStepBody,
  pairSide,
  peerIdOf,
  peerNameOf,
  peerRoleForProtocol,
  peerRoleOf,
  playBody,
  protocolForPeer,
  ptzPoseOf,
  queryBody,
  queryResultFeedback,
  quickPairBody,
  receiverEvidenceOf,
  recordingWindowOf,
  registrationBody,
  registrationFeedback,
  streamLossFaultBody,
  type ClientPresentEvidence,
  type LabProtocol,
  type PlayMediaKind,
  type QueryResultSummary,
} from './labContract';

const route = useRoute();
const instanceStore = useInstanceStore();
const sceneStore = useSceneStore();
const workspaceStore = useWorkspaceStore();
const labStore = useLabStore();

const sceneId = computed(() => sceneStore.currentSceneId);
/** The unified console (18090) does not mount /sim/v2; the lab only works on a device instance console. */
const v2Unavailable = computed(() => instanceStore.entryMode === 'console' && !instanceStore.offlineMock);

const peers = ref<DS2Peer[]>([]);
const busy = ref<string | null>(null);
const pairModalOpen = ref(false);
const pairForm = reactive({
  protocol: 'GB28181' as LabProtocol,
  deviceId: '',
  channelId: '',
  peerId: undefined as string | undefined,
});

// 1:1 Pointer-dragged split pane ratio (Apple Design direct manipulation)
const splitPercent = ref(50);
const isDraggingSplit = ref(false);
const splitContainerRef = ref<HTMLElement | null>(null);
const mobileSide = ref<'LEFT' | 'RIGHT'>('LEFT');

const extractOpen = ref(false);
const extractData = ref<DS2Extract | null>(null);
const queryOpen = ref(false);
const queryResult = ref<QueryResultSummary | null>(null);
const clientPresentBySession = ref<Record<string, ClientPresentEvidence>>({});
const activeSubByLab = ref<Record<string, { subscriptionId: string; expiresAt?: string; pulledCount?: number }>>({});
const receiverPlayerRef = ref<{ abortActive: () => Promise<void> } | null>(null);
const manualStepNote = ref('');
const manualStepIntent = ref<string>('VERIFY_RESULT');

const SPECIALTIES: Array<{ key: LabSpecialty; label: string }> = [
  { key: 'REGISTER', label: '注册保活' },
  { key: 'CATALOG', label: '目录查询' },
  { key: 'LIVE', label: '实时点播' },
  { key: 'PTZ', label: '云台控制' },
  { key: 'PLAYBACK', label: '录像回放' },
  { key: 'ALARM', label: '报警事件' },
  { key: 'POSITION', label: '移动位置' },
  { key: 'AUDIO', label: '语音对讲' },
  { key: 'FAULT', label: '故障验证' },
];

// ---------------------------------------------------------------- derived state

const devicesById = computed<Record<string, DS2Device>>(() => {
  const out: Record<string, DS2Device> = {};
  for (const d of workspaceStore.devices) out[deviceIdOf(d)] = d;
  return out;
});
const peersById = computed<Record<string, DS2Peer>>(() => {
  const out: Record<string, DS2Peer> = {};
  for (const p of peers.value) out[peerIdOf(p)] = p;
  return out;
});

function nameOfTarget(target: Record<string, unknown> | undefined): string {
  if (!target) return '';
  const id = String(target.id || '');
  if (target.kind === 'DEVICE') return deviceNameOf(devicesById.value[id]) || id;
  if (target.kind === 'PEER') return peerNameOf(peersById.value[id]) || id;
  return id;
}

const activeTab = computed(() => labStore.activeTab);
const activeLabId = computed(() => activeTab.value?.lab.labId || '');
const activeDeviceId = computed(() => pairSide(activeTab.value?.lab, 'DEVICE'));
const activePeerId = computed(() => pairSide(activeTab.value?.lab, 'PEER'));
const activeDevice = computed<DS2Device | null>(() => devicesById.value[activeDeviceId.value] || null);
const activePeer = computed<DS2Peer | null>(() => peersById.value[activePeerId.value] || null);
const activeProtocol = computed<LabProtocol>(() => (activeTab.value?.lab.pair.protocol === 'ONVIF' ? 'ONVIF' : 'GB28181'));
const activeChannelId = computed(() => activeTab.value?.lab.pair.channelId || firstChannelId(activeDevice.value));
const activeChannel = computed(() => channelOf(activeDevice.value, activeChannelId.value));
const peerIsExternal = computed(() => isExternalPeer(activePeer.value));
const deviceName = computed(() => deviceNameOf(activeDevice.value) || activeDeviceId.value || '模拟设备');
const peerName = computed(() => peerNameOf(activePeer.value) || activePeerId.value || '测试端');
const recordingWindow = computed(() => recordingWindowOf(activeDevice.value));
const supportsPtz = computed(() => channelSupportsPtz(activeDevice.value, activeChannelId.value));
const supportsAudio = computed(() => {
  const caps = activeChannel.value?.capabilities;
  return Array.isArray(caps) && caps.includes('AUDIO');
});
const queryTypes = computed<readonly string[]>(() => (activeProtocol.value === 'ONVIF' ? ONVIF_QUERY_TYPES : GB_QUERY_TYPES));

function tabLabel(tab: LabTabState): string {
  const dev = nameOfTarget(tab.lab.pair.initiator?.kind === 'DEVICE' ? tab.lab.pair.initiator : tab.lab.pair.responder);
  const peer = nameOfTarget(tab.lab.pair.initiator?.kind === 'PEER' ? tab.lab.pair.initiator : tab.lab.pair.responder);
  return `${tab.lab.pair.protocol} · ${dev || '设备'} ↔ ${peer || '测试端'}${tab.lab.pair.channelId ? ` · ${tab.lab.pair.channelId}` : ''}`;
}

const labSessions = computed<DS2Session[]>(() =>
  labStore.sessions
    .filter((s) => s.labId === activeLabId.value)
    .slice()
    .sort((a, b) => compareSessionIds(a.sessionId, b.sessionId)),
);
/** All live media sessions of this tab so repeated plays/broadcasts are never orphaned. */
const activeSessions = computed<DS2Session[]>(() => labSessions.value.filter((s) => isSessionLive(s)));
/** Live media session of this tab (primary stop target). */
const activeSession = computed<DS2Session | null>(() => activeSessions.value[activeSessions.value.length - 1] || null);
/** Latest session (live or failed) keeps honest receiver evidence such as a first-packet timeout visible. */
const latestSession = computed<DS2Session | null>(() => labSessions.value[labSessions.value.length - 1] || null);
const latestIsAudio = computed(() => latestSession.value?.type === 'TALK' || latestSession.value?.type === 'BROADCAST');
const receiverEvidenceState = computed(() => {
  const s = latestSession.value;
  if (!s || s.state === 'RELEASED' || s.state === 'STOPPED') return 'IDLE' as const;
  return receiverEvidenceOf(s);
});

const sessionsById = computed<Record<string, DS2Session>>(() => {
  const out: Record<string, DS2Session> = {};
  for (const s of labStore.sessions) out[s.sessionId] = s;
  return out;
});
const timelineItems = computed(() =>
  groupTimelineItems(
    labStore.events.map((ev) => evidenceToTimelineItem(ev, nameOfTarget, sessionsById.value, clientPresentBySession.value)),
  ),
);

function handleReceiverPresent(payload: ClientPresentEvidence & { mode: 'LOCAL' | 'RECEIVER' | 'AUDIO'; sessionId?: string }) {
  if ((payload.mode !== 'RECEIVER' && payload.mode !== 'AUDIO') || !payload.sessionId) return;
  if (payload.state === 'IDLE') {
    const prev = clientPresentBySession.value[payload.sessionId];
    if (prev?.state === 'PRESENTED') {
      clientPresentBySession.value = {
        ...clientPresentBySession.value,
        [payload.sessionId]: { ...prev, historical: true },
      };
    }
    return;
  }
  clientPresentBySession.value = {
    ...clientPresentBySession.value,
    [payload.sessionId]: {
      state: payload.state,
      width: payload.width,
      height: payload.height,
      error: payload.error,
      historical: false,
    },
  };
}

const modalDevice = computed(() => workspaceStore.devices.find((d) => deviceIdOf(d) === pairForm.deviceId) || null);
const modalPeers = computed(() => peers.value.filter((p) => peerRoleOf(p) === peerRoleForProtocol(pairForm.protocol)));

// ---------------------------------------------------------------- helpers

function errorText(e: unknown): string {
  if (e instanceof DS2ApiError) {
    const field = e.issues?.[0]?.field || (e.payload?.error as Record<string, unknown> | undefined)?.field;
    return field ? `${e.message}（${String(field)}）` : e.message;
  }
  return e instanceof Error ? e.message : String(e);
}

async function run<T>(key: string, fn: () => Promise<T>): Promise<T | undefined> {
  if (busy.value) return undefined;
  busy.value = key;
  try {
    return await fn();
  } catch (e) {
    message.error(errorText(e));
    return undefined;
  } finally {
    busy.value = null;
  }
}

function requireSucceeded(op: DS2Operation, label: string): DS2Operation {
  if (op.state && op.state !== 'SUCCEEDED') {
    throw new Error(op.issue?.message || `${label}未完成（${op.state}）`);
  }
  return op;
}

function refreshOptions() {
  return { viewId: instanceStore.viewId, includeHeartbeat: activeTab.value ? !activeTab.value.hideHeartbeat : false };
}

async function reloadLabs() {
  if (sceneId.value) await labStore.loadSceneLabs(sceneId.value, refreshOptions());
}

async function loadPeers() {
  if (!sceneId.value) return;
  const pRes = await ds2Api
    .peers<DS2ListResponse<DS2Peer>>({ pathParams: { sceneId: sceneId.value } })
    .catch(() => ({ items: [] as DS2Peer[] }));
  peers.value = pRes.items || [];
}

// ---------------------------------------------------------------- bootstrap

async function initLabData() {
  if (!sceneId.value || v2Unavailable.value) return;
  await workspaceStore.refresh(sceneId.value);
  await loadPeers();
  await reloadLabs();

  const qLabId = String(route.query.labId || '');
  if (qLabId && labStore.tabs.some((t) => t.lab.labId === qLabId)) {
    await labStore.selectTab(qLabId);
    return;
  }

  const qDeviceId = String(route.query.deviceId || '');
  const qPeerId = String(route.query.peerId || '');
  const qProtocol = String(route.query.protocol || '');
  const qChannelId = String(route.query.channelId || '');
  const explicit = Boolean(qDeviceId || qPeerId || qChannelId);
  if (!explicit && labStore.tabs.length > 0) return;

  // Open an observation tab without sending any register or play command (Page Decision 05).
  const dev = devicesById.value[qDeviceId] || workspaceStore.devices[0];
  const peer =
    peersById.value[qPeerId] ||
    (qProtocol === 'GB28181' || qProtocol === 'ONVIF'
      ? peers.value.find((p) => peerRoleOf(p) === peerRoleForProtocol(qProtocol as LabProtocol))
      : undefined) ||
    peers.value.find((p) => peerRoleOf(p) === 'GB_UPPER' || peerRoleOf(p) === 'ONVIF_CLIENT');
  if (!dev || !peer) return;
  const protocol: LabProtocol = qProtocol === 'ONVIF' || qProtocol === 'GB28181' ? qProtocol : protocolForPeer(peer);
  await run('open', () =>
    labStore.openOrReuseLab(
      sceneId.value,
      instanceStore.viewId,
      buildLabPair(sceneId.value, protocol, deviceIdOf(dev), peerIdOf(peer), qChannelId || firstChannelId(dev) || undefined),
    ),
  );
}

let pollTimer: ReturnType<typeof setInterval> | null = null;
let pollTick = 0;

onMounted(() => {
  initLabData();
  pollTimer = setInterval(async () => {
    if (v2Unavailable.value || !sceneId.value || busy.value) return;
    if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
    if (!activeTab.value?.followLatest) return;
    pollTick += 1;
    await labStore.refresh().catch(() => undefined);
    if (pollTick % 5 === 0) await workspaceStore.refresh(sceneId.value).catch(() => undefined);
  }, 3000);
});

onBeforeUnmount(() => {
  if (pollTimer) clearInterval(pollTimer);
});

watch(sceneId, initLabData);
watch(
  () => activeTab.value?.hideHeartbeat,
  (hide, prev) => {
    if (prev !== undefined && hide !== prev) reloadLabs();
  },
);
// Re-attach to a capture that is still recording after a reload.
watch(activeLabId, async (labId) => {
  const tab = activeTab.value;
  if (!labId || !tab || tab.activeCaptureId || !sceneId.value || v2Unavailable.value) return;
  const res = await ds2Api
    .captures<DS2ListResponse<DS2Capture>>({
      pathParams: { sceneId: sceneId.value, labId },
      query: { viewId: instanceStore.viewId, state: 'RECORDING' },
    })
    .catch(() => ({ items: [] as DS2Capture[] }));
  const recording = (res.items || []).find((c) => c.state === 'RECORDING');
  if (recording && activeTab.value?.lab.labId === labId) activeTab.value.activeCaptureId = recording.captureId;
});

// ---------------------------------------------------------------- split pane

function onSplitPointerDown(e: PointerEvent) {
  const el = e.currentTarget as HTMLElement;
  el.setPointerCapture(e.pointerId);
  isDraggingSplit.value = true;
}
function onSplitPointerMove(e: PointerEvent) {
  if (!isDraggingSplit.value || !splitContainerRef.value) return;
  const rect = splitContainerRef.value.getBoundingClientRect();
  const pct = ((e.clientX - rect.left) / rect.width) * 100;
  splitPercent.value = Math.min(72, Math.max(28, pct));
}
function onSplitPointerUp(e: PointerEvent) {
  const el = e.currentTarget as HTMLElement;
  if (el.hasPointerCapture(e.pointerId)) el.releasePointerCapture(e.pointerId);
  isDraggingSplit.value = false;
}

// ---------------------------------------------------------------- tabs

function openPairModal() {
  const dev = activeDevice.value || workspaceStore.devices[0] || null;
  pairForm.protocol = activeTab.value ? activeProtocol.value : 'GB28181';
  pairForm.deviceId = deviceIdOf(dev);
  pairForm.channelId = (activeTab.value && activeChannelId.value) || firstChannelId(dev);
  pairForm.peerId = undefined;
  pairModalOpen.value = true;
}

watch(
  () => pairForm.deviceId,
  () => {
    const ids = channelsOf(modalDevice.value).map((c) => String(c.channelId));
    if (!ids.includes(pairForm.channelId)) pairForm.channelId = ids[0] || '';
  },
);
watch(
  () => pairForm.protocol,
  () => {
    if (pairForm.peerId && !modalPeers.value.some((p) => peerIdOf(p) === pairForm.peerId)) pairForm.peerId = undefined;
  },
);

async function handleCreateLabTab() {
  const dev = modalDevice.value || workspaceStore.devices[0];
  if (!dev) {
    message.warning('当前场景暂无设备');
    return;
  }
  const devId = deviceIdOf(dev);
  const channelId = pairForm.channelId || firstChannelId(dev) || undefined;
  const peer = pairForm.peerId ? peersById.value[pairForm.peerId] : undefined;
  await run('pair', async () => {
    if (!peer) {
      // Quick pair: prepare (or reuse) a local peer for the protocol and open the tab.
      const op = requireSucceeded(
        await ds2Client.executeAndWait('quickPair', {
          pathParams: { sceneId: sceneId.value },
          body: quickPairBody(sceneId.value, instanceStore.viewId, pairForm.protocol, devId, channelId),
        }),
        '快速配对',
      );
      await loadPeers();
      await labStore.focusLab(sceneId.value, op.labId, instanceStore.viewId);
      message.success('已准备本地测试端并打开配对标签');
    } else {
      await labStore.openOrReuseLab(
        sceneId.value,
        instanceStore.viewId,
        buildLabPair(sceneId.value, pairForm.protocol, devId, peerIdOf(peer), channelId),
      );
    }
    pairModalOpen.value = false;
  });
}

async function handleCloseTab(labId: string) {
  await run('close', () => labStore.closeTab(sceneId.value, labId, instanceStore.viewId));
}

// ---------------------------------------------------------------- peer-side actions

async function sendQuery(type: string = defaultQueryType(activeProtocol.value)) {
  const tab = activeTab.value;
  if (!tab) return;
  await run(`query:${type}`, async () => {
    const op = await ds2Client.executeAndWait('query', {
      pathParams: { sceneId: sceneId.value, labId: tab.lab.labId },
      body: queryBody(type, recordingWindow.value),
    });
    const res = op.operationId
      ? await ds2Api.queryResult<QueryResultSummary>({
          pathParams: { sceneId: sceneId.value, labId: tab.lab.labId, operationId: op.operationId },
        }).catch(() => null)
      : null;
    await labStore.refresh();
    if (!res) {
      throw new Error(op.issue?.message || `协议查询未完成（${op.state}）`);
    }
    queryResult.value = res;
    queryOpen.value = true;
    const fb = queryResultFeedback(type, op.state, res);
    if (fb.level === 'error') message.error(fb.message);
    else if (fb.level === 'warning') message.warning(fb.message);
    else message.success(fb.message);
  });
}

async function startPlay(opts: { type?: PlayMediaKind; stream?: 'MAIN' | 'SUB'; observationMs?: number } = {}) {
  const tab = activeTab.value;
  if (!tab) return;
  await run(`play:${opts.type || 'LIVE'}`, async () => {
    const op = await ds2Client.executeAndWait('play', {
      pathParams: { sceneId: sceneId.value, labId: tab.lab.labId },
      body: playBody({ ...opts, window: recordingWindow.value }),
    });
    await labStore.refresh();
    if (op.state === 'SUCCEEDED') {
      message.success('点播请求已完成，请在下方时间线与接收画面核对各阶段证据');
    } else {
      message.warning(op.issue?.message || `点播未完成（${op.state}），请核对时间线阶段证据`);
    }
  });
}

async function injectStreamLossFault(durationSeconds: number): Promise<string> {
  const tab = activeTab.value;
  if (!tab || !activeDeviceId.value || !activeChannelId.value) throw new Error('当前标签缺少设备或通道');
  const body = streamLossFaultBody(activeChannelId.value, tab.lab.labId, durationSeconds);
  const plan = await ds2Client.preview('injectFault', {
    pathParams: { sceneId: sceneId.value, deviceId: activeDeviceId.value },
    body,
  });
  if (!plan.executable) throw new Error(plan.issues?.[0]?.message || '故障计划不可执行');
  const op = requireSucceeded(
    await ds2Client.executeAndWait('injectFault', {
      pathParams: { sceneId: sceneId.value, deviceId: activeDeviceId.value },
      body,
      planId: plan.planId,
    }),
    '注入故障',
  );
  return op.faultId || '';
}

async function recoverFault(faultId: string) {
  if (!faultId || !activeDeviceId.value) return;
  requireSucceeded(
    await ds2Client.executeAndWait('recoverFault', {
      pathParams: { sceneId: sceneId.value, deviceId: activeDeviceId.value, faultId },
      body: { action: 'RECOVER' },
    }),
    '恢复故障',
  );
}

/** Honest first-packet timeout: suppress the channel stream with a short STREAM_LOSS fault, play, then recover. */
async function verifyFirstPacketTimeout() {
  const tab = activeTab.value;
  if (!tab) return;
  await run('timeout', async () => {
    const faultId = await injectStreamLossFault(30);
    try {
      const op = await ds2Client.executeAndWait('play', {
        pathParams: { sceneId: sceneId.value, labId: tab.lab.labId },
        body: playBody({ type: 'LIVE', observationMs: 2000 }),
      });
      if (op.issue) message.warning(`首包超时已复现：${op.issue.message}`);
      else message.info('通道断流期间仍收到首包，请核对时间线');
    } finally {
      await recoverFault(faultId).catch(() => undefined);
      await labStore.refresh();
      await workspaceStore.refresh(sceneId.value);
    }
  });
}

async function stopActiveSession(sessionId?: string) {
  const session = sessionId ? labSessions.value.find((s) => s.sessionId === sessionId) : activeSession.value;
  if (!session) return;
  await run(`stop:${session.sessionId}`, async () => {
    if (latestSession.value?.sessionId === session.sessionId) {
      await receiverPlayerRef.value?.abortActive();
    }
    requireSucceeded(
      await ds2Client.executeAndWait('stopSession', {
        pathParams: { sceneId: sceneId.value, sessionId: session.sessionId },
        body: STOP_BODY,
      }),
      '停播释放',
    );
    const prev = clientPresentBySession.value[session.sessionId];
    if (prev?.state === 'PRESENTED') {
      clientPresentBySession.value = {
        ...clientPresentBySession.value,
        [session.sessionId]: { ...prev, historical: true },
      };
    }
    await labStore.refresh();
    message.success(`已结束会话 ${session.sessionId}（其他会话保持运行）`);
  });
}

async function stopAllActiveSessions() {
  const targets = activeSessions.value.map((s) => s.sessionId);
  if (!targets.length) return;
  await run('stop:all', async () => {
    await receiverPlayerRef.value?.abortActive();
    for (const sid of targets) {
      await ds2Client.executeAndWait('stopSession', {
        pathParams: { sceneId: sceneId.value, sessionId: sid },
        body: STOP_BODY,
      });
      const prev = clientPresentBySession.value[sid];
      if (prev?.state === 'PRESENTED') {
        clientPresentBySession.value = {
          ...clientPresentBySession.value,
          [sid]: { ...prev, historical: true },
        };
      }
    }
    await labStore.refresh();
    message.success(`已释放 ${targets.length} 个活动会话`);
  });
}

async function downloadSessionRecording(session: DS2Session | null) {
  if (!session?.fileId) return;
  await run(`dl:${session.sessionId}`, async () => {
    const content = await ds2Api.file<unknown>({ pathParams: { fileId: session.fileId as string } });
    let blob: Blob;
    if (typeof Blob !== 'undefined' && content instanceof Blob) {
      blob = content;
    } else if (content && typeof content === 'object' && typeof (content as Record<string, unknown>).contentBase64 === 'string') {
      const b64 = String((content as Record<string, unknown>).contentBase64);
      const bin = atob(b64);
      const bytes = new Uint8Array(bin.length);
      for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
      blob = new Blob([bytes], { type: 'video/mp4' });
    } else {
      throw new Error('录像导出响应未包含有效 MP4 二进制或 contentBase64');
    }
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `recording-${session.sessionId}.mp4`;
    a.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
    message.success(`已下载录像文件 recording-${session.sessionId}.mp4（${blob.size} bytes · loopback 合成帧）`);
  });
}

async function handleNoteManualStep() {
  const tab = activeTab.value;
  if (!tab) return;
  if (!manualStepNote.value.trim()) {
    message.warning('请先填写人工核对步骤');
    return;
  }
  await run('note', async () => {
    requireSucceeded(
      await ds2Client.executeAndWait('noteManualStep', {
        pathParams: { sceneId: sceneId.value, labId: tab.lab.labId },
        body: manualStepBody(instanceStore.viewId, manualStepNote.value, manualStepIntent.value),
      }),
      '记录步骤',
    );
    manualStepNote.value = '';
    await labStore.refresh();
    message.success('已记录外部人工核对步骤');
  });
}

// ---------------------------------------------------------------- device-side actions

async function sendRegistration(action: 'REGISTER' | 'UNREGISTER' | 'PAUSE_HEARTBEAT' | 'RESUME_HEARTBEAT') {
  const tab = activeTab.value;
  if (!tab || !activeDeviceId.value) return;
  const bindingId = bindingIdFor(activeDevice.value, activePeerId.value);
  if (!bindingId) {
    message.warning('该设备尚未绑定 GB28181 上级，无法发起注册；请先在「模拟设备」配置中添加上级绑定');
    return;
  }
  await run(`reg:${action}`, async () => {
    const op = await ds2Client.executeAndWait('registration', {
      pathParams: { sceneId: sceneId.value, deviceId: activeDeviceId.value, bindingId },
      body: registrationBody(action, tab.lab.labId),
    });
    await Promise.all([labStore.refresh(), workspaceStore.refresh(sceneId.value)]);
    const binding = bindingFor(activeDevice.value, activePeerId.value);
    const fb = registrationFeedback(action, op.state, binding, op.issue?.message);
    if (fb.level === 'error') message.error(fb.message);
    else if (fb.level === 'warning') message.warning(fb.message);
    else message.success(fb.message);
  });
}

async function triggerAlarm(type: 'MOTION' | 'TAMPER' | 'VIDEO_LOSS' = 'MOTION') {
  const tab = activeTab.value;
  if (!tab || !activeDeviceId.value || !activeChannelId.value) return;
  await run(`alarm:${type}`, async () => {
    const op = requireSucceeded(
      await ds2Client.executeAndWait('alarm', {
        pathParams: { sceneId: sceneId.value, deviceId: activeDeviceId.value, channelId: activeChannelId.value },
        body: alarmBody(type, tab.lab.labId),
      }),
      '触发报警',
    );
    await labStore.refresh();
    const matched = labStore.events.filter((ev) => String(ev.operationId || '') === op.operationId);
    if (matched.some((ev) => ev.observation === 'CONFIRMED')) {
      message.success(`报警 ${type} 已获上级确认投递（详见时间线脱敏 SIP 报文）`);
    } else if (matched.some((ev) => ev.observation === 'LOCAL')) {
      message.warning(`报警 ${type} 仅在设备本地记录（当前无已注册对端接收确认，详见时间线）`);
    } else if (matched.length) {
      message.warning(`报警 ${type} 投递未确认或失败（详见时间线证据）`);
    } else {
      message.info(`已触发报警 ${type}（请在时间线确认投递证据）`);
    }
  });
}

async function simulateStreamLoss() {
  const tab = activeTab.value;
  if (!tab) return;
  await run('fault', async () => {
    const faultId = await injectStreamLossFault(60);
    if (faultId) tab.faultIds = [...tab.faultIds, faultId];
    await labStore.refresh();
    await workspaceStore.refresh(sceneId.value);
    message.warning('已注入通道断流故障（60 秒后自动恢复，也可点击「恢复断流」）');
  });
}

async function recoverStreamLoss() {
  const tab = activeTab.value;
  if (!tab || tab.faultIds.length === 0) return;
  await run('recover', async () => {
    for (const id of tab.faultIds) {
      await recoverFault(id).catch((e) => {
        // Already expired faults are fine to drop.
        if (!(e instanceof DS2ApiError) || e.status !== 404) throw e;
      });
    }
    tab.faultIds = [];
    await labStore.refresh();
    await workspaceStore.refresh(sceneId.value);
    message.success('已恢复通道断流故障');
  });
}

// ---------------------------------------------------------------- event subscriptions (ONVIF PullPoint)

const activeSubscription = computed(() => (activeLabId.value ? activeSubByLab.value[activeLabId.value] || null : null));

async function subscribeLabEvents() {
  const tab = activeTab.value;
  if (!tab) return;
  await run('sub:create', async () => {
    const op = requireSucceeded(
      await ds2Client.executeAndWait('subscribe', {
        pathParams: { sceneId: sceneId.value, labId: tab.lab.labId },
        body: { type: activeProtocol.value === 'ONVIF' ? 'EVENTS' : 'ALARM', leaseSeconds: 120 },
      }),
      '订阅事件',
    );
    const subId = String(op.subscriptionId || '');
    if (!subId) throw new Error('订阅未返回 subscriptionId');
    const subsRes = await ds2Api
      .subscriptions<DS2ListResponse<Record<string, unknown>>>({
        pathParams: { sceneId: sceneId.value },
        query: { labId: tab.lab.labId },
      })
      .catch(() => ({ items: [] as Array<Record<string, unknown>> }));
    const found = (subsRes.items || []).find((s) => String(s.subscriptionId) === subId);
    activeSubByLab.value = {
      ...activeSubByLab.value,
      [tab.lab.labId]: {
        subscriptionId: subId,
        expiresAt: found?.expiresAt ? String(found.expiresAt) : undefined,
        pulledCount: 0,
      },
    };
    await labStore.refresh();
    message.success(`已创建 PullPoint 订阅 ${subId}${found?.expiresAt ? `（到期 ${found.expiresAt}）` : ''}`);
  });
}

async function pullLabNotifications() {
  const tab = activeTab.value;
  const sub = activeSubscription.value;
  if (!tab || !sub) return;
  await run('sub:pull', async () => {
    const res = await ds2Api.notifications<{ items?: Array<Record<string, unknown>>; total?: number }>({
      pathParams: { sceneId: sceneId.value, subscriptionId: sub.subscriptionId },
      query: { limit: 50 },
    });
    const total = res.total ?? res.items?.length ?? 0;
    activeSubByLab.value = {
      ...activeSubByLab.value,
      [tab.lab.labId]: { ...sub, pulledCount: total },
    };
    await labStore.refresh();
    if (total > 0) message.success(`已从 PullPoint 拉取并核对 ${total} 条通知（详见时间线 RECEIVED）`);
    else message.info('PullMessages 暂未收到新通知（无新事件不代表故障已解除）');
  });
}

async function renewLabSubscription() {
  const tab = activeTab.value;
  const sub = activeSubscription.value;
  if (!tab || !sub) return;
  await run('sub:renew', async () => {
    requireSucceeded(
      await ds2Client.executeAndWait('subscriptionControl', {
        pathParams: { sceneId: sceneId.value, subscriptionId: sub.subscriptionId },
        body: { action: 'RENEW', leaseSeconds: 120 },
      }),
      '续订事件',
    );
    await labStore.refresh();
    message.success(`已续订 ${sub.subscriptionId}（+120s）`);
  });
}

async function cancelLabSubscription() {
  const tab = activeTab.value;
  const sub = activeSubscription.value;
  if (!tab || !sub) return;
  await run('sub:cancel', async () => {
    requireSucceeded(
      await ds2Client.executeAndWait('subscriptionControl', {
        pathParams: { sceneId: sceneId.value, subscriptionId: sub.subscriptionId },
        body: { action: 'CANCEL' },
      }),
      '退订事件',
    );
    const next = { ...activeSubByLab.value };
    delete next[tab.lab.labId];
    activeSubByLab.value = next;
    await labStore.refresh();
    message.success(`已退订 ${sub.subscriptionId}（历史通知已保留）`);
  });
}

// ---------------------------------------------------------------- capture & history

async function toggleCapture() {
  const tab = activeTab.value;
  if (!tab) return;
  await run('capture', async () => {
    if (tab.activeCaptureId) {
      requireSucceeded(
        await ds2Client.executeAndWait('stopCapture', {
          pathParams: { sceneId: sceneId.value, labId: tab.lab.labId, captureId: tab.activeCaptureId },
          body: STOP_BODY,
        }),
        '停止录制',
      );
      tab.activeCaptureId = null;
      message.success('操作录制已停止，可随时提取为 Apifox 用例依据');
    } else {
      const op = requireSucceeded(
        await ds2Client.executeAndWait('startCapture', {
          pathParams: { sceneId: sceneId.value, labId: tab.lab.labId },
          body: { viewId: instanceStore.viewId },
        }),
        '开始录制',
      );
      if (!op.captureId) throw new Error('开始录制未返回 captureId');
      tab.activeCaptureId = op.captureId;
      message.success('已开始录制本标签主动操作（周期心跳不会混入）');
    }
  });
}

function operationIdsFor(selectedEvidenceIds: string[]): string[] {
  const wanted = new Set(selectedEvidenceIds);
  return labStore.events
    .filter((ev) => wanted.has(String(ev.evidenceId || ev.seq)))
    .map((ev) => String(ev.operationId || ''))
    .filter(Boolean);
}

async function handleExtract(selectedIds: string[]) {
  const tab = activeTab.value;
  if (!tab) return;
  await run('extract', async () => {
    extractData.value = await ds2Api.extract<DS2Extract>({
      pathParams: { sceneId: sceneId.value, labId: tab.lab.labId },
      body: historyScopeBody(operationIdsFor(selectedIds)),
    });
    extractOpen.value = true;
  });
}

async function handleExportHistory(selectedIds: string[]) {
  const tab = activeTab.value;
  if (!tab) return;
  await run('export', async () => {
    const op = requireSucceeded(
      await ds2Client.executeAndWait('exportHistory', {
        pathParams: { sceneId: sceneId.value, labId: tab.lab.labId },
        body: historyScopeBody(operationIdsFor(selectedIds)),
      }),
      '导出记录',
    );
    if (!op.fileId) throw new Error('导出未返回文件');
    const content = await ds2Api.file<unknown>({ pathParams: { fileId: op.fileId } });
    const blob =
      content instanceof Blob ? content : new Blob([JSON.stringify(content, null, 2)], { type: 'application/json' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `lab-${tab.lab.labId}-history.json`;
    a.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
    message.success('脱敏调试记录已导出（不含口令、令牌或音视频原文）');
  });
}

function stepTitle(step: Record<string, unknown>, idx: number): string {
  const order = step.seq ?? step.order ?? idx + 1;
  return `#${String(order)} ${String(step.action || step.summary || step.operationId || '')}`;
}
</script>

<template>
  <div class="space-y-3">
    <a-alert
      v-if="v2Unavailable"
      type="warning"
      show-icon
      message="统一控制台未挂载设备实例接口，协议实验室不可用"
      description="协议实验室依赖设备实例的 /sim/v2 控制接口。请在以 --web 启动的设备实例控制台中使用（README 示例为 http://127.0.0.1:19760/）。本控制台提供单设备演示与压测入口。"
      data-testid="lab-v2-unavailable"
    />

    <template v-else>
      <!-- Top Multi-Tab Bar (Page Decision 05: reuse tabs by scene/protocol/pair/channel) -->
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div class="flex items-center gap-2 overflow-x-auto ds-scroll-thin pb-1">
          <div
            v-for="tab in labStore.tabs"
            :key="tab.lab.labId"
            class="ds-pressable inline-flex items-center gap-2 px-3 py-1.5 rounded-lg border text-xs cursor-pointer shrink-0"
            :class="
              tab.lab.labId === labStore.activeLabId
                ? 'border-[var(--ds-primary)] bg-[var(--ds-primary-soft)] text-[var(--ds-primary)] font-medium'
                : 'border-[var(--ds-border)] bg-[var(--ds-surface)]'
            "
            @click="labStore.selectTab(tab.lab.labId)"
          >
            <FlaskConical class="w-3.5 h-3.5" />
            <span>{{ tabLabel(tab) }}</span>
            <button
              type="button"
              class="border-0 bg-transparent p-0 cursor-pointer text-current opacity-70 hover:opacity-100"
              aria-label="关闭标签"
              @click.stop="handleCloseTab(tab.lab.labId)"
            >
              <X class="w-3.5 h-3.5" />
            </button>
          </div>

          <a-button size="small" type="dashed" data-testid="lab-new-tab-btn" @click="openPairModal">
            <Plus class="w-3.5 h-3.5 inline mr-1" />
            新建配对会话
          </a-button>
        </div>

        <div v-if="activeTab" class="flex items-center gap-2">
          <a-segmented
            v-model:value="activeTab.mode"
            size="small"
            data-testid="lab-mode-switcher"
            :options="[
              { label: '自由调试', value: 'FREE' },
              { label: '专项调试', value: 'SPECIALTY' },
            ]"
          />
          <a-button
            size="small"
            :danger="Boolean(activeTab.activeCaptureId)"
            :loading="busy === 'capture'"
            data-testid="lab-capture-btn"
            @click="toggleCapture"
          >
            <Circle class="w-3 h-3 inline mr-1 fill-current" />
            {{ activeTab.activeCaptureId ? '停止录制' : '开始录制' }}
          </a-button>
        </div>
      </div>

      <div v-if="!activeTab" class="ds-card p-10 text-center space-y-3">
        <div class="text-sm font-medium">尚未打开调试标签</div>
        <div class="ds-caption">点击「新建配对会话」选择协议与双方，或从工作台「立即体验」一键进入。</div>
        <a-button type="primary" :loading="busy === 'open'" @click="openPairModal">新建配对会话</a-button>
      </div>

      <template v-else>
        <!-- Specialty Sub-Bar (switching mode/specialty NEVER interrupts running sessions - AC-43) -->
        <div
          v-if="activeTab.mode === 'SPECIALTY'"
          class="ds-card p-2 space-y-2"
          data-testid="lab-specialty-bar"
        >
          <div class="flex items-center gap-1.5 overflow-x-auto ds-scroll-thin">
            <a-button
              v-for="sp in SPECIALTIES"
              :key="sp.key"
              size="small"
              :type="activeTab.specialty === sp.key ? 'primary' : 'text'"
              @click="activeTab.specialty = sp.key"
            >
              {{ sp.label }}
            </a-button>
          </div>

          <div class="flex flex-wrap items-center gap-2 px-1 pb-1 text-xs" data-testid="lab-specialty-actions">
            <template v-if="activeTab.specialty === 'REGISTER'">
              <template v-if="activeProtocol === 'GB28181'">
                <a-button size="small" :loading="busy === 'reg:REGISTER'" @click="sendRegistration('REGISTER')">注册</a-button>
                <a-button size="small" :loading="busy === 'reg:UNREGISTER'" @click="sendRegistration('UNREGISTER')">注销</a-button>
                <a-button size="small" :loading="busy === 'reg:PAUSE_HEARTBEAT'" @click="sendRegistration('PAUSE_HEARTBEAT')">暂停心跳</a-button>
                <a-button size="small" :loading="busy === 'reg:RESUME_HEARTBEAT'" @click="sendRegistration('RESUME_HEARTBEAT')">恢复心跳</a-button>
              </template>
              <span v-else class="ds-caption">ONVIF 无注册保活流程，请使用「目录查询」中的设备信息与能力查询。</span>
            </template>

            <template v-else-if="activeTab.specialty === 'CATALOG'">
              <a-button
                v-for="t in queryTypes"
                :key="t"
                size="small"
                :loading="busy === `query:${t}`"
                @click="sendQuery(t)"
              >
                {{ QUERY_LABELS[t] || t }}
              </a-button>
            </template>

            <template v-else-if="activeTab.specialty === 'LIVE'">
              <a-button size="small" type="primary" :loading="busy === 'play:LIVE'" @click="startPlay({ stream: 'MAIN' })">主码流点播</a-button>
              <a-button size="small" @click="startPlay({ stream: 'SUB' })">子码流点播</a-button>
              <a-button size="small" :loading="busy === 'timeout'" @click="verifyFirstPacketTimeout">验证首包超时</a-button>
              <a-button v-if="activeSession" size="small" danger :loading="busy === 'stop'" @click="stopActiveSession">停播释放</a-button>
            </template>

            <template v-else-if="activeTab.specialty === 'PTZ'">
              <template v-if="supportsPtz">
                <a-button size="small" :loading="busy === 'query:PTZ_STATUS'" @click="sendQuery('PTZ_STATUS')">云台状态</a-button>
                <a-button size="small" :loading="busy === 'query:PRESETS'" @click="sendQuery('PRESETS')">预置位</a-button>
              </template>
              <span v-else class="ds-caption">当前通道不支持云台控制（AC-45：已禁用云台命令发送）</span>
            </template>

            <template v-else-if="activeTab.specialty === 'PLAYBACK'">
              <template v-if="recordingWindow">
                <span class="ds-caption ds-mono">
                  {{ activeProtocol === 'ONVIF' ? 'Profile G 录像窗' : '时间窗' }} {{ recordingWindow.start }} ~ {{ recordingWindow.end }}
                </span>
                <a-button size="small" :loading="busy === 'query:RECORDINGS'" @click="sendQuery('RECORDINGS')">录像检索</a-button>
                <a-button size="small" type="primary" :loading="busy === 'play:REPLAY'" @click="startPlay({ type: 'REPLAY' })">录像回放</a-button>
                <a-button size="small" :loading="busy === 'play:DOWNLOAD'" @click="startPlay({ type: 'DOWNLOAD' })">录像下载</a-button>
              </template>
              <span v-else class="ds-caption">设备未开启模拟存储或无可用录像时间窗</span>
            </template>

            <template v-else-if="activeTab.specialty === 'ALARM'">
              <a-button size="small" :loading="busy === 'alarm:MOTION'" @click="triggerAlarm('MOTION')">移动侦测</a-button>
              <a-button size="small" :loading="busy === 'alarm:TAMPER'" @click="triggerAlarm('TAMPER')">遮挡报警</a-button>
              <a-button size="small" :loading="busy === 'alarm:VIDEO_LOSS'" @click="triggerAlarm('VIDEO_LOSS')">视频丢失</a-button>
              <template v-if="activeProtocol === 'ONVIF'">
                <a-button size="small" @click="sendQuery('EVENTS')">事件能力</a-button>
                <a-button v-if="!activeSubscription" size="small" type="primary" ghost :loading="busy === 'sub:create'" @click="subscribeLabEvents">订阅事件</a-button>
                <template v-else>
                  <a-tag color="blue" class="m-0 ds-mono text-[11px]">{{ activeSubscription.subscriptionId }} · 已拉 {{ activeSubscription.pulledCount ?? 0 }}</a-tag>
                  <a-button size="small" type="primary" :loading="busy === 'sub:pull'" @click="pullLabNotifications">拉取通知</a-button>
                  <a-button size="small" :loading="busy === 'sub:renew'" @click="renewLabSubscription">续订</a-button>
                  <a-button size="small" danger ghost :loading="busy === 'sub:cancel'" @click="cancelLabSubscription">退订</a-button>
                </template>
              </template>
            </template>

            <template v-else-if="activeTab.specialty === 'POSITION'">
              <a-button v-if="activeProtocol === 'GB28181'" size="small" :loading="busy === 'query:POSITION'" @click="sendQuery('POSITION')">查询移动位置</a-button>
              <span v-else class="ds-caption">ONVIF 不提供移动位置查询</span>
            </template>

            <template v-else-if="activeTab.specialty === 'AUDIO'">
              <template v-if="activeProtocol === 'ONVIF'">
                <span class="ds-caption">不属于当前能力要求：capabilities.yaml 无 ONVIF 语音/backchannel 项，且锁定 onvif-client/server:0.1.4 未提供音频对讲 API。</span>
              </template>
              <template v-else-if="supportsAudio">
                <a-button size="small" :loading="busy === 'play:TALK'" @click="startPlay({ type: 'TALK' })">语音对讲</a-button>
                <a-button size="small" :loading="busy === 'play:BROADCAST'" @click="startPlay({ type: 'BROADCAST' })">语音广播</a-button>
                <a-button v-if="activeSession" size="small" danger @click="stopActiveSession()">结束会话</a-button>
                <span class="ds-caption">loopback 使用合成 8kHz PCMA RTP 环回（非真实麦克风/扬声器）。</span>
              </template>
              <span v-else class="ds-caption">当前通道未声明音频能力</span>
            </template>

            <template v-else-if="activeTab.specialty === 'FAULT'">
              <a-button size="small" danger ghost :loading="busy === 'fault'" @click="simulateStreamLoss">注入通道断流</a-button>
              <a-button size="small" :disabled="activeTab.faultIds.length === 0" :loading="busy === 'recover'" @click="recoverStreamLoss">恢复断流</a-button>
              <a-button size="small" :loading="busy === 'timeout'" @click="verifyFirstPacketTimeout">验证首包超时</a-button>
            </template>
          </div>
        </div>

        <!-- Mobile Side Switcher (Narrow screen <= 768px) -->
        <div class="md:hidden">
          <a-segmented
            v-model:value="mobileSide"
            block
            :options="[
              { label: `设备侧 · ${deviceName}`, value: 'LEFT' },
              { label: `测试端侧 · ${peerName}`, value: 'RIGHT' },
            ]"
          />
        </div>

        <!-- Dual-Pane Interactive Workspace (Desktop 1:1 pointer-drag split; Mobile tabbed) -->
        <div ref="splitContainerRef" class="flex flex-col md:flex-row items-stretch gap-2 md:gap-0">
          <!-- Left Pane: Simulator Device Side -->
          <div
            class="ds-card p-3.5 space-y-3 min-w-0"
            :class="mobileSide === 'LEFT' ? 'block' : 'hidden md:block'"
            :style="{ flexBasis: `${splitPercent}%` }"
            data-testid="lab-left-pane"
          >
            <div class="flex items-center justify-between gap-2">
              <div>
                <div class="font-semibold text-sm">设备侧 · {{ deviceName }}</div>
                <div class="ds-caption ds-mono">
                  通道: {{ activeChannelId || '-' }} · 协议: {{ activeProtocol }}
                  · {{ isDeviceOn(activeDevice) ? '运行中' : '未运行' }}
                </div>
              </div>
              <a-tag color="blue" class="m-0">本端受控</a-tag>
            </div>

            <PreviewPlayer
              :scene-id="sceneId"
              :lab-id="activeLabId"
              :device-id="activeDeviceId"
              :device-name="deviceName"
              :channel-id="activeChannelId"
              mode="LOCAL"
              :online="isDeviceOn(activeDevice) && activeChannel?.online !== false"
              compact
            />

            <div class="flex flex-wrap gap-2">
              <a-button
                v-if="activeProtocol === 'GB28181'"
                size="small"
                :loading="busy === 'reg:REGISTER'"
                @click="sendRegistration('REGISTER')"
              >
                发送注册
              </a-button>
              <a-button size="small" :loading="busy === 'alarm:MOTION'" @click="triggerAlarm('MOTION')">触发报警</a-button>
              <a-button size="small" danger ghost :loading="busy === 'fault'" @click="simulateStreamLoss">模拟断流</a-button>
              <a-button
                v-if="activeTab.faultIds.length"
                size="small"
                :loading="busy === 'recover'"
                @click="recoverStreamLoss"
              >
                <RotateCcw class="w-3.5 h-3.5 inline mr-1" />
                恢复断流
              </a-button>
            </div>

            <PtzControlPanel
              v-if="activeTab.mode === 'SPECIALTY' && activeTab.specialty === 'PTZ' && activeDeviceId && supportsPtz"
              :scene-id="sceneId"
              :device-id="activeDeviceId"
              :channel-id="activeChannelId"
              :lab-id="activeLabId"
              :protocol="activeProtocol"
              :ptz-state="ptzPoseOf(activeDevice, activeChannelId)"
              @updated="workspaceStore.refresh(sceneId)"
            />
          </div>

          <!-- Draggable 1:1 Divider Handle (Desktop only) -->
          <div
            class="hidden md:flex ds-split-handle"
            :data-dragging="isDraggingSplit"
            role="separator"
            aria-orientation="vertical"
            aria-label="拖动调整左右面板比例"
            @pointerdown="onSplitPointerDown"
            @pointermove="onSplitPointerMove"
            @pointerup="onSplitPointerUp"
          />

          <!-- Right Pane: Test Peer / External Diagnostic View -->
          <div
            class="ds-card p-3.5 space-y-3 min-w-0"
            :class="mobileSide === 'RIGHT' ? 'block' : 'hidden md:block'"
            :style="{ flexBasis: `${100 - splitPercent}%` }"
            data-testid="lab-right-pane"
          >
            <div class="flex items-center justify-between gap-2">
              <div>
                <div class="font-semibold text-sm">对端侧 · {{ peerName }}</div>
                <div class="ds-caption">
                  {{ peerIsExternal ? '外部目标（平台侧独立登录与选记录）' : '本地可观测测试端' }}
                </div>
              </div>
              <a-tag :color="peerIsExternal ? 'orange' : 'green'" class="m-0">
                {{ peerIsExternal ? '外部' : '本地' }}
              </a-tag>
            </div>

            <!-- Honest Receiver Preview (NEVER falls back to local device source image - AC-44/72) -->
            <PreviewPlayer
              ref="receiverPlayerRef"
              :scene-id="sceneId"
              :lab-id="activeLabId"
              :device-id="activeDeviceId"
              :device-name="deviceName"
              :channel-id="activeChannelId"
              :session-id="latestSession?.sessionId"
              :session-type="latestSession?.type"
              :stream="latestSession?.stream"
              :mode="latestIsAudio ? 'AUDIO' : 'RECEIVER'"
              :receiver-state="receiverEvidenceState"
              :auto-play="receiverEvidenceState === 'STREAMING'"
              compact
              @present-state="handleReceiverPresent"
            />

            <!-- Real downloadable MP4 file for DOWNLOAD sessions -->
            <div v-if="latestSession?.type === 'DOWNLOAD'" class="flex items-center justify-between gap-2 text-xs px-2.5 py-1.5 rounded-lg border border-[var(--ds-border)] bg-[var(--ds-canvas)]">
              <span v-if="latestSession.fileId" class="ds-mono">
                已封装录像文件（{{ latestSession.fileId }} · loopback 合成帧）
              </span>
              <span v-else class="text-amber-600">未生成可下载录像文件（未收到可封装视频帧）</span>
              <a-button v-if="latestSession.fileId" size="small" type="primary" ghost :loading="busy === `dl:${latestSession.sessionId}`" @click="downloadSessionRecording(latestSession)">
                下载 MP4
              </a-button>
            </div>

            <!-- All active sessions strip so duplicate clicks never leave orphaned sessions hidden -->
            <div v-if="activeSessions.length" class="flex flex-wrap items-center gap-1.5 text-[11px] px-2.5 py-1.5 rounded-lg border border-[var(--ds-border)] bg-[var(--ds-canvas)]">
              <span class="font-medium text-[var(--ds-text-muted)]">活动会话（{{ activeSessions.length }}）：</span>
              <a-tag
                v-for="s in activeSessions"
                :key="s.sessionId"
                closable
                class="m-0 ds-mono"
                @close.prevent="stopActiveSession(s.sessionId)"
              >
                {{ s.sessionId }} · {{ s.type }}{{ s.stream ? `/${s.stream}` : '' }}
              </a-tag>
              <a-button v-if="activeSessions.length > 1" size="small" danger type="link" class="px-1 h-auto text-[11px]" @click="stopAllActiveSessions">
                全部释放
              </a-button>
            </div>

            <div class="flex flex-wrap gap-2">
              <a-button size="small" :loading="busy?.startsWith('query:')" @click="sendQuery()">
                <Search class="w-3.5 h-3.5 inline mr-1" />
                {{ activeProtocol === 'ONVIF' ? '媒体配置查询' : '目录/能力查询' }}
              </a-button>
              <a-button size="small" type="primary" data-testid="lab-play-btn" :loading="busy === 'play:LIVE'" @click="startPlay()">
                <Play class="w-3.5 h-3.5 inline mr-1" />
                发起点播
              </a-button>
              <a-button size="small" :loading="busy === 'timeout'" @click="verifyFirstPacketTimeout">
                <Zap class="w-3.5 h-3.5 inline mr-1" />
                验证首包超时
              </a-button>
              <a-button
                v-if="activeSession"
                size="small"
                danger
                data-testid="lab-stop-session-btn"
                :loading="busy === `stop:${activeSession.sessionId}`"
                @click="stopActiveSession()"
              >
                <Square class="w-3.5 h-3.5 inline mr-1" />
                停播释放
              </a-button>
            </div>

            <!-- External manual step annotation (AC-54) -->
            <div class="flex items-center gap-2 pt-2 border-t border-[var(--ds-border)]">
              <a-select v-model:value="manualStepIntent" size="small" class="w-28 shrink-0">
                <a-select-option v-for="it in MANUAL_INTENTS" :key="it" :value="it">
                  {{ MANUAL_INTENT_LABELS[it] }}
                </a-select-option>
              </a-select>
              <a-input
                v-model:value="manualStepNote"
                size="small"
                placeholder="标注外部平台人工核对步骤（不保存平台凭据）"
                @press-enter="handleNoteManualStep"
              />
              <a-button size="small" :loading="busy === 'note'" @click="handleNoteManualStep">记录步骤</a-button>
            </div>
          </div>
        </div>

        <!-- Shared Bottom Timeline (Page Decision 07 & 08) -->
        <TimelinePanel
          :events="timelineItems"
          v-model:hide-heartbeat="activeTab.hideHeartbeat"
          v-model:follow-latest="activeTab.followLatest"
          v-model:keyword="activeTab.filterKeyword"
          @extract="handleExtract"
          @export="handleExportHistory"
        />
      </template>

      <!-- New Pair Modal -->
      <a-modal
        v-model:open="pairModalOpen"
        title="新建或快速配对调试会话"
        ok-text="进入调试"
        cancel-text="取消"
        :confirm-loading="busy === 'pair'"
        @ok="handleCreateLabTab"
      >
        <a-form layout="vertical">
          <a-form-item label="协议">
            <a-radio-group v-model:value="pairForm.protocol">
              <a-radio value="GB28181">GB28181</a-radio>
              <a-radio value="ONVIF">ONVIF</a-radio>
            </a-radio-group>
          </a-form-item>
          <a-form-item label="模拟设备">
            <a-select v-model:value="pairForm.deviceId" placeholder="选择设备">
              <a-select-option v-for="d in workspaceStore.devices" :key="deviceIdOf(d)" :value="deviceIdOf(d)">
                {{ deviceNameOf(d) }}
              </a-select-option>
            </a-select>
          </a-form-item>
          <a-form-item label="通道">
            <a-select v-model:value="pairForm.channelId" placeholder="选择通道">
              <a-select-option v-for="c in channelsOf(modalDevice)" :key="String(c.channelId)" :value="String(c.channelId)">
                {{ c.channelId }}
              </a-select-option>
            </a-select>
          </a-form-item>
          <a-form-item :label="`测试端（${peerRoleForProtocol(pairForm.protocol)}；留空将自动准备本地测试端并配对）`">
            <a-select v-model:value="pairForm.peerId" allow-clear placeholder="留空 = 创建或复用本地测试端并配对">
              <a-select-option v-for="p in modalPeers" :key="peerIdOf(p)" :value="peerIdOf(p)">
                {{ peerNameOf(p) }}（{{ isExternalPeer(p) ? '外部' : '本地' }} · {{ peerRoleOf(p) }}）
              </a-select-option>
            </a-select>
          </a-form-item>
        </a-form>
      </a-modal>

      <!-- Query Result Modal -->
      <a-modal v-model:open="queryOpen" title="协议查询结果" :footer="null" :width="640">
        <div v-if="queryResult" class="space-y-2 text-xs">
          <div class="ds-caption">
            {{ QUERY_LABELS[queryResult.type] || queryResult.type }} · 共 {{ queryResult.total }} 条
            · {{ queryResult.complete ? '完整' : '不完整' }}
          </div>
          <a-alert
            v-if="!queryResult.complete || queryResult.issue"
            type="error"
            show-icon
            :message="queryResult.issue?.message || '查询未完成或未收到对端有效业务响应'"
            :description="queryResult.issue?.next"
          />
          <a-alert
            v-else-if="queryResult.type === 'CATALOG' && (queryResult.total === 0 || !queryResult.entries?.length)"
            type="warning"
            show-icon
            message="目录返回 0 条，不能视为设备目录验证成功"
            description="请核对设备是否已绑定并注册到当前上级，以及该上级的通道授权配置。"
          />
          <a-alert
            v-else-if="queryResult.type === 'PRESETS' && (queryResult.total === 0 || !queryResult.entries?.length)"
            type="warning"
            show-icon
            message="预置位返回 0 条"
            description="未从设备读回任何已保存预置位；若刚执行保存，请核对编号与对端协议响应。"
          />
          <a-alert
            v-else-if="queryResult.type === 'RECORDINGS' && queryResult.entries?.some((e) => (e.segment as Record<string, unknown> | undefined)?.simulated === true)"
            type="warning"
            show-icon
            message="模拟录像索引（simulated=true）"
            description="当前为根据设备模拟存储时间窗生成的录像片段元数据，并非真实物理录像文件。"
          />
          <div v-if="!queryResult.entries?.length" class="ds-caption">对端未返回条目</div>
          <div
            v-for="(entry, idx) in queryResult.entries"
            :key="idx"
            class="p-2.5 rounded-lg bg-[var(--ds-canvas)] border border-[var(--ds-border)] space-y-1"
          >
            <div class="font-medium">{{ String(entry.name || '-') }}</div>
            <div v-if="entry.uri" class="ds-mono break-all text-[11px] text-[var(--ds-primary)]">URI: {{ entry.uri }}</div>
            <div v-if="entry.profileToken" class="ds-mono text-[11px]">profileToken: {{ entry.profileToken }}</div>
            <div v-if="Array.isArray(entry.fields) && entry.fields.length" class="flex flex-wrap gap-1.5">
              <a-tag v-for="(f, fi) in entry.fields as Array<{ key?: string; value?: string }>" :key="fi" class="m-0 ds-mono text-[11px]">
                {{ f.key }}={{ f.value }}
              </a-tag>
            </div>
            <div class="ds-mono break-all text-[11px] opacity-75">{{ JSON.stringify(entry) }}</div>
          </div>
        </div>
      </a-modal>

      <!-- Readonly Extract Modal (AC-52/53: observed facts vs assertion suggestions separated) -->
      <a-modal
        v-model:open="extractOpen"
        title="只读历史提取（供 Agent 转换为 Apifox 用例）"
        :footer="null"
        :width="680"
      >
        <div v-if="extractData" class="space-y-3 text-xs">
          <a-alert
            type="info"
            show-icon
            message="纯只读提取：未重发协议命令，未直接写入 Apifox；历史观测事实与断言建议严格分列。"
          />
          <div v-if="!extractData.steps?.length" class="ds-caption">
            该范围内暂无可提取的主动操作（{{ extractData.availability }}）
          </div>
          <div
            v-for="(step, idx) in extractData.steps"
            :key="idx"
            class="p-3 rounded-lg bg-[var(--ds-canvas)] border border-[var(--ds-border)] space-y-1.5"
          >
            <div class="font-semibold">{{ stepTitle(step, Number(idx)) }}</div>
            <div class="text-[var(--ds-text-secondary)]">实际观测（observed）：{{ JSON.stringify(step.observed) }}</div>
            <div class="text-[var(--ds-primary)]">断言建议（suggestions）：{{ JSON.stringify(step.suggestions) }}</div>
          </div>
        </div>
      </a-modal>
    </template>
  </div>
</template>
