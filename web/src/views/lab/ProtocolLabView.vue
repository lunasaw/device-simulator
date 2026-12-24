<script setup lang="ts">
import {
  Circle,
  FlaskConical,
  Play,
  Plus,
  Search,
  Square,
  X,
} from 'lucide-vue-next';
import { computed, onMounted, reactive, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { message } from 'ant-design-vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import type { DS2Device, DS2Extract, DS2ListResponse, DS2Peer, DS2Session } from '@/api/types';
import PreviewPlayer from '@/components/PreviewPlayer.vue';
import PtzControlPanel from '@/components/PtzControlPanel.vue';
import TimelinePanel from '@/components/TimelinePanel.vue';
import { useInstanceStore } from '@/stores/instance';
import { type LabSpecialty, useLabStore } from '@/stores/lab';
import { useSceneStore } from '@/stores/scene';
import { useWorkspaceStore } from '@/stores/workspace';

const route = useRoute();
const instanceStore = useInstanceStore();
const sceneStore = useSceneStore();
const workspaceStore = useWorkspaceStore();
const labStore = useLabStore();

const sceneId = computed(() => sceneStore.currentSceneId);
const peers = ref<DS2Peer[]>([]);
const pairModalOpen = ref(false);
const pairForm = reactive({
  protocol: 'GB28181' as 'GB28181' | 'ONVIF',
  deviceId: '',
  channelId: '',
  peerId: '',
});

// 1:1 Pointer-dragged split pane ratio (Apple Design direct manipulation)
const splitPercent = ref(50);
const isDraggingSplit = ref(false);
const splitContainerRef = ref<HTMLElement | null>(null);
const mobileSide = ref<'LEFT' | 'RIGHT'>('LEFT');

const extractOpen = ref(false);
const extractData = ref<DS2Extract | null>(null);
const manualStepNote = ref('');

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

const activeTab = computed(() => labStore.activeTab);

const activeDevice = computed<DS2Device | null>(() => {
  const pair = activeTab.value?.lab.pair;
  if (!pair) return null;
  const devId = pair.responder?.kind === 'DEVICE' ? pair.responder.id : pair.initiator?.id;
  return workspaceStore.devices.find((d) => d.deviceId === devId) || null;
});

const activePeer = computed<DS2Peer | null>(() => {
  const pair = activeTab.value?.lab.pair;
  if (!pair) return null;
  const pId = pair.initiator?.kind === 'PEER' ? pair.initiator.id : pair.responder?.id;
  return peers.value.find((p) => p.peerId === pId) || null;
});

const activeSession = computed<DS2Session | null>(() => {
  const labId = activeTab.value?.lab.labId;
  if (!labId) return null;
  const list = labStore.sessions.filter((s) => s.labId === labId && s.state !== 'STOPPED');
  return list[list.length - 1] || null;
});

const receiverEvidenceState = computed<'STREAMING' | 'WAITING' | 'TIMEOUT' | 'UNCONFIRMED' | 'IDLE'>(() => {
  const s = activeSession.value;
  if (!s) return 'IDLE';
  if (s.receiverObservation === 'UNOBSERVABLE') return 'UNCONFIRMED';
  const fp = s.stages.find((x) => x.name === 'FIRST_PACKET');
  if (fp?.state === 'TIMEOUT') return 'TIMEOUT';
  if (fp?.state === 'UNCONFIRMED') return 'UNCONFIRMED';
  const dec = s.stages.find((x) => x.name === 'DECODE');
  if (dec?.state === 'SUCCEEDED') return 'STREAMING';
  return 'WAITING';
});

async function initLabData() {
  if (!sceneId.value) return;
  await workspaceStore.refresh(sceneId.value);
  const pRes = await ds2Api.peers<DS2ListResponse<DS2Peer>>({ pathParams: { sceneId: sceneId.value } }).catch(() => ({ items: [] }));
  peers.value = pRes.items || [];
  await labStore.loadSceneLabs(sceneId.value);

  const qLabId = String(route.query.labId || '');
  if (qLabId && labStore.tabs.some((t) => t.lab.labId === qLabId)) {
    labStore.activeLabId = qLabId;
    return;
  }

  const qDeviceId = String(route.query.deviceId || '');
  const qPeerId = String(route.query.peerId || '');
  if (qDeviceId || qPeerId) {
    const dev = workspaceStore.devices.find((d) => d.deviceId === qDeviceId) || workspaceStore.devices[0];
    const peer = peers.value.find((p) => p.peerId === qPeerId) || peers.value[0];
    if (dev && peer) {
      await labStore.openOrReuseLab(sceneId.value, instanceStore.viewId, {
        protocol: String(route.query.protocol || (peer.saved?.role === 'ONVIF_CLIENT' ? 'ONVIF' : 'GB28181')),
        initiator: { kind: 'PEER', id: peer.peerId, name: String(peer.saved?.name || peer.peerId) },
        responder: { kind: 'DEVICE', id: dev.deviceId, name: dev.saved.name },
        channelId: String(route.query.channelId || dev.status.channels?.[0]?.channelId || ''),
      });
    }
  } else if (labStore.tabs.length === 0 && workspaceStore.devices[0] && peers.value[0]) {
    // Open initial observation tab without triggering any register or play command (Page Decision 05)
    const dev = workspaceStore.devices[0];
    const peer = peers.value[0];
    await labStore.openOrReuseLab(sceneId.value, instanceStore.viewId, {
      protocol: peer.saved?.role === 'ONVIF_CLIENT' ? 'ONVIF' : 'GB28181',
      initiator: { kind: 'PEER', id: peer.peerId, name: String(peer.saved?.name || peer.peerId) },
      responder: { kind: 'DEVICE', id: dev.deviceId, name: dev.saved.name },
      channelId: dev.status.channels?.[0]?.channelId,
    });
  }
}

onMounted(initLabData);
watch(sceneId, initLabData);

// 1:1 Pointer Events split dragging (Apple Design: pointer capture, zero lag, interruptible)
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

async function handleCreateLabTab() {
  const dev = workspaceStore.devices.find((d) => d.deviceId === pairForm.deviceId) || workspaceStore.devices[0];
  const peer = peers.value.find((p) => p.peerId === pairForm.peerId);
  if (!dev) {
    message.warning('当前场景暂无设备');
    return;
  }
  if (!peer) {
    // Quick pair: prepare local peer automatically
    await ds2Client.executeAndWait('quickPair', {
      pathParams: { sceneId: sceneId.value },
      body: {
        viewId: instanceStore.viewId,
        protocol: pairForm.protocol,
        deviceId: dev.deviceId,
        channelId: pairForm.channelId || dev.status.channels?.[0]?.channelId,
      },
    });
    await labStore.loadSceneLabs(sceneId.value);
    message.success('已准备本地测试端并打开配对标签');
  } else {
    await labStore.openOrReuseLab(sceneId.value, instanceStore.viewId, {
      protocol: pairForm.protocol,
      initiator: { kind: 'PEER', id: peer.peerId, name: String(peer.saved?.name || peer.peerId) },
      responder: { kind: 'DEVICE', id: dev.deviceId, name: dev.saved.name },
      channelId: pairForm.channelId || dev.status.channels?.[0]?.channelId,
    });
  }
  pairModalOpen.value = false;
}

async function sendQuery(kind: string) {
  if (!activeTab.value) return;
  await ds2Client.executeAndWait('query', {
    pathParams: { sceneId: sceneId.value, labId: activeTab.value.lab.labId },
    body: { kind, channelId: activeTab.value.lab.pair.channelId },
  });
  await labStore.loadSceneLabs(sceneId.value);
  message.success(`已发起协议查询：${kind}`);
}

async function startPlay(opts: { simulateTimeout?: boolean; externalReceiver?: boolean; type?: string } = {}) {
  if (!activeTab.value) return;
  await ds2Client.executeAndWait('play', {
    pathParams: { sceneId: sceneId.value, labId: activeTab.value.lab.labId },
    body: {
      type: opts.type || 'LIVE',
      protocol: activeTab.value.lab.pair.protocol,
      deviceId: activeDevice.value?.deviceId,
      channelId: activeTab.value.lab.pair.channelId,
      simulateTimeout: opts.simulateTimeout,
      externalReceiver: opts.externalReceiver ?? activePeer.value?.saved?.source === 'EXTERNAL',
    },
  });
  await labStore.loadSceneLabs(sceneId.value);
  message.success('点播请求已提交，请在下方时间线与接收画面核对各阶段证据');
}

async function stopActiveSession() {
  if (!activeSession.value) return;
  await ds2Client.executeAndWait('stopSession', {
    pathParams: { sceneId: sceneId.value, sessionId: activeSession.value.sessionId },
  });
  await labStore.loadSceneLabs(sceneId.value);
  message.success('已结束本次媒体会话（其他会话保持运行）');
}

async function toggleCapture() {
  if (!activeTab.value) return;
  const tab = activeTab.value;
  if (tab.activeCaptureId) {
    await ds2Client.executeAndWait('stopCapture', {
      pathParams: { sceneId: sceneId.value, labId: tab.lab.labId, captureId: tab.activeCaptureId },
    });
    tab.activeCaptureId = null;
    message.success('操作录制已停止，可随时提取为 Apifox 用例依据');
  } else {
    const op = await ds2Client.executeAndWait('startCapture', {
      pathParams: { sceneId: sceneId.value, labId: tab.lab.labId },
      body: { viewId: instanceStore.viewId },
    });
    tab.activeCaptureId = op.captureId || 'cap-active';
    message.success('已开始录制本标签主动操作（周期心跳不会混入）');
  }
}

async function handleExtract(selectedIds: string[]) {
  if (!activeTab.value) return;
  const res = await ds2Api.extract<DS2Extract>({
    pathParams: { sceneId: sceneId.value, labId: activeTab.value.lab.labId },
    body: { evidenceIds: selectedIds.length ? selectedIds : undefined },
  });
  extractData.value = res;
  extractOpen.value = true;
}

async function handleExportHistory(selectedIds: string[]) {
  if (!activeTab.value) return;
  await ds2Client.executeAndWait('exportHistory', {
    pathParams: { sceneId: sceneId.value, labId: activeTab.value.lab.labId },
    body: { evidenceIds: selectedIds.length ? selectedIds : undefined },
  });
  message.success('脱敏调试记录导出任务已生成（不含口令、令牌或音视频原文）');
}

async function handleNoteManualStep() {
  if (!activeTab.value || !manualStepNote.value.trim()) return;
  await ds2Client.executeAndWait('noteManualStep', {
    pathParams: { sceneId: sceneId.value, labId: activeTab.value.lab.labId },
    body: { note: manualStepNote.value.trim() },
  });
  manualStepNote.value = '';
  message.success('已记录外部人工核对步骤');
}
</script>

<template>
  <div class="space-y-3">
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
          @click="labStore.activeLabId = tab.lab.labId"
        >
          <FlaskConical class="w-3.5 h-3.5" />
          <span>
            {{ tab.lab.pair.protocol }} · {{ tab.lab.pair.responder?.name || '设备' }} ↔
            {{ tab.lab.pair.initiator?.name || '测试端' }}
          </span>
          <button
            type="button"
            class="border-0 bg-transparent p-0 cursor-pointer text-current opacity-70 hover:opacity-100"
            aria-label="关闭标签"
            @click.stop="labStore.closeTab(sceneId, tab.lab.labId, instanceStore.viewId)"
          >
            <X class="w-3.5 h-3.5" />
          </button>
        </div>

        <a-button size="small" type="dashed" data-testid="lab-new-tab-btn" @click="pairModalOpen = true">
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
      <a-button type="primary" @click="pairModalOpen = true">新建配对会话</a-button>
    </div>

    <template v-else>
      <!-- Specialty Sub-Bar (switching mode/specialty NEVER interrupts running sessions - AC-43) -->
      <div
        v-if="activeTab.mode === 'SPECIALTY'"
        class="ds-card p-2 flex items-center gap-1.5 overflow-x-auto ds-scroll-thin"
        data-testid="lab-specialty-bar"
      >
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

      <!-- Mobile Side Switcher (Narrow screen <= 768px) -->
      <div class="md:hidden">
        <a-segmented
          v-model:value="mobileSide"
          block
          :options="[
            { label: `设备侧 · ${activeTab.lab.pair.responder?.name || '模拟设备'}`, value: 'LEFT' },
            { label: `测试端侧 · ${activeTab.lab.pair.initiator?.name || '测试端'}`, value: 'RIGHT' },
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
              <div class="font-semibold text-sm">
                设备侧 · {{ activeTab.lab.pair.responder?.name || activeDevice?.saved.name || '模拟设备' }}
              </div>
              <div class="ds-caption ds-mono">
                通道: {{ activeTab.lab.pair.channelId || '-' }} · 协议: {{ activeTab.lab.pair.protocol }}
              </div>
            </div>
            <a-tag color="blue" class="m-0">本端受控</a-tag>
          </div>

          <PreviewPlayer
            :scene-id="sceneId"
            :device-id="activeDevice?.deviceId"
            :device-name="activeDevice?.saved.name"
            :channel-id="activeTab.lab.pair.channelId"
            mode="LOCAL"
            :online="activeDevice ? activeDevice.status.power === 'RUNNING' : true"
            compact
          />

          <div class="flex flex-wrap gap-2">
            <a-button
              size="small"
              @click="
                async () => {
                  if (!activeDevice?.deviceId || !activeDevice.status.uppers?.[0]?.bindingId) return;
                  await ds2Client.executeAndWait('registration', {
                    pathParams: {
                      sceneId,
                      deviceId: activeDevice.deviceId,
                      bindingId: activeDevice.status.uppers[0].bindingId,
                    },
                    body: { action: 'REGISTER' },
                  });
                  await labStore.loadSceneLabs(sceneId);
                  message.success('已发送设备注册请求');
                }
              "
            >
              发送注册
            </a-button>
            <a-button
              size="small"
              @click="
                async () => {
                  if (!activeDevice?.deviceId || !activeTab?.lab.pair.channelId) return;
                  await ds2Client.executeAndWait('alarm', {
                    pathParams: {
                      sceneId,
                      deviceId: activeDevice.deviceId,
                      channelId: activeTab.lab.pair.channelId,
                    },
                    body: { action: 'TRIGGER', type: 'MOTION' },
                  });
                  await labStore.loadSceneLabs(sceneId);
                  message.success('已触发模拟报警');
                }
              "
            >
              触发报警
            </a-button>
            <a-button
              size="small"
              danger
              ghost
              @click="
                async () => {
                  if (!activeDevice?.deviceId) return;
                  await ds2Client.executeAndWait('injectFault', {
                    pathParams: { sceneId, deviceId: activeDevice.deviceId },
                    body: { scope: 'CHANNEL', type: 'STREAM_DROP', durationSeconds: 60 },
                  });
                  await labStore.loadSceneLabs(sceneId);
                  message.warning('已注入通道断流故障（关闭实验室后可在设备详情恢复）');
                }
              "
            >
              模拟断流
            </a-button>
          </div>

          <PtzControlPanel
            v-if="activeTab.mode === 'SPECIALTY' && activeTab.specialty === 'PTZ' && activeDevice?.deviceId && activeDevice.saved.kind === 'PTZ_DOME'"
            :scene-id="sceneId"
            :device-id="activeDevice.deviceId"
            :channel-id="activeTab.lab.pair.channelId || 'ch-1'"
          />
          <a-alert
            v-else-if="activeTab.mode === 'SPECIALTY' && activeTab.specialty === 'PTZ' && activeDevice?.saved.kind !== 'PTZ_DOME'"
            type="info"
            show-icon
            message="当前选中设备不支持云台控制（AC-45：已禁用云台命令发送）"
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
              <div class="font-semibold text-sm">
                对端侧 · {{ activeTab.lab.pair.initiator?.name || activePeer?.saved?.name || '测试端' }}
              </div>
              <div class="ds-caption">
                {{ activePeer?.saved?.source === 'EXTERNAL' ? '外部目标（平台侧独立登录与选记录）' : '本地可观测测试端' }}
              </div>
            </div>
            <a-tag :color="activePeer?.saved?.source === 'EXTERNAL' ? 'orange' : 'green'" class="m-0">
              {{ activePeer?.saved?.source === 'EXTERNAL' ? '外部' : '本地' }}
            </a-tag>
          </div>

          <!-- Honest Receiver Preview (NEVER falls back to local device source image - AC-44/72) -->
          <PreviewPlayer
            :scene-id="sceneId"
            :device-id="activeDevice?.deviceId"
            :device-name="activeDevice?.saved.name"
            :channel-id="activeTab.lab.pair.channelId"
            :session-id="activeSession?.sessionId"
            mode="RECEIVER"
            :receiver-state="receiverEvidenceState"
            :auto-play="receiverEvidenceState === 'STREAMING'"
            compact
          />

          <div class="flex flex-wrap gap-2">
            <a-button size="small" @click="sendQuery('CATALOG')">
              <Search class="w-3.5 h-3.5 inline mr-1" />
              目录/能力查询
            </a-button>
            <a-button size="small" type="primary" data-testid="lab-play-btn" @click="startPlay()">
              <Play class="w-3.5 h-3.5 inline mr-1" />
              发起点播
            </a-button>
            <a-button size="small" @click="startPlay({ simulateTimeout: true })">
              验证首包超时
            </a-button>
            <a-button
              v-if="activeSession"
              size="small"
              danger
              data-testid="lab-stop-session-btn"
              @click="stopActiveSession"
            >
              <Square class="w-3.5 h-3.5 inline mr-1" />
              停播释放
            </a-button>
          </div>

          <!-- External manual step annotation (AC-54) -->
          <div class="flex items-center gap-2 pt-2 border-t border-[var(--ds-border)]">
            <a-input
              v-model:value="manualStepNote"
              size="small"
              placeholder="标注外部平台人工核对步骤（不保存平台凭据）"
            />
            <a-button size="small" @click="handleNoteManualStep">记录步骤</a-button>
          </div>
        </div>
      </div>

      <!-- Shared Bottom Timeline (Page Decision 07 & 08) -->
      <TimelinePanel
        :events="labStore.events"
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
            <a-select-option v-for="d in workspaceStore.devices" :key="d.deviceId" :value="d.deviceId">
              {{ d.saved.name }}
            </a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="测试端（留空将自动创建本地测试端并配对）">
          <a-select v-model:value="pairForm.peerId" allow-clear placeholder="留空 = 创建本地测试端并配对">
            <a-select-option v-for="p in peers" :key="p.peerId" :value="p.peerId">
              {{ p.saved?.name || p.peerId }}（{{ p.saved?.source === 'EXTERNAL' ? '外部' : '本地' }} · {{ p.saved?.role }}）
            </a-select-option>
          </a-select>
        </a-form-item>
      </a-form>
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
        <div
          v-for="(step, idx) in extractData.steps"
          :key="idx"
          class="p-3 rounded-lg bg-[var(--ds-canvas)] border border-[var(--ds-border)] space-y-1.5"
        >
          <div class="font-semibold">#{{ step.order || idx + 1 }} {{ step.summary || step.operationId }}</div>
          <div class="text-[var(--ds-text-secondary)]">实际观测（observed）：{{ JSON.stringify(step.observed) }}</div>
          <div class="text-[var(--ds-primary)]">断言建议（suggestions）：{{ JSON.stringify(step.suggestions) }}</div>
        </div>
      </div>
    </a-modal>
  </div>
</template>
