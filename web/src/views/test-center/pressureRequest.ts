/**
 * Contract-aligned pressure test helpers for POST /sim/v2/scenes/{sceneId}/pressure (DS2StartPressureInput).
 * Pure module: no Vue reactivity or HTTP side effects.
 */

export type PressureDeviceSource = 'TEMPORARY' | 'EXISTING';
export type PressureIdentityPolicy = 'FIXED' | 'FRESH';
export type PressureRole = 'GB_DEVICE' | 'GB_LOWER' | 'GB_UPPER' | 'ONVIF_CLIENT' | 'ONVIF_DEVICE';
export type PressureProtocol = 'GB28181' | 'ONVIF';
export type PressureLoadMode = 'ACTIVE' | 'PASSIVE';
export type PressureGbVersion = '2011' | '2016' | '2022';
export type PressureOnvifProfile = 'S' | 'T' | 'G' | 'M';
export type PressureSelectionMode = 'DEVICE' | 'GROUP';

export interface PressureFormState {
  source: PressureDeviceSource;
  identityPolicy: PressureIdentityPolicy;
  role: PressureRole;
  peerId: string;
  lowerId: string;
  version: PressureGbVersion;
  profiles: PressureOnvifProfile[];
  loadMode: PressureLoadMode;
  action: string;
  // TEMPORARY generation
  templateId: string;
  passiveIp?: string;
  count: number;
  startGbId: string;
  increment: number;
  prefix: string;
  seed: string;
  // EXISTING selection
  selectionMode: PressureSelectionMode;
  selectedDeviceIds: string[];
  selectedGroupIds: string[];
  // Load params
  ratePerSecond: number;
  concurrency: number;
  durationSeconds: number;
}

export interface PeerOption {
  peerId: string;
  name: string;
  role: string;
  source: string;
  state: string;
}

export interface DeviceOption {
  deviceId: string;
  name: string;
  kind: string;
  power: string;
}

export interface GroupOption {
  groupId: string;
  name: string;
  deviceIds: string[];
}

export interface TemplateOption {
  templateId: string;
  name: string;
  kind: string;
  channelCount?: number;
}

export interface PressureFormIssue {
  code:
    | 'META_LOADING'
    | 'META_UNAVAILABLE'
    | 'NO_COMPATIBLE_PEER'
    | 'NO_PEER_SELECTED'
    | 'NO_LOWER_PEER'
    | 'NO_TEMPLATE'
    | 'NO_SELECTION'
    | 'INVALID_PASSIVE_IP'
    | 'INVALID_COUNT'
    | 'INVALID_START_GB_ID'
    | 'INVALID_INCREMENT'
    | 'INVALID_PREFIX'
    | 'INVALID_SEED'
    | 'INVALID_LOAD_MODE'
    | 'NO_ACTION'
    | 'INVALID_LOAD_PARAMS';
  type: 'info' | 'warning' | 'error';
  title: string;
  description: string;
}

const ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9_.:-]*$/;
const GB_ID_PATTERN = /^[0-9]{20}$/;

const GB_DEVICE_ACTIONS = ['REGISTER', 'HEARTBEAT', 'POSITION', 'ALARM', 'RECONNECT'];
const GB_UPPER_ACTIONS = ['QUERY', 'LIVE', 'STOP'];
const ONVIF_CLIENT_ACTIONS = ['ACCESS', 'QUERY', 'LIVE', 'STOP'];

export const ACTION_LABELS: Record<string, string> = {
  REGISTER: '注册（REGISTER）',
  HEARTBEAT: '心跳（HEARTBEAT）',
  POSITION: '位置上报（POSITION）',
  ALARM: '报警上报（ALARM）',
  RECONNECT: '断线重连（RECONNECT）',
  ACCESS: '协议访问（ACCESS）',
  QUERY: '查询（QUERY）',
  LIVE: '点播（LIVE）',
  STOP: '停播（STOP）',
};

