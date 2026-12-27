<script setup lang="ts">
import {
  Bell,
  Copy,
  FlaskConical,
  Maximize2,
  Minimize2,
  Pause,
  Play,
  Plus,
  Power,
  Settings2,
  ShieldAlert,
  Square,
  Trash2,
  WifiOff,
} from 'lucide-vue-next';
import { computed, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { message } from 'ant-design-vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import type { DS2ChannelState, DS2Device, DS2DeviceStatus, DS2ListResponse, DS2Peer, DS2Plan, DS2Template } from '@/api/types';
import ApplyTemplateModal from '@/components/ApplyTemplateModal.vue';
import DeviceConfigDrawer from '@/components/DeviceConfigDrawer.vue';
import DeviceCreateDrawer from '@/components/DeviceCreateDrawer.vue';
import PlanConfirmModal from '@/components/PlanConfirmModal.vue';
import PreviewPlayer from '@/components/PreviewPlayer.vue';
import PtzControlPanel from '@/components/PtzControlPanel.vue';
import TemplateManagerDrawer from '@/components/TemplateManagerDrawer.vue';
import {
  describeTemplateError,
  requireTemplateSucceeded,
} from '@/components/templateContract';
import { deviceSupportsTrack } from '@/components/deviceConfigContract';
import { useSceneRequirement } from '@/composables/useSceneRequirement';
import { useSceneStore } from '@/stores/scene';
import { bindingFor, deviceIdOf, isDeviceOn, registrationFeedback } from '@/views/lab/labContract';
import { loadLabPeers } from '@/views/lab/labData';
import { readAll, unavailable } from '@/views/peers/peerOperations';
import { deviceLabQuery, registrationTargets } from './registration';

const route = useRoute();
const router = useRouter();
const sceneStore = useSceneStore();
const devices = ref<Array<{ status: DS2DeviceStatus; item?: DS2Device; deviceId: string; name: string; kind: string }>>([]);
const selectedDevice = ref<DS2Device | null>(null);

const sceneId = computed(() => sceneStore.currentSceneId);
const sceneBlocker = useSceneRequirement();
const selectedDeviceId = ref('');
const selectedChannelId = ref('');
const peers = ref<DS2Peer[]>([]);
const activeFaults = ref<Array<Record<string, unknown>>>([]);
const recentRecords = ref<Array<{ at: string; channelId: string; summary: string }>>([]);

const createOpen = ref(false);
const configOpen = ref(false);
const deviceTplOpen = ref(false);
const applyTplOpen = ref(false);
const applyTplTarget = ref<DS2Template | null>(null);

// Page Decision 18: NVR Multi-channel split (1 / 4 / 9), pagination, double-click zoom & restore
const nvrSplit = ref<1 | 4 | 9>(1);
const nvrPage = ref(1);
const zoomedChannelId = ref<string | null>(null);

const planOpen = ref(false);
const planTitle = ref('确认操作');
const planConfirmWord = ref<'DELETE' | 'RESET' | 'RESTORE' | ''>('');
const planObj = ref<DS2Plan | null>(null);
const planExec = ref<(() => Promise<void>) | null>(null);
const planLoading = ref(false);

function devicePowerTag(d: { status: DS2DeviceStatus } | null | undefined): { color: string; label: string } {
  const power = d?.status?.power;
  switch (power) {
    case 'ON':
    case 'RUNNING':
      return { color: 'green', label: '运行中' };
    case 'STARTING':
      return { color: 'processing', label: '启动中' };
    case 'STOPPING':
      return { color: 'orange', label: '关机中' };
    case 'LOST':
      return { color: 'gold', label: '失联' };
    case 'FAILED':
      return { color: 'red', label: '异常' };
    default:
      return { color: 'default', label: '已关机' };
  }
}

const selectedDeviceKey = computed(() => deviceIdOf(selectedDevice.value));
const registering = ref(false);
const preferredUpper = ref<string>();
const targets = computed(() => registrationTargets(sceneId.value, selectedDevice.value, peers.value));
const activeUpper = computed(() => targets.value.length === 1 ? targets.value[0]
  : targets.value.find(t => t.peerId === preferredUpper.value));
const registrationText = computed(() => {
  switch (activeUpper.value?.state) {
    case 'REGISTERED': return '已注册';
    case 'RECONNECTING': return '重连中';
    case 'REJECTED': return '注册被拒绝';
    default: return '未注册';
  }
});
const registrationHint = computed(() => {
  const device = selectedDevice.value;
  if (!device?.active.uppers?.length) return '请在设备配置中绑定国标上级';
  if (!isDeviceOn(device)) return '请先启动设备';
  if (device.status.gb !== 'READY' || device.status.network !== 'UP') return '请检查设备网络和国标服务状态';
  if (!targets.value.length) return '未找到生效的上级绑定，请检查设备配置';
  return activeUpper.value ? '' : '请选择要注册的上级';
});

const isNvr = computed(() => selectedDevice.value?.saved.kind === 'NVR');
const allChannels = computed<DS2ChannelState[]>(() => selectedDevice.value?.status.channels || []);

const nvrTotalPages = computed(() => Math.max(1, Math.ceil(allChannels.value.length / nvrSplit.value)));

const visibleChannels = computed(() => {
  if (!isNvr.value) return allChannels.value;
  if (zoomedChannelId.value) {
    const z = allChannels.value.find((c) => c.channelId === zoomedChannelId.value);
    if (z) return [z];
  }
  const start = (nvrPage.value - 1) * nvrSplit.value;
  return allChannels.value.slice(start, start + nvrSplit.value);
});

// Page Decision 18 prototype guard: after manual page flip, if previously selected channel is no longer on current page, lock channel controls!
const selectedChannelOnCurrentPage = computed(() => {
  if (!isNvr.value) return Boolean(selectedChannelId.value);
  return visibleChannels.value.some((c) => c.channelId === selectedChannelId.value);
});

const selectedChannel = computed<DS2ChannelState | null>(() => {
  if (!selectedChannelOnCurrentPage.value) return null;
  return allChannels.value.find((c) => c.channelId === selectedChannelId.value) || null;
});

const hasPtzCapability = computed(() => {
  if (selectedDevice.value?.saved.kind === 'PTZ_DOME') return true;
  return Boolean(selectedChannel.value?.capabilities?.includes('PTZ'));
});

const hasPositionCapability = computed(() => deviceSupportsTrack(selectedDevice.value));
const trackBusy = ref(false);
const hasSavedTrack = computed(() =>
  Boolean(
    (selectedDevice.value?.saved as Record<string, unknown> | undefined)?.track ||
      (selectedDevice.value?.active as Record<string, unknown> | undefined)?.track,
  ),
);
const trajectoryInfo = computed(
  () => (selectedDevice.value?.status.trajectory as Record<string, unknown> | undefined) || {},
);
const trajectoryState = computed(() => String(trajectoryInfo.value.state || 'STOPPED'));
const trajectoryMode = computed(() => {
  const activeTrack = (selectedDevice.value?.active as Record<string, unknown> | undefined)?.track as
    | Record<string, unknown>
    | undefined;
  return String(trajectoryInfo.value.mode || activeTrack?.mode || 'FIXED');
});

// Normalize real Java ptz.pose.{panDeg,tiltDeg,zoom} without modifying parallel PtzControlPanel.vue.
const normalizedPtzState = computed<Record<string, unknown> | undefined>(() => {
  const raw = selectedChannel.value?.ptz;
  if (!raw || typeof raw !== 'object') return undefined;
  const pose = (raw.pose && typeof raw.pose === 'object' ? raw.pose : null) as Record<string, unknown> | null;
  if (!pose) return raw;
  return {
    ...raw,
    pan: pose.panDeg ?? raw.pan ?? 0,
    tilt: pose.tiltDeg ?? raw.tilt ?? 0,
    zoom: pose.zoom ?? raw.zoom ?? 1,
  };
});

const visibleActiveFaults = computed(() =>
  activeFaults.value.filter((f) => !f.state || f.state === 'ACTIVE'),
);

function isIpcChannelSource(source: unknown): boolean {
  if (typeof source === 'string') return source === 'IPC';
  if (source && typeof source === 'object') return (source as Record<string, unknown>).type === 'IPC';
  return false;
}

function readFaultType(f: Record<string, unknown>): string {
  const rule = (f.rule && typeof f.rule === 'object' ? f.rule : null) as Record<string, unknown> | null;
  return String(rule?.type || f.type || 'FAULT');
}

function readFaultScope(f: Record<string, unknown>): string {
  const target = (f.target && typeof f.target === 'object' ? f.target : null) as Record<string, unknown> | null;
  return String(target?.scope || f.scope || 'DEVICE');
}

const entryHint = ref('');
const queryText = (key: string) => typeof route.query[key] === 'string' ? route.query[key] : '';
let loadedScene = '';

let selection = 0;
let refreshId = 0;
async function selectDevice(id: string, channelId = '') {
  const sid = sceneId.value;
  const request = ++selection;
  const row = devices.value.find(d => d.deviceId === id);
  selectedDeviceId.value = id;
  entryHint.value = '';
  if (selectedDeviceKey.value !== id || !row) selectedDevice.value = null;
  if (!row) {
    if (id) entryHint.value = '指定设备不存在，请重新选择';
    return;
  }
  try {
    // Only fetch configuration for the selected status, even in large scenes.
    const device = row.item || await ds2Api.device<DS2Device>({ pathParams: { sceneId: sid, deviceId: id } });
    if (request !== selection || sid !== sceneId.value) return;
    if (!device?.active || !device.saved || deviceIdOf(device) !== id || (device.status.sceneId && device.status.sceneId !== sid))
      throw new Error('设备身份或场景不符');
    selectedDevice.value = device;
    selectedChannelId.value = '';
    if (channelId) {
      if (allChannels.value.some(c => c.channelId === channelId)) selectChannelFromTree(id, channelId);
      else entryHint.value = '指定通道不存在，请重新选择';
    }
    await loadDeviceFaults(id);
  } catch {
    if (request !== selection || sid !== sceneId.value) return;
    selectedDevice.value = null;
    entryHint.value = '无法读取指定设备配置，请重新选择设备';
  }
}

function readRouteSelection() {
  const channelId = queryText('channelId');
  const onlyDevice = devices.value.length === 1 && !channelId ? devices.value.at(0) : undefined;
  const id = queryText('deviceId') || onlyDevice?.deviceId || '';
  return selectDevice(id, channelId);
}

async function refreshScene() {
  const sid = sceneId.value;
  if (!sid) return;
  const ticket = ++refreshId;
  const pathParams = { sceneId: sid };
  try {
    const [rows, upperRows] = await Promise.all([
      readAll<DS2Device | DS2DeviceStatus>('devices', { pathParams }),
      loadLabPeers(sid).catch(() => []),
    ]);
    if (sid !== sceneId.value || ticket !== refreshId) return;
    peers.value = upperRows;
    devices.value = rows.map(row => {
      const item = row.saved && row.status ? row as DS2Device : undefined;
      const status = item?.status || row as DS2DeviceStatus;
      const deviceId = String(status.deviceId || item?.deviceId || '');
      return { item, status, deviceId, name: item?.saved.name || String(status.name || deviceId),
        kind: item?.saved.kind || String(status.kind || '') };
    }).filter(d => d.deviceId && (!d.status.sceneId || d.status.sceneId === sid));
    if (loadedScene !== sid) {
      loadedScene = sid;
      await readRouteSelection();
    } else await selectDevice(selectedDeviceId.value, selectedChannelId.value);
  } catch {
    if (sid === sceneId.value && ticket === refreshId) entryHint.value = '设备列表读取失败，请刷新';
  }
}

async function loadDeviceFaults(deviceId: string) {
  const sid = sceneId.value;
  const res = await ds2Api
    .faults<DS2ListResponse<Record<string, unknown>>>({ pathParams: { sceneId: sid, deviceId } })
    .catch(() => ({ items: [] }));
  if (sid === sceneId.value && selectedDeviceKey.value === deviceId) activeFaults.value = res.items || [];
}

onMounted(refreshScene);
// The TCP client can recover without a page action. Only read the selected device,
// leaving the preview, the selected channel and any open configuration draft intact.
watch([sceneId, selectedDeviceKey, () => activeUpper.value?.peerId], ([sid, id, peer], _, cleanup) => {
  if (!sid || !id || !peer) return;
  let pending = false;
  let stopped = false;
  const timer = setInterval(async () => {
    if (pending || registering.value || document.visibilityState === 'hidden') return;
    const current = selectedDevice.value;
    if (!current) return;
    const request = selection;
    pending = true;
    try {
      const next = await ds2Api.device<DS2Device>({ pathParams: { sceneId: sid, deviceId: id } });
      if (stopped || registering.value || request !== selection || current !== selectedDevice.value ||
        deviceIdOf(next) !== id || (next.status.sceneId && next.status.sceneId !== sid)) return;
      if (next.activeRevision === current.activeRevision) current.status = next.status;
    } catch {
      // Keep the last confirmed status across transient read failures.
    } finally {
      pending = false;
    }
  }, 5000);
  cleanup(() => {
    stopped = true;
    clearInterval(timer);
  });
});
watch(() => [route.query.deviceId, route.query.channelId], () => {
  if (route.path === '/devices' && loadedScene === sceneId.value) readRouteSelection();
});
watch(sceneId, () => {
  loadedScene = '';
  selection++;
  selectedDevice.value = null;
  selectedDeviceId.value = '';
  devices.value = [];
  peers.value = [];
  configOpen.value = false;
  refreshScene();
});

watch(selectedDeviceKey, () => {
  preferredUpper.value = undefined;
  nvrSplit.value = 1;
  nvrPage.value = 1;
  zoomedChannelId.value = null;
  selectedChannelId.value = '';
  activeFaults.value = [];
  entryHint.value = '';
}, { flush: 'sync' });

function enterDeviceLab() {
  const deviceId = selectedDeviceKey.value;
  if (!deviceId || !selectedDevice.value) return;
  const sameDevice = !queryText('deviceId') || queryText('deviceId') === deviceId;
  const query = deviceLabQuery(sceneId.value, selectedDevice.value, activeUpper.value, {
    channelId: selectedChannel.value?.channelId,
    peerId: sameDevice ? queryText('peerId') || queryText('controllerPeerId') : undefined,
    protocol: sameDevice ? queryText('protocol') : undefined,
    role: sameDevice ? queryText('role') : undefined,
  });
  router.push({ path: '/lab', query });
}

async function registerCurrentDevice() {
  const upper = activeUpper.value;
  const deviceId = selectedDeviceKey.value;
  const scene = sceneId.value;
  if (registering.value || registrationHint.value || !upper || !deviceId) return;
  registering.value = true;
  try {
    const reason = await unavailable('registration', {
      sceneId: scene, deviceId, protocol: 'GB28181', role: 'GB_DEVICE', source: 'LOCAL', peerId: upper.peerId,
    });
    if (sceneId.value !== scene || selectedDeviceKey.value !== deviceId || activeUpper.value !== upper) return;
    if (reason) return message.warning(reason);
    const op = await ds2Client.executeAndWait('registration', {
      pathParams: { sceneId: scene, deviceId, bindingId: upper.bindingId },
      body: { action: 'REGISTER' },
    });
    if (sceneId.value !== scene) return;
    await refreshScene();
    if (sceneId.value !== scene || selectedDeviceKey.value !== deviceId) return;
    const status = bindingFor(selectedDevice.value, upper.peerId);
    const feedback = registrationFeedback('REGISTER', op.state, status, op.issue?.message);
    message[feedback.level](feedback.message);
  } catch (error) {
    message.error(describeTemplateError(error, '发送注册失败'));
  } finally {
    registering.value = false;
  }
}

function selectChannelFromTree(deviceId: string, channelId: string) {
  entryHint.value = '';
  selectedDeviceId.value = deviceId;
  selectedChannelId.value = channelId;
  zoomedChannelId.value = null;
  // AC-76: When choosing a channel on another page from the channel tree, jump preview to that page!
  const idx = allChannels.value.findIndex((c) => c.channelId === channelId);
  if (idx >= 0 && isNvr.value) {
    nvrPage.value = Math.floor(idx / nvrSplit.value) + 1;
  }
}

function handleSplitChange(nextSplit: 1 | 4 | 9) {
  nvrSplit.value = nextSplit;
  zoomedChannelId.value = null;
  const idx = allChannels.value.findIndex((c) => c.channelId === selectedChannelId.value);
  nvrPage.value = idx >= 0 ? Math.floor(idx / nextSplit) + 1 : 1;
}

function toggleZoom(channelId: string) {
  if (zoomedChannelId.value === channelId) {
    zoomedChannelId.value = null;
  } else {
    selectedChannelId.value = channelId;
    zoomedChannelId.value = channelId;
  }
}

async function triggerAlarm() {
  if (!selectedDeviceKey.value || !selectedChannel.value) return;
  const targetChannelId = selectedChannel.value.channelId;
  try {
    const op = await ds2Client.executeAndWait('alarm', {
      pathParams: {
        sceneId: sceneId.value,
        deviceId: selectedDeviceKey.value,
        channelId: targetChannelId,
      },
      body: { action: 'TRIGGER', type: 'MOTION' },
    });
    requireTemplateSucceeded(op, '触发报警');
    recentRecords.value.unshift({
      at: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
      channelId: targetChannelId,
      summary: `通道 ${selectedChannel.value.name || targetChannelId} 已触发测试报警（按绑定独立投递）`,
    });
    message.success(`已向通道 ${selectedChannel.value.name || targetChannelId} 触发测试报警`);
  } catch (e) {
    message.error(describeTemplateError(e, '触发测试报警失败'));
  }
}

async function injectDisconnectFault() {
  if (!selectedDeviceKey.value) return;
  const body = {
    target: { scope: 'DEVICE' },
    rule: { type: 'NETWORK_LOSS', schedule: { trigger: 'MANUAL' }, durationSeconds: 120 },
  };
  try {
    const plan = await ds2Client.preview('injectFault', {
      pathParams: { sceneId: sceneId.value, deviceId: selectedDeviceKey.value },
      body,
    });
    if (!plan.executable) {
      message.error((plan.issues || []).map((i) => i.message || i.code).filter(Boolean).join('；') || '故障注入预检未通过');
      return;
    }
    const op = await ds2Client.executeAndWait('injectFault', {
      pathParams: { sceneId: sceneId.value, deviceId: selectedDeviceKey.value },
      mode: 'EXECUTE',
      planId: plan.planId,
      body,
    });
    requireTemplateSucceeded(op, '模拟设备断网');
    recentRecords.value.unshift({
      at: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
      channelId: selectedChannelId.value || '-',
      summary: '已施加设备断网故障（120s，可随时手动恢复）',
    });
    message.warning('已模拟设备断网');
    await refreshScene();
  } catch (e) {
    message.error(describeTemplateError(e, '模拟断网失败'));
  }
}

async function recoverFault(faultId: string) {
  if (!selectedDeviceKey.value) return;
  try {
    const op = await ds2Client.executeAndWait('recoverFault', {
      pathParams: { sceneId: sceneId.value, deviceId: selectedDeviceKey.value, faultId },
      body: { action: 'RECOVER' },
    });
    requireTemplateSucceeded(op, '恢复故障');
    message.success('故障已恢复');
    await refreshScene();
  } catch (e) {
    message.error(describeTemplateError(e, '恢复故障失败'));
  }
}

async function copyCurrentDevice() {
  if (!selectedDevice.value || !selectedDeviceKey.value) return;
  const target = selectedDevice.value;
  const targetId = selectedDeviceKey.value;
  const body = { name: `${target.saved.name} 副本` };
  try {
    const plan = await ds2Client.preview('copyDevice', {
      pathParams: { sceneId: sceneId.value, deviceId: targetId },
      revision: target.revision,
      body,
    });
    if (!plan.executable) {
      message.error((plan.issues || []).map((i) => i.message || i.code).filter(Boolean).join('；') || '复制设备预检未通过');
      return;
    }
    const op = await ds2Client.executeAndWait('copyDevice', {
      pathParams: { sceneId: sceneId.value, deviceId: targetId },
      revision: target.revision,
      mode: 'EXECUTE',
      planId: plan.planId,
      body,
    });
    requireTemplateSucceeded(op, '复制设备');
    message.success('单台设备已复制（已分配新的唯一身份与端口）');
    await refreshScene();
  } catch (e) {
    message.error(describeTemplateError(e, '复制设备失败'));
  }
}

async function controlTrack(action: 'START' | 'PAUSE' | 'STOP') {
  if (!selectedDeviceKey.value || !hasSavedTrack.value) return;
  trackBusy.value = true;
  try {
    const op = await ds2Client.executeAndWait('track', {
      pathParams: { sceneId: sceneId.value, deviceId: selectedDeviceKey.value },
      body: { action },
    });
    requireTemplateSucceeded(op, '控制移动轨迹');
    const labels: Record<'START' | 'PAUSE' | 'STOP', string> = {
      START: '推进移动轨迹（步进至下一轨迹点）',
      PAUSE: '暂停移动轨迹（保留当前游标）',
      STOP: '停止移动轨迹（复位至起点 #0）',
    };
    recentRecords.value.unshift({
      at: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
      channelId: '-',
      summary: labels[action],
    });
    message.success(labels[action]);
    await refreshScene();
  } catch (e) {
    message.error(describeTemplateError(e, '控制移动轨迹失败'));
  } finally {
    trackBusy.value = false;
  }
}

async function restartCurrentDevice() {
  if (!selectedDeviceKey.value) return;
  try {
    const op = await ds2Client.executeAndWait('power', {
      pathParams: { sceneId: sceneId.value, deviceId: selectedDeviceKey.value },
      body: { action: 'RESTART' },
    });
    requireTemplateSucceeded(op, '重启设备');
    message.success('设备已重启（保留固有身份）');
    await refreshScene();
  } catch (e) {
    message.error(describeTemplateError(e, '重启设备失败'));
  }
}

function requestApplyTemplate(tpl: DS2Template) {
  if (!sceneId.value || !selectedDevice.value || !selectedDeviceKey.value) {
    message.warning('请先在左侧设备树选择目标设备，或在「创建设备」中使用该模板');
    return;
  }
  deviceTplOpen.value = false;
  applyTplTarget.value = tpl;
  applyTplOpen.value = true;
}

async function requestDeleteDevice() {
  if (!selectedDevice.value || !selectedDeviceKey.value) return;
  const target = selectedDevice.value;
  const targetId = selectedDeviceKey.value;
  try {
    const plan = await ds2Client.preview('deleteDevice', {
      pathParams: { sceneId: sceneId.value, deviceId: targetId },
      revision: target.revision,
      body: { confirm: 'DELETE' },
    });
    planTitle.value = '删除模拟设备';
    planConfirmWord.value = 'DELETE';
    planObj.value = plan;
    planExec.value = async () => {
      const op = await ds2Client.executeAndWait('deleteDevice', {
        pathParams: { sceneId: sceneId.value, deviceId: targetId },
        revision: target.revision,
        mode: 'EXECUTE',
        planId: plan.planId,
        confirm: 'YES',
        body: { confirm: 'DELETE' },
      });
      requireTemplateSucceeded(op, '删除设备');
      message.success('设备已删除');
      await refreshScene();
    };
    planOpen.value = true;
  } catch (e) {
    message.error(describeTemplateError(e, '删除设备预检失败'));
  }
}

async function executeConfirmedPlan() {
  if (!planExec.value) return;
  planLoading.value = true;
  try {
    await planExec.value();
    planOpen.value = false;
  } catch (e) {
    message.error(describeTemplateError(e, '执行操作失败'));
  } finally {
    planLoading.value = false;
  }
}
</script>

<template>
  <div class="space-y-4">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="ds-page-title">模拟设备</h1>
        <p class="ds-caption m-0 mt-0.5">
          设备树、操作台、独立右侧配置抽屉与 NVR 单画面/四分屏/九分屏（内置统一动态素材，无素材上传页）
        </p>
      </div>
      <div class="flex flex-wrap gap-2">
        <a-button data-testid="device-templates-btn" @click="deviceTplOpen = true">设备模板</a-button>
        <a-button type="primary" data-testid="devices-create-btn" @click="createOpen = true">
          <Plus class="w-4 h-4 inline mr-1" />
          创建设备
        </a-button>
      </div>
    </div>

    <a-alert
      v-if="sceneBlocker"
      :type="sceneBlocker.reason === 'LOADING' ? 'info' : 'warning'"
      show-icon
      data-testid="devices-scene-blocker"
      :message="sceneBlocker.title"
      :description="sceneBlocker.detail"
    >
      <template v-if="sceneBlocker.canManageScenes" #action>
        <a-button size="small" type="primary" @click="router.push('/scenes')">前往场景管理</a-button>
      </template>
    </a-alert>

    <div class="grid grid-cols-1 lg:grid-cols-12 gap-4">
      <!-- Left: Device & NVR Channel Tree -->
      <aside class="lg:col-span-3 ds-card p-3 space-y-2 max-h-[76vh] overflow-y-auto ds-scroll-thin">
        <div class="text-xs font-semibold text-[var(--ds-text-muted)] px-1">
          当前场景设备树（{{ devices.length }}）
        </div>
        <div v-if="devices.length === 0" class="py-8 text-center ds-caption">
          {{ sceneBlocker ? '无可用场景，设备树为空' : '暂无设备，请点击右上角「创建设备」' }}
        </div>
        <div v-for="d in devices" :key="d.deviceId" class="space-y-1">
          <button
            type="button"
            class="ds-pressable w-full px-2.5 py-2 rounded-lg text-left border-0 cursor-pointer flex items-center justify-between gap-2"
            :class="
              selectedDeviceKey === d.deviceId
                ? 'bg-[var(--ds-primary-soft)] text-[var(--ds-primary)] font-medium'
                : 'bg-transparent hover:bg-black/5 dark:hover:bg-white/5'
            "
            :data-testid="`device-tree-item-${d.deviceId}`"
            @click="selectDevice(d.deviceId)"
          >
            <span class="truncate text-sm">{{ d.name }}</span>
            <a-tag :color="devicePowerTag(d).color" class="m-0 text-[11px]">
              {{ d.kind }}
            </a-tag>
          </button>

          <!-- NVR or multi-channel sub-list -->
          <div
            v-if="selectedDeviceKey === d.deviceId && (d.status.channels?.length || 0) > 0"
            class="pl-3 space-y-0.5 max-h-60 overflow-y-auto ds-scroll-thin"
          >
            <button
              v-for="ch in d.status.channels"
              :key="ch.channelId"
              type="button"
              class="w-full px-2 py-1 rounded text-left text-xs border-0 cursor-pointer flex items-center justify-between gap-1"
              :class="
                selectedChannelId === ch.channelId
                  ? 'bg-[var(--ds-primary)] text-white'
                  : 'bg-transparent text-[var(--ds-text-secondary)] hover:bg-black/5'
              "
              :data-testid="`tree-channel-${ch.channelId}`"
              @click="selectChannelFromTree(d.deviceId, ch.channelId)"
            >
              <span class="truncate">{{ ch.name || ch.channelId }}</span>
              <span class="text-[10px] opacity-80">{{ ch.online ? '在线' : '离线' }}</span>
            </button>
          </div>
        </div>
      </aside>

      <!-- Center & Right: Device Operator Console -->
      <div v-if="!selectedDevice || entryHint" class="lg:col-span-9 ds-caption p-3">
        {{ entryHint || '请从设备树选择要操作的设备' }}
      </div>
      <section v-if="selectedDevice" class="lg:col-span-9 space-y-4">
        <!-- Top Operator Header -->
        <div class="ds-card p-3.5 flex flex-wrap items-center justify-between gap-3">
          <div>
            <div class="flex items-center gap-2 flex-wrap">
              <span class="font-semibold text-base">{{ selectedDevice.saved.name }}</span>
              <a-tag :color="devicePowerTag(selectedDevice).color" data-testid="device-power-tag">
                {{ devicePowerTag(selectedDevice).label }}
              </a-tag>
              <a-tag v-if="selectedDevice.applyState === 'PENDING'" color="orange">有待生效配置</a-tag>
            </div>
            <div class="ds-caption ds-mono mt-0.5">
              GB: {{ selectedDevice.saved.identity?.gbId }} · SN: {{ selectedDevice.saved.identity?.serial }} ·
              当前通道: {{ selectedChannel ? selectedChannel.name || selectedChannel.channelId : '未在当前页选中' }}
            </div>
          </div>

          <div class="flex flex-wrap items-center gap-2">
            <template v-if="selectedDevice.active.protocols.includes('GB28181')">
              <a-select
                v-if="targets.length > 1"
                v-model:value="preferredUpper"
                :disabled="registering"
                :options="targets.map(t => ({ value: t.peerId, label: t.name + ' · ' + t.peerId }))"
                placeholder="选择国标上级"
                aria-label="注册上级"
                style="min-width: 170px"
              />
              <span v-else-if="activeUpper" class="ds-caption">{{ activeUpper.name }}</span>
              <span v-if="registrationHint" class="ds-caption">{{ registrationHint }}</span>
              <a-tag v-else :color="activeUpper?.state === 'REGISTERED' ? 'green' : 'default'">
                {{ registrationText }}
              </a-tag>
              <a-button type="primary" :disabled="!!registrationHint" :loading="registering" @click="registerCurrentDevice">
                发送注册
              </a-button>
            </template>
            <a-button
              type="primary"
              ghost
              :disabled="Boolean(entryHint) || Boolean(selectedChannelId && !selectedChannel)"
              @click="enterDeviceLab"
            >
              <FlaskConical class="w-3.5 h-3.5 inline mr-1" />
              协议调试
            </a-button>
            <a-button data-testid="open-device-config-btn" @click="configOpen = true">
              <Settings2 class="w-3.5 h-3.5 inline mr-1" />
              设备配置
            </a-button>
            <a-button title="复制单台设备" @click="copyCurrentDevice">
              <Copy class="w-3.5 h-3.5" />
            </a-button>
            <a-button danger title="删除设备" @click="requestDeleteDevice">
              <Trash2 class="w-3.5 h-3.5" />
            </a-button>
          </div>
        </div>

        <div class="grid grid-cols-1 xl:grid-cols-12 gap-4">
          <!-- Center Preview + NVR Multi-channel Grid -->
          <div class="xl:col-span-7 ds-card p-3.5 space-y-3">
            <div class="flex flex-wrap items-center justify-between gap-2">
              <span class="ds-section-title">
                {{ isNvr ? `NVR 通道预览（共 ${allChannels.length} 路）` : '通道本地预览' }}
              </span>
              <div v-if="isNvr" class="flex items-center gap-2">
                <a-segmented
                  :value="nvrSplit"
                  size="small"
                  data-testid="nvr-split-switcher"
                  :options="[
                    { label: '单画面', value: 1 },
                    { label: '四分屏', value: 4 },
                    { label: '九分屏', value: 9 },
                  ]"
                  @change="(v: any) => handleSplitChange(v)"
                />
                <div class="flex items-center gap-1 text-xs ds-mono">
                  <a-button
                    size="small"
                    :disabled="nvrPage <= 1 || Boolean(zoomedChannelId)"
                    data-testid="nvr-prev-page"
                    @click="nvrPage -= 1"
                  >
                    上一页
                  </a-button>
                  <span data-testid="nvr-page-indicator">{{ nvrPage }} / {{ nvrTotalPages }}</span>
                  <a-button
                    size="small"
                    :disabled="nvrPage >= nvrTotalPages || Boolean(zoomedChannelId)"
                    data-testid="nvr-next-page"
                    @click="nvrPage += 1"
                  >
                    下一页
                  </a-button>
                </div>
              </div>
            </div>

            <!-- Page Decision 18 Prototype Guard Alert -->
            <a-alert
              v-if="isNvr && !selectedChannelOnCurrentPage"
              type="warning"
              show-icon
              data-testid="nvr-select-channel-guard"
              message="请从设备树或当前画面选择通道，再执行通道操作。"
            />

            <div
              class="grid gap-2"
              :class="
                zoomedChannelId || nvrSplit === 1
                  ? 'grid-cols-1'
                  : nvrSplit === 4
                    ? 'grid-cols-2'
                    : 'grid-cols-3'
              "
            >
              <div
                v-for="ch in visibleChannels"
                :key="ch.channelId"
                class="rounded-xl p-1 cursor-pointer transition-colors"
                :class="
                  selectedChannelId === ch.channelId
                    ? 'ring-2 ring-[var(--ds-primary)] bg-[var(--ds-primary-soft)]'
                    : 'ring-1 ring-transparent'
                "
                :data-testid="`nvr-tile-${ch.channelId}`"
                @click="selectChannelFromTree(selectedDeviceKey, ch.channelId)"
                @dblclick="isNvr && toggleZoom(ch.channelId)"
              >
                <div class="flex items-center justify-between px-1.5 pb-1 text-xs">
                  <span class="truncate font-medium">
                    {{ ch.name || ch.channelId }}
                    <span class="ds-caption">({{ isIpcChannelSource(ch.source) ? '关联 IPC' : '内置虚拟' }})</span>
                  </span>
                  <a-button
                    v-if="isNvr"
                    type="text"
                    size="small"
                    class="p-0 h-auto"
                    :aria-label="zoomedChannelId === ch.channelId ? '还原分屏' : '放大画面'"
                    @click.stop="toggleZoom(ch.channelId)"
                  >
                    <Minimize2 v-if="zoomedChannelId === ch.channelId" class="w-3.5 h-3.5" />
                    <Maximize2 v-else class="w-3.5 h-3.5" />
                  </a-button>
                </div>
                <PreviewPlayer
                  :scene-id="sceneId"
                  :device-id="selectedDeviceKey"
                  :device-name="selectedDevice.saved.name"
                  :channel-id="ch.channelId"
                  :channel-name="ch.name"
                  mode="LOCAL"
                  :online="ch.online && isDeviceOn(selectedDevice)"
                  :offline-reason="ch.issue?.message"
                  :auto-play="!isNvr && selectedChannelId === ch.channelId && isDeviceOn(selectedDevice)"
                  :compact="nvrSplit >= 4 && !zoomedChannelId"
                />
              </div>
            </div>
          </div>

          <!-- Right Status, Capability-Gated Controls & Faults -->
          <div class="xl:col-span-5 space-y-3">
            <!-- Quick Actions -->
            <div class="ds-card p-3.5 space-y-2.5">
              <div class="ds-section-title">快捷操作</div>
              <div class="flex flex-wrap gap-2">
                <a-button
                  size="small"
                  :disabled="!selectedChannel"
                  data-testid="trigger-alarm-btn"
                  @click="triggerAlarm"
                >
                  <Bell class="w-3.5 h-3.5 inline mr-1" />
                  触发通道报警
                </a-button>
                <a-button size="small" danger ghost data-testid="inject-disconnect-btn" @click="injectDisconnectFault">
                  <WifiOff class="w-3.5 h-3.5 inline mr-1" />
                  模拟断网
                </a-button>
                <a-button size="small" data-testid="restart-device-btn" @click="restartCurrentDevice">
                  <Power class="w-3.5 h-3.5 inline mr-1" />
                  重启设备
                </a-button>
              </div>
            </div>

            <!-- PTZ only rendered for PTZ-capable devices/channels (AC-31) -->
            <PtzControlPanel
              v-if="hasPtzCapability && selectedDeviceKey"
              :scene-id="sceneId"
              :device-id="selectedDeviceKey"
              :channel-id="selectedChannel?.channelId || selectedChannelId"
              :ptz-state="normalizedPtzState"
              :disabled="!selectedChannel"
              @updated="refreshScene"
            />

            <!-- Mobile Position Card for POSITION-capable / track-bearing devices (AC-31, PRD L194) -->
            <div v-if="hasPositionCapability" class="ds-card p-3.5 space-y-2" data-testid="mobile-position-card">
              <div class="flex items-center justify-between gap-2">
                <div class="ds-section-title">移动设备位置与轨迹（WGS84）</div>
                <a-tag
                  :color="trajectoryState === 'MOVING' ? 'green' : trajectoryState === 'PAUSED' ? 'orange' : 'default'"
                  class="m-0 ds-mono text-[11px]"
                  data-testid="mobile-trajectory-state"
                >
                  {{ trajectoryMode }} · {{ trajectoryState }}
                </a-tag>
              </div>
              <div class="grid grid-cols-3 gap-2 text-xs ds-mono bg-[var(--ds-canvas)] p-2 rounded-lg">
                <div>经度: {{ selectedDevice.status.position?.longitude ?? 120.1551 }}</div>
                <div>纬度: {{ selectedDevice.status.position?.latitude ?? 30.2741 }}</div>
                <div>点位: #{{ trajectoryInfo.pointIndex ?? selectedDevice.status.position?.pointIndex ?? 0 }}</div>
              </div>
              <div class="flex flex-wrap items-center gap-2">
                <a-button
                  size="small"
                  type="primary"
                  :disabled="!hasSavedTrack || trackBusy"
                  :loading="trackBusy"
                  data-testid="track-start-btn"
                  @click="controlTrack('START')"
                >
                  <Play class="w-3.5 h-3.5 inline mr-1" />
                  启动 / 步进
                </a-button>
                <a-button
                  size="small"
                  :disabled="!hasSavedTrack || trackBusy"
                  data-testid="track-pause-btn"
                  @click="controlTrack('PAUSE')"
                >
                  <Pause class="w-3.5 h-3.5 inline mr-1" />
                  暂停
                </a-button>
                <a-button
                  size="small"
                  :disabled="!hasSavedTrack || trackBusy"
                  data-testid="track-stop-btn"
                  @click="controlTrack('STOP')"
                >
                  <Square class="w-3.5 h-3.5 inline mr-1" />
                  停止
                </a-button>
              </div>
              <div class="ds-caption">
                {{
                  hasSavedTrack
                    ? '每点击一次「启动 / 步进」推进至下一轨迹点；暂停保留游标，停止复位至起点 #0。'
                    : '尚未配置移动轨迹；请在「设备配置 → 轨迹与故障规则」保存或应用轨迹模板。'
                }}
              </div>
            </div>

            <!-- Active Faults Recovery -->
            <div v-if="visibleActiveFaults.length" class="ds-card p-3.5 space-y-2 border-amber-500/40" data-testid="active-faults-card">
              <div class="flex items-center gap-1.5 text-xs font-semibold text-amber-600">
                <ShieldAlert class="w-4 h-4" />
                生效中的受控故障（关闭实验室后仍可在此恢复）
              </div>
              <div
                v-for="f in visibleActiveFaults"
                :key="String(f.faultId)"
                class="flex items-center justify-between text-xs p-2 rounded bg-[var(--ds-canvas)]"
                :data-testid="`active-fault-${String(f.faultId)}`"
              >
                <span>{{ readFaultType(f) }} · {{ readFaultScope(f) }}</span>
                <a-button
                  size="small"
                  type="link"
                  :data-testid="`recover-fault-${String(f.faultId)}`"
                  @click="recoverFault(String(f.faultId))"
                >
                  恢复
                </a-button>
              </div>
            </div>

            <!-- Recent Operator Action Records -->
            <div class="ds-card p-3.5 space-y-2">
              <div class="ds-section-title">操作与事件记录</div>
              <div v-if="recentRecords.length === 0" class="ds-caption">暂无新操作记录</div>
              <div v-for="(r, idx) in recentRecords.slice(0, 6)" :key="idx" class="text-xs border-b border-[var(--ds-border)] pb-1.5">
                <span class="ds-mono text-[var(--ds-text-muted)] mr-1.5">{{ r.at }}</span>
                <span>{{ r.summary }}</span>
              </div>
            </div>
          </div>
        </div>
      </section>
    </div>

    <DeviceCreateDrawer v-model:open="createOpen" :scene-id="sceneId" @created="refreshScene" />
    <DeviceConfigDrawer
      v-model:open="configOpen"
      :scene-id="sceneId"
      :device="selectedDevice"
      :peers="peers"
      @saved="refreshScene"
    />
    <TemplateManagerDrawer
      v-model:open="deviceTplOpen"
      kind="DEVICE"
      :apply-target-label="selectedDevice?.saved.name || ''"
      @select="requestApplyTemplate"
    />
    <ApplyTemplateModal
      v-model:open="applyTplOpen"
      :scene-id="sceneId"
      :device="selectedDevice"
      :template="applyTplTarget"
      @applied="refreshScene"
      @refresh="refreshScene"
    />
    <PlanConfirmModal
      v-model:open="planOpen"
      :title="planTitle"
      :plan="planObj"
      :confirm-word="planConfirmWord"
      :loading="planLoading"
      @confirm="executeConfirmedPlan"
    />
  </div>
</template>
