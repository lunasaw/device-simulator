export type EntryMode = 'v2' | 'console' | 'manual';

export interface DS2Issue {
  code?: string;
  message?: string;
  field?: string;
  stage?: string;
  target?: DS2Target;
  hint?: string;
  [k: string]: unknown;
}

export interface DS2Target {
  kind: string;
  id?: string;
  sceneId?: string;
  deviceId?: string;
  channelId?: string;
  peerId?: string;
  bindingId?: string;
  labId?: string;
  sessionId?: string;
  taskId?: string;
  reportId?: string;
  name?: string;
  [k: string]: unknown;
}

export interface DS2Stage {
  name: string;
  state: 'SUCCEEDED' | 'FAILED' | 'TIMEOUT' | 'UNCONFIRMED' | 'NOT_STARTED' | 'SKIPPED' | 'RUNNING' | string;
  startedAt?: string;
  finishedAt?: string;
  durationMs?: number;
  message?: string;
  issue?: DS2Issue;
  [k: string]: unknown;
}

export interface DS2Change {
  path: string;
  before?: string;
  after?: string;
  [k: string]: unknown;
}

export interface DS2ErrorBody {
  code: string;
  message: string;
  category?: string;
  retryable?: boolean;
  issues?: DS2Issue[];
  currentRevision?: number;
  changes?: DS2Change[];
  diff?: Array<{ field: string; before?: unknown; after?: unknown; [k: string]: unknown }>;
  [k: string]: unknown;
}

export interface DS2Error {
  runId: string;
  requestId: string;
  at: string;
  effect: string;
  error: DS2ErrorBody;
}

export interface DS2Instance {
  instanceId: string;
  runId: string;
  version: string;
  contractVersion: string;
  startedAt: string;
  defaultSceneId: string;
  supportedActions: string[];
  historyFrom: string;
  requestRetentionSeconds: number;
  [k: string]: unknown;
}

export interface DS2Scene {
  sceneId: string;
  name: string;
  revision: number;
  autoStart: boolean;
  demo: boolean;
  state: string;
  deviceCount: number;
  peerCount: number;
  issue?: DS2Issue;
  templateId?: string;
  [k: string]: unknown;
}

export interface DS2WorkspaceAlert {
  id?: string;
  level?: string;
  code?: string;
  message: string;
  sceneId?: string;
  deviceId?: string;
  bindingId?: string;
  channelId?: string;
  port?: number;
  bindIp?: string;
  protocol?: string;
  ownerSceneId?: string;
  ownerDeviceId?: string;
  ownerName?: string;
  [k: string]: unknown;
}

export interface DS2Workspace {
  scene: DS2Scene;
  configured: number;
  running: number;
  offline: number;
  alerts: DS2WorkspaceAlert[];
  recentOperationIds: string[];
  activeStreams: number;
  [k: string]: unknown;
}

export interface DS2ChannelConfig {
  channelId?: string;
  code?: string;
  name?: string;
  source?: 'BUILTIN' | 'IPC' | string;
  access?: 'DIRECT' | 'ONVIF_RTSP' | string;
  sourceDeviceId?: string;
  sourceChannelId?: string;
  capabilities?: string[];
  [k: string]: unknown;
}

export interface DS2ChannelState {
  channelId: string;
  name?: string;
  code?: string;
  source: 'BUILTIN' | 'IPC' | string;
  online: boolean;
  capabilities: string[];
  activeStreams: number;
  recording: boolean;
  ptz?: Record<string, unknown>;
  issue?: DS2Issue;
  sourceStages?: DS2Stage[];
  generation?: number;
  sourceTarget?: DS2Target;
  lastFrameAt?: string;
  [k: string]: unknown;
}

export interface DS2UpperBindingConfig {
  bindingId?: string;
  peerId: string;
  aliasDeviceId?: string;
  credentialRef?: string;
  grants?: Array<{ channelId: string; aliasChannelId?: string; [k: string]: unknown }>;
  [k: string]: unknown;
}

