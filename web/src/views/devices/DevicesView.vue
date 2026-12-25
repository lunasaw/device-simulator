<script setup lang="ts">
import {
  Bell,
  Copy,
  FlaskConical,
  Maximize2,
  Minimize2,
  Plus,
  Power,
  Settings2,
  ShieldAlert,
  Trash2,
  WifiOff,
} from 'lucide-vue-next';
import { computed, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { message } from 'ant-design-vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import type { DS2ChannelState, DS2Device, DS2ListResponse, DS2Peer, DS2Plan } from '@/api/types';
import DeviceConfigDrawer from '@/components/DeviceConfigDrawer.vue';
import DeviceCreateDrawer from '@/components/DeviceCreateDrawer.vue';
import PlanConfirmModal from '@/components/PlanConfirmModal.vue';
import PreviewPlayer from '@/components/PreviewPlayer.vue';
import PtzControlPanel from '@/components/PtzControlPanel.vue';
import TemplateManagerDrawer from '@/components/TemplateManagerDrawer.vue';
import { useSceneStore } from '@/stores/scene';
import { useWorkspaceStore } from '@/stores/workspace';

const route = useRoute();
const router = useRouter();
const sceneStore = useSceneStore();
const workspaceStore = useWorkspaceStore();

const sceneId = computed(() => sceneStore.currentSceneId);
const selectedDeviceId = ref('');
const selectedChannelId = ref('');
const peers = ref<DS2Peer[]>([]);
const activeFaults = ref<Array<Record<string, unknown>>>([]);
const recentRecords = ref<Array<{ at: string; channelId: string; summary: string }>>([]);

const createOpen = ref(false);
const configOpen = ref(false);
const deviceTplOpen = ref(false);

// Page Decision 18: NVR Multi-channel split (1 / 4 / 9), pagination, double-click zoom & restore
const nvrSplit = ref<1 | 4 | 9>(1);
const nvrPage = ref(1);
const zoomedChannelId = ref<string | null>(null);

const planOpen = ref(false);
const planObj = ref<DS2Plan | null>(null);
const planExec = ref<(() => Promise<void>) | null>(null);
const planLoading = ref(false);

const selectedDevice = computed(
  () => workspaceStore.devices.find((d) => d.deviceId === selectedDeviceId.value) || workspaceStore.devices[0] || null,
);

const isNvr = computed(() => selectedDevice.value?.saved.kind === 'NVR');
const allChannels = computed<DS2ChannelState[]>(() => selectedDevice.value?.status.channels || []);

const nvrTotalPages = computed(() => Math.max(1, Math.ceil(allChannels.value.length / nvrSplit.value)));

const visibleChannels = computed(() => {
  if (!isNvr.value) {
    const ch = allChannels.value.find((c) => c.channelId === selectedChannelId.value) || allChannels.value[0];
    return ch ? [ch] : [];
  }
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

async function refreshScene() {
  if (!sceneId.value) return;
  await workspaceStore.refresh(sceneId.value);
  const peerRes = await ds2Api.peers<DS2ListResponse<DS2Peer>>({ pathParams: { sceneId: sceneId.value } }).catch(() => ({ items: [] }));
  peers.value = peerRes.items || [];

  const qDev = String(route.query.deviceId || '');
  if (qDev && workspaceStore.devices.some((d) => d.deviceId === qDev)) {
    selectedDeviceId.value = qDev;
  } else if (!selectedDeviceId.value || !workspaceStore.devices.some((d) => d.deviceId === selectedDeviceId.value)) {
    selectedDeviceId.value = workspaceStore.devices[0]?.deviceId || '';
  }
  if (selectedDevice.value?.deviceId) {
    await loadDeviceFaults(selectedDevice.value.deviceId);
  }
}

async function loadDeviceFaults(deviceId: string) {
  const res = await ds2Api
    .faults<DS2ListResponse<Record<string, unknown>>>({ pathParams: { sceneId: sceneId.value, deviceId } })
    .catch(() => ({ items: [] }));
  activeFaults.value = res.items || [];
}

onMounted(refreshScene);
watch(sceneId, () => {
  selectedDeviceId.value = '';
  selectedChannelId.value = '';
  nvrPage.value = 1;
  zoomedChannelId.value = null;
  refreshScene();
});

watch(
  () => selectedDevice.value?.deviceId,
  (id) => {
    nvrSplit.value = 1;
    nvrPage.value = 1;
    zoomedChannelId.value = null;
    selectedChannelId.value = selectedDevice.value?.status.channels?.[0]?.channelId || '';
    if (id) loadDeviceFaults(id);
  },
  { immediate: true },
);

function selectChannelFromTree(deviceId: string, channelId: string) {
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
  if (!selectedDevice.value?.deviceId || !selectedChannel.value) return;
  const targetChannelId = selectedChannel.value.channelId;
  await ds2Client.executeAndWait('alarm', {
    pathParams: {
      sceneId: sceneId.value,
      deviceId: selectedDevice.value.deviceId,
      channelId: targetChannelId,
    },
    body: { action: 'TRIGGER', type: 'MOTION', clearAfterSeconds: 30 },
  });
  recentRecords.value.unshift({
    at: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
    channelId: targetChannelId,
    summary: `通道 ${selectedChannel.value.name || targetChannelId} 已触发测试报警（按绑定独立投递）`,
  });
  message.success(`已向通道 ${selectedChannel.value.name || targetChannelId} 触发测试报警`);
}

async function injectDisconnectFault() {
  if (!selectedDevice.value?.deviceId) return;
  await ds2Client.executeAndWait('injectFault', {
    pathParams: { sceneId: sceneId.value, deviceId: selectedDevice.value.deviceId },
    body: { scope: 'DEVICE', type: 'NETWORK_LOSS', durationSeconds: 120 },
  });
  recentRecords.value.unshift({
    at: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
    channelId: selectedChannelId.value || '-',
    summary: '已施加设备断网故障（120s，可随时手动恢复）',
  });
  message.warning('已模拟设备断网');
  await loadDeviceFaults(selectedDevice.value.deviceId);
}

async function recoverFault(faultId: string) {
  if (!selectedDevice.value?.deviceId) return;
  await ds2Client.executeAndWait('recoverFault', {
    pathParams: { sceneId: sceneId.value, deviceId: selectedDevice.value.deviceId, faultId },
  });
  message.success('故障已恢复');
  await loadDeviceFaults(selectedDevice.value.deviceId);
}

async function copyCurrentDevice() {
  if (!selectedDevice.value?.deviceId) return;
  await ds2Client.executeAndWait('copyDevice', {
    pathParams: { sceneId: sceneId.value, deviceId: selectedDevice.value.deviceId },
    body: { name: `${selectedDevice.value.saved.name} 副本` },
  });
  message.success('单台设备已复制（已分配新的唯一身份与端口）');
  await refreshScene();
}

async function requestDeleteDevice() {
  if (!selectedDevice.value?.deviceId) return;
  const target = selectedDevice.value;
  const plan = await ds2Client.preview('deleteDevice', {
    pathParams: { sceneId: sceneId.value, deviceId: target.deviceId! },
    revision: target.revision,
  });
  planObj.value = plan;
  planExec.value = async () => {
    await ds2Client.executeAndWait('deleteDevice', {
      pathParams: { sceneId: sceneId.value, deviceId: target.deviceId! },
      revision: target.revision,
      planId: plan.planId,
      confirm: 'DELETE',
    });
    message.success('设备已删除');
    await refreshScene();
  };
  planOpen.value = true;
}

async function executeConfirmedPlan() {
  if (!planExec.value) return;
  planLoading.value = true;
  try {
    await planExec.value();
    planOpen.value = false;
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

    <div class="grid grid-cols-1 lg:grid-cols-12 gap-4">
      <!-- Left: Device & NVR Channel Tree -->
      <aside class="lg:col-span-3 ds-card p-3 space-y-2 max-h-[76vh] overflow-y-auto ds-scroll-thin">
        <div class="text-xs font-semibold text-[var(--ds-text-muted)] px-1">
          当前场景设备树（{{ workspaceStore.devices.length }}）
        </div>
        <div v-if="workspaceStore.devices.length === 0" class="py-8 text-center ds-caption">
          暂无设备，请点击右上角「创建设备」
        </div>
        <div v-for="d in workspaceStore.devices" :key="d.deviceId" class="space-y-1">
          <button
            type="button"
            class="ds-pressable w-full px-2.5 py-2 rounded-lg text-left border-0 cursor-pointer flex items-center justify-between gap-2"
            :class="
              selectedDevice?.deviceId === d.deviceId
                ? 'bg-[var(--ds-primary-soft)] text-[var(--ds-primary)] font-medium'
                : 'bg-transparent hover:bg-black/5 dark:hover:bg-white/5'
            "
            @click="selectedDeviceId = d.deviceId || ''"
          >
            <span class="truncate text-sm">{{ d.saved.name }}</span>
            <a-tag :color="d.status.power === 'RUNNING' ? 'green' : 'default'" class="m-0 text-[11px]">
              {{ d.saved.kind }}
            </a-tag>
          </button>

          <!-- NVR or multi-channel sub-list -->
          <div
            v-if="selectedDevice?.deviceId === d.deviceId && (d.status.channels?.length || 0) > 1"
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
              @click="selectChannelFromTree(d.deviceId!, ch.channelId)"
            >
              <span class="truncate">{{ ch.name || ch.channelId }}</span>
              <span class="text-[10px] opacity-80">{{ ch.online ? '在线' : '离线' }}</span>
            </button>
          </div>
        </div>
      </aside>

      <!-- Center & Right: Device Operator Console -->
      <section v-if="selectedDevice" class="lg:col-span-9 space-y-4">
        <!-- Top Operator Header -->
        <div class="ds-card p-3.5 flex flex-wrap items-center justify-between gap-3">
          <div>
            <div class="flex items-center gap-2 flex-wrap">
              <span class="font-semibold text-base">{{ selectedDevice.saved.name }}</span>
              <a-tag :color="selectedDevice.status.power === 'RUNNING' ? 'green' : 'default'">
                {{ selectedDevice.status.power === 'RUNNING' ? '运行中' : '已关机' }}
              </a-tag>
              <a-tag v-if="selectedDevice.applyState === 'PENDING'" color="orange">有待生效配置</a-tag>
            </div>
            <div class="ds-caption ds-mono mt-0.5">
              GB: {{ selectedDevice.saved.identity?.gbId }} · SN: {{ selectedDevice.saved.identity?.serial }} ·
              当前通道: {{ selectedChannel ? selectedChannel.name || selectedChannel.channelId : '未在当前页选中' }}
            </div>
          </div>

          <div class="flex flex-wrap items-center gap-2">
            <a-button
              type="primary"
              ghost
              @click="
                router.push({
                  path: '/lab',
                  query: { deviceId: selectedDevice.deviceId, channelId: selectedChannel?.channelId },
                })
              "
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
              message="请选择通道：当前翻页后原选中通道不在本页，已锁定右侧通道操作以防误控上一页通道。"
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
                @click="selectedChannelId = ch.channelId"
                @dblclick="isNvr && toggleZoom(ch.channelId)"
              >
                <div class="flex items-center justify-between px-1.5 pb-1 text-xs">
                  <span class="truncate font-medium">
                    {{ ch.name || ch.channelId }}
                    <span class="ds-caption">({{ ch.source === 'IPC' ? '关联 IPC' : '内置虚拟' }})</span>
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
                  :device-id="selectedDevice.deviceId"
                  :device-name="selectedDevice.saved.name"
                  :channel-id="ch.channelId"
                  :channel-name="ch.name"
                  mode="LOCAL"
                  :online="ch.online && selectedDevice.status.power === 'RUNNING'"
                  :offline-reason="ch.issue?.message"
                  :auto-play="!isNvr && selectedDevice.status.power === 'RUNNING'"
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
                <a-button size="small" danger ghost @click="injectDisconnectFault">
                  <WifiOff class="w-3.5 h-3.5 inline mr-1" />
                  模拟断网
                </a-button>
                <a-button
                  size="small"
                  @click="
                    async () => {
                      await ds2Client.executeAndWait('power', {
                        pathParams: { sceneId, deviceId: selectedDevice!.deviceId! },
                        body: { action: 'RESTART' },
                      });
                      message.success('设备已重启（保留固有身份）');
                      await refreshScene();
                    }
                  "
                >
                  <Power class="w-3.5 h-3.5 inline mr-1" />
                  重启设备
                </a-button>
              </div>
            </div>

            <!-- PTZ only rendered for PTZ-capable devices/channels (AC-31) -->
            <PtzControlPanel
              v-if="hasPtzCapability && selectedDevice.deviceId"
              :scene-id="sceneId"
              :device-id="selectedDevice.deviceId"
              :channel-id="selectedChannel?.channelId || selectedChannelId"
              :ptz-state="selectedChannel?.ptz"
              :disabled="!selectedChannel"
              @updated="refreshScene"
            />

            <!-- Mobile Position Card only for MOBILE devices (AC-31) -->
            <div v-if="selectedDevice.saved.kind === 'MOBILE'" class="ds-card p-3.5 space-y-2">
              <div class="ds-section-title">移动设备位置与轨迹（WGS84）</div>
              <div class="grid grid-cols-3 gap-2 text-xs ds-mono bg-[var(--ds-canvas)] p-2 rounded-lg">
                <div>经度: {{ selectedDevice.status.position?.longitude ?? 120.1551 }}</div>
                <div>纬度: {{ selectedDevice.status.position?.latitude ?? 30.2741 }}</div>
                <div>点位: #{{ selectedDevice.status.position?.pointIndex ?? 0 }}</div>
              </div>
            </div>

            <!-- Active Faults Recovery -->
            <div v-if="activeFaults.length" class="ds-card p-3.5 space-y-2 border-amber-500/40">
              <div class="flex items-center gap-1.5 text-xs font-semibold text-amber-600">
                <ShieldAlert class="w-4 h-4" />
                生效中的受控故障（关闭实验室后仍可在此恢复）
              </div>
              <div
                v-for="f in activeFaults"
                :key="String(f.faultId)"
                class="flex items-center justify-between text-xs p-2 rounded bg-[var(--ds-canvas)]"
              >
                <span>{{ f.type }} · {{ f.scope }}</span>
                <a-button size="small" type="link" @click="recoverFault(String(f.faultId))">恢复</a-button>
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
    <TemplateManagerDrawer v-model:open="deviceTplOpen" kind="DEVICE" @select="() => (deviceTplOpen = false)" />
    <PlanConfirmModal
      v-model:open="planOpen"
      title="删除模拟设备"
      :plan="planObj"
      confirm-word="DELETE"
      :loading="planLoading"
      @confirm="executeConfirmedPlan"
    />
  </div>
</template>