export const ROLE_LABELS: Record<PressureRole, string> = {
  GB_DEVICE: '模拟国标设备（GB_DEVICE）',
  GB_LOWER: '模拟国标下级（GB_LOWER）',
  GB_UPPER: '本地国标上级并发点播（GB_UPPER）',
  ONVIF_CLIENT: '本地 ONVIF 客户端（ONVIF_CLIENT）',
  ONVIF_DEVICE: 'ONVIF 被动接入模式（ONVIF_DEVICE）',
};

export function isListenerAddress(ip: string): boolean {
  const parts = ip.split('.');
  if (parts.length !== 4 || parts.some((v) => !/^(0|[1-9]\d{0,2})$/.test(v) || Number(v) > 255)) return false;
  const [a, b] = parts.map(Number);
  return ip === '127.0.0.1' || a === 10 || (a === 192 && b === 168) || (a === 172 && b >= 16 && b <= 31);
}

export function protocolForRole(role: PressureRole): PressureProtocol {
  return role === 'ONVIF_CLIENT' || role === 'ONVIF_DEVICE' ? 'ONVIF' : 'GB28181';
}

export function allowedLoadModes(role: PressureRole): PressureLoadMode[] {
  switch (role) {
    case 'GB_DEVICE':
    case 'GB_LOWER':
      return ['ACTIVE', 'PASSIVE'];
    case 'GB_UPPER':
    case 'ONVIF_CLIENT':
      return ['ACTIVE'];
    case 'ONVIF_DEVICE':
      return ['PASSIVE'];
  }
}

export function allowedLoadActions(role: PressureRole): string[] {
  switch (role) {
    case 'GB_DEVICE':
    case 'GB_LOWER':
      return GB_DEVICE_ACTIONS;
    case 'GB_UPPER':
      return GB_UPPER_ACTIONS;
    case 'ONVIF_CLIENT':
      return ONVIF_CLIENT_ACTIONS;
    case 'ONVIF_DEVICE':
      return [];
  }
}

/** Keeps loadMode and action legal whenever the user switches protocol role. */
export function syncLoadForRole(role: PressureRole, currentMode: PressureLoadMode, currentAction: string): {
  loadMode: PressureLoadMode;
  action: string;
} {
  const modes = allowedLoadModes(role);
  const loadMode = modes.includes(currentMode) ? currentMode : modes[0];
  const actions = allowedLoadActions(role);
  const action = loadMode === 'ACTIVE' ? (actions.includes(currentAction) ? currentAction : actions[0] || '') : '';
  return { loadMode, action };
}

/**
 * Normalizes peers from either OpenAPI flat DS2PeerState or Java PeerService's wrapped { saved, active, status } view.
 */
export function normalizePeerOption(raw: unknown): PeerOption | null {
  if (!raw || typeof raw !== 'object') return null;
  const r = raw as Record<string, any>;
  const status = (r.status && typeof r.status === 'object' ? r.status : {}) as Record<string, any>;
  const active = (r.active && typeof r.active === 'object' ? r.active : {}) as Record<string, any>;
  const saved = (r.saved && typeof r.saved === 'object' ? r.saved : {}) as Record<string, any>;
  const peerId = String(status.peerId || r.peerId || '').trim();
  if (!peerId) return null;
  return {
    peerId,
    name: String(status.name || active.name || saved.name || r.name || peerId),
    role: String(status.role || active.role || saved.role || r.role || ''),
    source: String(status.source || active.source || saved.source || r.source || 'LOCAL'),
    state: String(status.state || r.state || ''),
  };
}

/**
 * Normalizes devices from either OpenAPI flat DS2DeviceState or Java DeviceService's wrapped { saved, active, status } view.
 */
export function normalizeDeviceOption(raw: unknown): DeviceOption | null {
  if (!raw || typeof raw !== 'object') return null;
  const r = raw as Record<string, any>;
  const status = (r.status && typeof r.status === 'object' ? r.status : {}) as Record<string, any>;
  const active = (r.active && typeof r.active === 'object' ? r.active : {}) as Record<string, any>;
  const saved = (r.saved && typeof r.saved === 'object' ? r.saved : {}) as Record<string, any>;
  const deviceId = String(status.deviceId || r.deviceId || '').trim();
  if (!deviceId) return null;
  return {
    deviceId,
    name: String(status.name || active.name || saved.name || r.name || deviceId),
    kind: String(status.kind || active.kind || saved.kind || r.kind || 'IPC'),
    power: String(status.power || r.power || ''),
  };
}