export interface DS2UpperBindingStatus {
  bindingId: string;
  peerId: string;
  peerName?: string;
  state: string;
  heartbeat?: string;
  lastHeartbeatAt?: string;
  issue?: DS2Issue;
  [k: string]: unknown;
}

export interface DS2Binding extends DS2UpperBindingStatus {
  generation: number;
  gbId: string;
  heartbeat: string;
  lastAckAt?: string;
  upperGeneration?: number;
  leaseId?: string;
  expiresAt?: string;
  transport?: string;
  sharedChannels: { channelId: string; gbId?: string }[];
}

interface RegistrationMetadata {
  origin?: 'LOCAL_DEVICE' | 'LOCAL_LOWER' | 'EXTERNAL_PEER' | 'DYNAMIC_EXTERNAL';
  resolvedRole?: 'GB_DEVICE' | 'GB_LOWER';
  runId?: string;
  upperGeneration?: number;
  leaseId?: string;
}

export interface DS2GbAddress {
  ip: string;
  port: number;
}

export interface DS2RegistrationRef {
  target: {
    kind: 'PEER';
    id: string;
    sceneId: string;
    generation?: number;
    bindingId?: string;
    peerId?: string;
    protocol?: 'GB28181';
  };
  runId: string;
  upperGeneration: number;
  leaseId: string;
}

export interface DS2Registration extends RegistrationMetadata {
  state: DS2Binding;
  target: DS2Target;
  authenticated: boolean;
  deviceGbId?: string;
  upperPeerId?: string;
  remoteAddress?: DS2GbAddress;
  transport?: string;
  expiresAt?: string;
  lastHeartbeatAt?: string;
  alarmCount?: number;
  lastInteractionAt?: string;
  channelCount: number;
  catalogComplete?: boolean;
  catalogChannels?: { target: DS2Target; sharedCode?: string; name?: string; online?: boolean }[];
}

export interface DS2DeviceConfig {
  name: string;
  kind: 'IPC' | 'PTZ_DOME' | 'MOBILE' | 'NVR' | string;
  identity: Record<string, unknown>;
  network: Record<string, unknown>;
  protocols: string[];
  uppers: DS2UpperBindingConfig[];
  profiles: Array<'S' | 'T' | 'G' | 'M' | string>;
  channels: DS2ChannelConfig[];
  media: Record<string, unknown>;
  archive: Record<string, unknown>;
  clock: Record<string, unknown>;
  alarmRules: Array<Record<string, unknown>>;
  faultRules: Array<Record<string, unknown>>;
  track?: Record<string, unknown>;
  groupIds: string[];
  autoStart: boolean;
  onvifCredentialRef?: string;
  [k: string]: unknown;
}

export interface DS2DeviceStatus {
  deviceId?: string;
  sceneId?: string;
  power?: string;
  online?: boolean;
  onvifState?: string;
  uppers?: DS2UpperBindingStatus[];
  channels?: DS2ChannelState[];
  activeStreams?: number;
  activeFaults?: number;
  position?: { longitude?: number; latitude?: number; altitudeM?: number; pointIndex?: number; [k: string]: unknown };
  issue?: DS2Issue;
  [k: string]: unknown;
}

export interface DS2Device {
  deviceId?: string;
  sceneId?: string;
  saved: DS2DeviceConfig;
  active: DS2DeviceConfig;
  status: DS2DeviceStatus;
  revision: number;
  activeRevision: number;
  applyState: 'ACTIVE' | 'PENDING' | string;
  [k: string]: unknown;
}

export interface DS2Peer {
  peerId?: string;
  sceneId?: string;
  saved: Record<string, unknown>;
  active: Record<string, unknown>;
  status: Record<string, unknown>;
  revision: number;
  activeRevision: number;
  applyState: string;
  [k: string]: unknown;
}

export interface DS2Relation extends RegistrationMetadata {
  relationId: string;
  bindingId?: string;
  pair: {
    protocol?: string;
    initiator?: DS2Target;
    responder?: DS2Target;
    channelId?: string;
    [k: string]: unknown;
  };
  source: string;
  state: string;
  eligible: boolean;
  lastAt?: string;
  lastOperationId?: string;
  issue?: DS2Issue;
  [k: string]: unknown;
}

export interface DS2Lab extends RegistrationMetadata {
  labId: string;
  sceneId: string;
  viewId: string;
  pair: {
    protocol: string;
    initiator?: DS2Target;
    responder?: DS2Target;
    channelId?: string;
    managedRole?: 'GB_DEVICE' | 'GB_LOWER';
    leaseId?: string;
    profileToken?: string;
    [k: string]: unknown;
  };
  openedAt: string;
  sessionIds: string[];
  activeFaultIds: string[];
  captureIds: string[];
  closedAt?: string;
  previewIds?: string[];
  subscriptionIds?: string[];
  relationId?: string;
  bindingId?: string;
  externalView: Record<string, unknown> | string;
  externalViewUrl?: string;
  [k: string]: unknown;
}

export interface DS2StreamCounters {
  packets: number;
  bytes: number;
  kbps: number;
  decodedFrames?: number;
  levelDbfs?: number;
  firstPacketAt?: string;
  firstFrameAt?: string;
  lossPercent?: number;
  jitterMs?: number;
  [k: string]: unknown;
}

export interface DS2Session {
  runId: string;
  sessionId: string;
  operationId: string;
  sceneId: string;
  generation: number;
  labId?: string;
  target: DS2Target;
  type: string;
  peerId?: string;
  bindingId?: string;
  taskId?: string;
  state: string;
  stages: DS2Stage[];
  sender?: DS2StreamCounters;
  receiver?: DS2StreamCounters;
  reverseSender?: DS2StreamCounters;
  reverseReceiver?: DS2StreamCounters;
  stream?: string;
  startedAt: string;
  endedAt?: string;
  protocol?: string;
  transport?: string;
  ssrc?: string;
  issue?: DS2Issue;
  cleanup?: Record<string, unknown>;
  rate?: number;
  audio?: Record<string, unknown> | string;
  direction?: string;
  receiverObservation?: 'OBSERVED' | 'UNAVAILABLE' | 'NOT_APPLICABLE' | string;
  initiatedBy?: 'LOCAL_CONTROLLER' | 'EXTERNAL_INBOUND';
  mediaEngine?: 'BUILTIN' | 'ZLM';
  tcpMode?: 'TCP_PASSIVE' | 'TCP_ACTIVE';
  leaseId?: string;
  upperGeneration?: number;
  profileToken?: string;
  [k: string]: unknown;
}

export interface DS2Preview {
  previewId: string;
  viewId: string;
  source: Record<string, unknown>;
  expiresAt: string;
  state: string;
  mediaPath?: string;
  issue?: DS2Issue;
  labId?: string;
  [k: string]: unknown;
}

export interface DS2Capture {
  captureId: string;
  labId: string;
  viewId: string;
  state: string;
  startedAt: string;
  endedAt?: string;
  operationIds: string[];
  operationCount: number;
  [k: string]: unknown;
}

export interface DS2Extract {
  labId: string;
  range: Record<string, unknown>;
  availability: string;
  steps: Array<Record<string, unknown>>;
  missingIds: string[];
  evidence: Array<Record<string, unknown>>;
  [k: string]: unknown;
}