export function normalizeGroupOption(raw: unknown): GroupOption | null {
  if (!raw || typeof raw !== 'object') return null;
  const r = raw as Record<string, any>;
  const groupId = String(r.groupId || '').trim();
  if (!groupId) return null;
  const deviceIds = Array.isArray(r.deviceIds) ? r.deviceIds.map((id) => String(id)).filter(Boolean) : [];
  return {
    groupId,
    name: String(r.name || groupId),
    deviceIds,
  };
}

/** Filters to DEVICE templates across both Java TemplateService (value.type) and mock templates (kind). */
export function normalizeDeviceTemplateOption(raw: unknown): TemplateOption | null {
  if (!raw || typeof raw !== 'object') return null;
  const r = raw as Record<string, any>;
  const value = (r.value && typeof r.value === 'object' ? r.value : {}) as Record<string, any>;
  const tplType = String(value.type || r.kind || '').trim();
  if (tplType && tplType !== 'DEVICE') return null;
  const templateId = String(r.templateId || '').trim();
  if (!templateId) return null;
  const channelCount =
    typeof value.channelCount === 'number'
      ? value.channelCount
      : Array.isArray(value.defaults?.channels)
        ? value.defaults.channels.length
        : undefined;
  return {
    templateId,
    name: String(r.name || templateId),
    kind: String(value.kind || 'IPC'),
    channelCount,
  };
}

export function targetPeerRoleFor(role: PressureRole): string {
  return protocolForRole(role) === 'ONVIF' ? 'ONVIF_CLIENT' : 'GB_UPPER';
}

export function compatibleTargetPeers(role: PressureRole, peers: PeerOption[]): PeerOption[] {
  const wanted = targetPeerRoleFor(role);
  return peers.filter((p) => {
    if (p.role !== wanted) return false;
    if (role === 'ONVIF_DEVICE') return p.source === 'EXTERNAL';
    return !['GB_UPPER', 'ONVIF_CLIENT'].includes(role) || p.source === 'LOCAL';
  });
}

export function compatibleLowerPeers(peers: PeerOption[]): PeerOption[] {
  return peers.filter((p) => p.role === 'GB_LOWER' && p.source === 'LOCAL');
}

export function createDefaultPressureForm(): PressureFormState {
  return {
    source: 'TEMPORARY',
    identityPolicy: 'FIXED',
    role: 'GB_DEVICE',
    peerId: '',
    lowerId: '',
    version: '2016',
    profiles: ['S'],
    loadMode: 'ACTIVE',
    action: 'REGISTER',
    templateId: '',
    count: 16,
    startGbId: '34020000001320010001',
    increment: 1,
    prefix: 'PRESS',
    seed: 'pressure-default',
    selectionMode: 'DEVICE',
    selectedDeviceIds: [],
    selectedGroupIds: [],
    ratePerSecond: 10,
    concurrency: 16,
    durationSeconds: 30,
  };
}