export interface DS2Task {
  taskId: string;
  sceneId: string;
  operationId: string;
  type: string;
  state: string;
  counts: Record<string, number>;
  startedAt?: string;
  endedAt?: string;
  pressure?: Record<string, unknown>;
  batch?: Record<string, unknown>;
  compatibility?: Record<string, unknown>;
  identityPolicy?: string;
  cleanup?: {
    local?: string;
    remote?: string;
    restored?: string;
    remaining?: Array<{ itemId?: string; target?: DS2Target; reason?: string; [k: string]: unknown }>;
    [k: string]: unknown;
  };
  reportId?: string;
  latest?: Record<string, unknown>;
  issue?: DS2Issue;
  [k: string]: unknown;
}

export interface DS2Report {
  reportId: string;
  sceneId: string;
  name: string;
  type: string;
  revision: number;
  favorite: boolean;
  baseline: boolean;
  createdAt: string;
  counts: Record<string, number>;
  conditions: Record<string, unknown>;
  sourceReportId?: string;
  taskId?: string;
  cleanup?: Record<string, unknown>;
  metrics?: Record<string, unknown>;
  [k: string]: unknown;
}

export interface DS2SettingsState {
  active: Record<string, unknown>;
  saved: Record<string, unknown>;
  revision: number;
  activeRevision: number;
  applyState: string;
  [k: string]: unknown;
}

export interface DS2Runtime {
  runId: string;
  sampleAt: string;
  resources: Record<string, unknown>;
  checks: Array<Record<string, unknown>>;
  services: Array<Record<string, unknown>>;
  [k: string]: unknown;
}

export interface DS2Plan {
  runId: string;
  planId: string;
  expiresAt: string;
  executable: boolean;
  action: string;
  targets: DS2Target[];
  sessions: Array<Record<string, unknown>>;
  changes: Array<Record<string, unknown>>;
  issues: DS2Issue[];
  warnings: Array<Record<string, unknown> | string>;
  requiresRestart: boolean;
  requiresConfirmation: boolean;
  allocations?: Array<Record<string, unknown>>;
  totalAllocations?: number;
  affected?: Record<string, unknown>;
  revisions?: Record<string, number>;
  [k: string]: unknown;
}

export interface DS2Receipt {
  runId: string;
  operationId: string;
  requestId: string;
  action: string;
  state: string;
  replayed: boolean;
  acceptedAt: string;
}

export interface DS2Operation {
  runId: string;
  operationId: string;
  requestId: string;
  action: string;
  state: string;
  effect: string;
  acceptedAt: string;
  finishedAt?: string;
  targets: DS2Target[];
  stages: DS2Stage[];
  results: Array<Record<string, unknown>>;
  issue?: DS2Issue;
  cleanup?: Record<string, unknown>;
  taskId?: string;
  sessionId?: string;
  labId?: string;
  reportId?: string;
  fileId?: string;
  sceneId?: string;
  viewId?: string;
  previewId?: string;
  captureId?: string;
  subscriptionId?: string;
  faultId?: string;
  alarmId?: string;
  deviceId?: string;
  peerId?: string;
  [k: string]: unknown;
}

export interface DS2Template {
  templateId: string;
  name: string;
  kind?: string;
  revision: number;
  builtIn: boolean;
  value: Record<string, unknown>;
  [k: string]: unknown;
}

export interface DS2Group {
  groupId: string;
  sceneId: string;
  revision: number;
  name: string;
  deviceIds: string[];
  [k: string]: unknown;
}

export interface DS2Backup {
  backupId: string;
  name: string;
  createdAt: string;
  formatVersion: string;
  sha256: string;
  revision: number;
  sizeBytes: number;
  objects: Record<string, unknown>;
  [k: string]: unknown;
}

export interface DS2ListResponse<T = Record<string, unknown>> {
  items: T[];
  total?: number;
  nextCursor?: string;
  [k: string]: unknown;
}

export interface DS2TimelineResponse {
  items: Array<Record<string, unknown>>;
  earliestSeq: number;
  lastSeq: number;
  nextAfter: number;
  history?: string;
  fromTime?: string;
  toTime?: string;
  [k: string]: unknown;
}