export function resolvePressureFormIssue(
  form: PressureFormState,
  meta: {
    loading: boolean;
    error: string | null;
    peers: PeerOption[];
    devices: DeviceOption[];
    groups: GroupOption[];
    templates: TemplateOption[];
  },
): PressureFormIssue | null {
  if (meta.error) {
    return {
      code: 'META_UNAVAILABLE',
      type: 'error',
      title: '压测所需元数据加载失败',
      description: `${meta.error}。请点击“刷新选项”重试。`,
    };
  }
  if (meta.loading) {
    return {
      code: 'META_LOADING',
      type: 'info',
      title: '正在加载测试端、设备与模板选项',
      description: '选项就绪后再校验预览条件。',
    };
  }

  const targetPeers = compatibleTargetPeers(form.role, meta.peers);
  if (targetPeers.length === 0) {
    const wanted = targetPeerRoleFor(form.role);
    return {
      code: 'NO_COMPATIBLE_PEER',
      type: 'warning',
      title: `当前场景缺少可用的 ${wanted} 测试端`,
      description: `当前角色 ${form.role} 需要先在“测试端”页面创建 ${wanted} 测试端，再回来刷新选项并预览。`,
    };
  }
  if (!form.peerId || !targetPeers.some((p) => p.peerId === form.peerId)) {
    return {
      code: 'NO_PEER_SELECTED',
      type: 'warning',
      title: '请选择目标测试端',
      description: `请从当前场景的 ${targetPeerRoleFor(form.role)} 测试端中选择一个目标。`,
    };
  }

  if (form.role === 'GB_LOWER') {
    const lowers = compatibleLowerPeers(meta.peers);
    if (lowers.length === 0 || !form.lowerId || !lowers.some((p) => p.peerId === form.lowerId)) {
      return {
        code: 'NO_LOWER_PEER',
        type: 'warning',
        title: lowers.length === 0 ? '当前场景缺少 GB_LOWER 模拟下级' : '请选择模拟国标下级（lowerId）',
        description: '模拟国标下级压测需要同时指定目标上级（peerId）和模拟下级（lowerId）。',
      };
    }
  }

  if (form.source === 'TEMPORARY') {
    if (!form.templateId || !meta.templates.some((t) => t.templateId === form.templateId)) {
      return {
        code: 'NO_TEMPLATE',
        type: 'warning',
        title: meta.templates.length === 0 ? '当前实例没有可用的设备模板' : '请选择临时设备模板',
        description: '临时生成必须指定一个 DEVICE 类型模板（population.templateId）。',
      };
    }
    if (!Number.isInteger(form.count) || form.count < 1) {
      return {
        code: 'INVALID_COUNT',
        type: 'warning',
        title: '设备数量必须为正整数',
        description: '请输入大于等于 1 的整数设备数量。',
      };
    }
    const ip = form.passiveIp?.trim();
    if (form.role === 'ONVIF_DEVICE' && ip && !isListenerAddress(ip)) {
      return {
        code: 'INVALID_PASSIVE_IP', type: 'warning',
        title: '请选择本机内网或回环 IPv4 地址',
        description: '监听地址和通告地址必须相同，设备启动时将核对部署范围。',
      };
    }
    const startGb = form.startGbId.trim();
    if (protocolForRole(form.role) === 'GB28181' && !GB_ID_PATTERN.test(startGb)) {
      return {
        code: 'INVALID_START_GB_ID',
        type: 'warning',
        title: '起始国标编码格式无效',
        description: '国标压测需要填写 20 位数字作为起始编码。',
      };
    }
    if (!Number.isInteger(form.increment) || form.increment < 1) {
      return {
        code: 'INVALID_INCREMENT',
        type: 'warning',
        title: '递增步长必须为正整数',
        description: '请输入大于等于 1 的整数递增步长。',
      };
    }
    if (!form.prefix.trim()) {
      return {
        code: 'INVALID_PREFIX',
        type: 'warning',
        title: '请填写设备名称前缀',
        description: '临时生成规则要求非空前缀（generation.rule.prefix）。',
      };
    }
    const seed = form.seed.trim();
    if (!seed || !ID_PATTERN.test(seed)) {
      return {
        code: 'INVALID_SEED',
        type: 'warning',
        title: '身份种子格式无效',
        description: '身份种子须以字母或数字开头，仅允许字母、数字及 _ . : -（generation.rule.seed）。',
      };
    }
  } else {
    if (form.selectionMode === 'DEVICE') {
      const validIds = form.selectedDeviceIds.filter((id) => meta.devices.some((d) => d.deviceId === id));
      if (validIds.length === 0) {
        return {
          code: 'NO_SELECTION',
          type: 'warning',
          title: '请选择至少一台要复用的设备',
          description: '“复用已有设备”需要显式指定设备（selection.deviceIds）。',
        };
      }
    } else {
      const validGroupIds = form.selectedGroupIds.filter((id) => meta.groups.some((g) => g.groupId === id));
      if (validGroupIds.length === 0) {
        return {
          code: 'NO_SELECTION',
          type: 'warning',
          title: '请选择至少一个要复用的设备分组',
          description: '“按分组选择”需要显式指定分组（selection.groupIds）。',
        };
      }
    }
  }

  if (!allowedLoadModes(form.role).includes(form.loadMode)) {
    return {
      code: 'INVALID_LOAD_MODE',
      type: 'warning',
      title: `角色 ${form.role} 不支持 ${form.loadMode} 负载模式`,
      description: `允许模式：${allowedLoadModes(form.role).join(' / ')}。`,
    };
  }
  if (!Number.isInteger(form.durationSeconds) || form.durationSeconds < 1) {
    return {
      code: 'INVALID_LOAD_PARAMS',
      type: 'warning',
      title: '持续时长必须为正整数',
      description: '请输入大于等于 1 秒的持续/观察时长。',
    };
  }
  if (form.loadMode === 'ACTIVE') {
    if (!allowedLoadActions(form.role).includes(form.action)) {
      return {
        code: 'NO_ACTION',
        type: 'warning',
        title: '请选择负载动作',
        description: `角色 ${form.role} 主动压测需选择动作：${allowedLoadActions(form.role).join(' / ')}。`,
      };
    }
    if (
      !Number.isInteger(form.concurrency) ||
      form.concurrency < 1 ||
      !Number.isInteger(form.ratePerSecond) ||
      form.ratePerSecond < 1
    ) {
      return {
        code: 'INVALID_LOAD_PARAMS',
        type: 'warning',
        title: '速率和并发量必须为正整数',
        description: '主动压测要求 concurrency 和 ratePerSecond 均为大于等于 1 的整数。',
      };
    }
  }

  return null;
}

/**
 * Builds a strict DS2StartPressureInput JSON object conforming to docs/contracts/product-v1/openapi.json.
 * Every branch omits fields forbidden by `additionalProperties: false`.
 */
export function buildPressureInput(form: PressureFormState): { pressure: Record<string, unknown> } {
  const protocol = protocolForRole(form.role);
  const devices: Record<string, unknown> =
    form.source === 'TEMPORARY'
      ? (() => {
          const rule: Record<string, unknown> = {
            increment: form.increment,
            prefix: form.prefix.trim(),
            seed: form.seed.trim(),
          };
          const startGb = form.startGbId.trim();
          if (startGb && protocol === 'GB28181') rule.startGbId = startGb;
          const population: Record<string, unknown> = { templateId: form.templateId, count: form.count };
          const ip = form.passiveIp?.trim();
          if (form.role === 'ONVIF_DEVICE' && ip) {
            population.overrides = { network: { mode: 'SHARED_IP', bindIp: ip, advertisedIp: ip } };
          }
          return {
            source: 'TEMPORARY',
            identityPolicy: form.identityPolicy,
            generation: {
              rule,
              populations: [population],
            },
          };
        })()
      : {
          source: 'EXISTING',
          selection:
            form.selectionMode === 'GROUP'
              ? { groupIds: [...form.selectedGroupIds] }
              : { deviceIds: [...form.selectedDeviceIds] },
        };

  const load: Record<string, unknown> =
    form.loadMode === 'PASSIVE'
      ? { mode: 'PASSIVE', durationSeconds: form.durationSeconds }
      : {
          mode: 'ACTIVE',
          action: form.action,
          concurrency: form.concurrency,
          ratePerSecond: form.ratePerSecond,
          durationSeconds: form.durationSeconds,
        };

  const pressure: Record<string, unknown> = {
    devices,
    peerId: form.peerId,
    protocol,
    role: form.role,
    load,
  };

  if (form.role === 'GB_LOWER') {
    pressure.lowerId = form.lowerId;
  }
  if (protocol === 'GB28181' && form.version) {
    pressure.version = form.version;
  }
  if (protocol === 'ONVIF' && form.profiles.length > 0) {
    pressure.profiles = [...form.profiles];
  }

  return { pressure };
}
