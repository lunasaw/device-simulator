<script setup lang="ts">
import {
  AlertTriangle,
  FlaskConical,
  LayoutGrid,
  List as ListIcon,
  Play,
  Plus,
  Power,
  RefreshCw,
  Settings2,
  Sparkles,
} from 'lucide-vue-next';
import { computed, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import { message } from 'ant-design-vue';
import { ds2Client } from '@/api/ds2';
import type { DS2Device, DS2WorkspaceAlert } from '@/api/types';
import DeviceCreateDrawer from '@/components/DeviceCreateDrawer.vue';
import PreviewPlayer from '@/components/PreviewPlayer.vue';
import { useInstanceStore } from '@/stores/instance';
import { resolveWorkbenchLayout, useSceneStore, type WorkbenchViewPref } from '@/stores/scene';
import { useUiStore } from '@/stores/ui';
import { useWorkspaceStore } from '@/stores/workspace';

const router = useRouter();
const instanceStore = useInstanceStore();
const sceneStore = useSceneStore();
const workspaceStore = useWorkspaceStore();
const uiStore = useUiStore();

const createDrawerOpen = ref(false);
const playingCardIds = ref<Record<string, boolean>>({});
const selectedRowKeys = ref<string[]>([]);
const busyDeviceId = ref<string | null>(null);

const sceneId = computed(() => sceneStore.currentSceneId);
const filters = computed(() => workspaceStore.getFilters(sceneId.value || 'default'));
const viewPref = computed<WorkbenchViewPref>({
  get: () => sceneStore.getViewPref(sceneId.value),
  set: (v) => sceneStore.setViewPref(v, sceneId.value),
});

// Page Decision 01 & 17: layout depends ONLY on configured device count (NVR = 1 device)
const configuredCount = computed(() => workspaceStore.devices.length);
const effectiveLayout = computed(() => resolveWorkbenchLayout(viewPref.value, configuredCount.value));
// Same guard as ProtocolLabView: the console-only entry has no /sim/v2 mount, so v2 writes can only 404.
const v2Unavailable = computed(() => instanceStore.entryMode === 'console' && !instanceStore.offlineMock);

// Real DS2 contract (DeviceService.toDeviceView / models.py) uses power=ON|OFF|STARTING|STOPPING|LOST|FAILED,
// status.deviceId, status.bindings, status.onvif and per-channel activeStreams. Legacy mock fixtures use
// power=RUNNING|STOPPED, top-level deviceId, status.uppers, status.onvifState and status.activeStreams.
interface UpperBindingView {
  bindingId: string;
  peerId: string;
  peerName?: string;
  state: string;
  issue?: DS2Device['status']['issue'];
}

function deviceIdOf(d: DS2Device): string {
  return d.status?.deviceId || d.deviceId || '';
}

function powerOf(d: DS2Device): string {
  return String(d.status?.power || 'OFF');
}

function isDeviceRunning(d: DS2Device): boolean {
  const p = powerOf(d);
  return p === 'ON' || p === 'RUNNING';
}

function powerLabel(d: DS2Device): string {
  switch (powerOf(d)) {
    case 'ON':
    case 'RUNNING':
      return '运行中';
    case 'STARTING':
      return '启动中';
    case 'STOPPING':
      return '停止中';
    case 'LOST':
      return '已失联';
    case 'FAILED':
      return '启动失败';
    default:
      return '已关机';
  }
}

function powerTagColor(d: DS2Device): string {
  switch (powerOf(d)) {
    case 'ON':
    case 'RUNNING':
      return 'green';
    case 'STARTING':
      return 'blue';
    case 'STOPPING':
      return 'orange';
    case 'LOST':
    case 'FAILED':
      return 'red';
    default:
      return 'default';
  }
}

function upperBindingsOf(d: DS2Device): UpperBindingView[] {
  const status = d.status as Record<string, unknown> | undefined;
  const list = Array.isArray(status?.bindings)
    ? status.bindings
    : Array.isArray(status?.uppers)
      ? status.uppers
      : [];
  return list as UpperBindingView[];
}

function onvifStateOf(d: DS2Device): string {
  const status = d.status as Record<string, unknown> | undefined;
  if (typeof status?.onvif === 'string') return status.onvif;
  if (typeof status?.onvifState === 'string') return status.onvifState;
  return 'STOPPED';
}

function onvifLabel(state: string): string {
  switch (state) {
    case 'READY':
      return '就绪';
    case 'STARTING':
      return '启动中';
    case 'STOPPING':
      return '停止中';
    case 'FAILED':
      return '启动失败';
    default:
      return '未启动';
  }
}

function activeStreamsOf(d: DS2Device): number {
  if (typeof d.status?.activeStreams === 'number') return d.status.activeStreams;
  return (d.status?.channels || []).reduce((sum, ch) => sum + (ch.activeStreams || 0), 0);
}

function channelNameOf(d: DS2Device, channelId?: string): string | undefined {
  if (!channelId) return undefined;
  const statusCh = (d.status?.channels || []).find((c) => c.channelId === channelId);
  if (statusCh?.name) return statusCh.name;
  const savedCh = (d.saved?.channels || []).find((c) => c.channelId === channelId);
  return savedCh?.name || channelId;
}

function isChannelOnline(d: DS2Device, channelId?: string): boolean {
  if (!isDeviceRunning(d)) return false;
  if (!channelId) return true;
  const ch = (d.status?.channels || []).find((c) => c.channelId === channelId);
  return ch ? ch.online !== false : true;
}

const filteredDevices = computed(() => {
  const f = filters.value;
  const kw = f.keyword.trim().toLowerCase();
  return workspaceStore.devices.filter((d) => {
    if (kw && !d.saved.name.toLowerCase().includes(kw) && !deviceIdOf(d).toLowerCase().includes(kw)) {
      return false;
    }
    if (f.groupId && !(d.saved.groupIds || []).includes(f.groupId)) return false;
    if (f.protocol && !(d.saved.protocols || []).includes(f.protocol)) return false;
    if (f.statusFilter === 'RUNNING' && !isDeviceRunning(d)) return false;
    if (f.statusFilter === 'STOPPED' && isDeviceRunning(d)) return false;
    if (f.statusFilter === 'ALERT' && !hasDeviceAlert(d)) return false;
    return true;
  });
});

const hasActiveFilter = computed(() => {
  const f = filters.value;
  return Boolean(f.keyword || f.groupId || f.protocol || f.statusFilter !== 'ALL');
});

const singleDevice = computed(() => workspaceStore.devices[0] || null);
const singleChannelId = ref('');

watch(
  () => (singleDevice.value ? deviceIdOf(singleDevice.value) : ''),
  () => {
    singleChannelId.value = singleDevice.value?.status.channels?.[0]?.channelId || '';
  },
  { immediate: true },
);

watch(
  () => sceneId.value,
  async (id) => {
    if (id) {
      playingCardIds.value = {};
      selectedRowKeys.value = [];
      await workspaceStore.refresh(id);
    }
  },
  { immediate: true },
);

function hasDeviceAlert(d: DS2Device): boolean {
  if (d.status.issue) return true;
  const p = powerOf(d);
  if (p === 'LOST' || p === 'FAILED') return true;
  if (upperBindingsOf(d).some((u) => u.state === 'REJECTED' || u.state === 'EXPIRED' || u.issue)) return true;
  if ((d.status.channels || []).some((c) => !c.online || c.issue)) return true;
  return false;
}

function summarizeDeviceStatus(d: DS2Device): string {
  const parts: string[] = [powerLabel(d)];
  for (const u of upperBindingsOf(d)) {
    const label =
      u.state === 'REGISTERED'
        ? '已注册'
        : u.state === 'REJECTED'
          ? '鉴权失败'
          : u.state === 'MANUAL_OFF'
            ? '已手动注销'
            : u.state;
    parts.push(`${u.peerName || u.peerId}${label}`);
  }
  if ((d.saved.protocols || []).includes('ONVIF')) {
    parts.push(`ONVIF ${onvifLabel(onvifStateOf(d))}`);
  }
  parts.push(`出流 ${activeStreamsOf(d)} 路`);
  return parts.join(' · ');
}

async function togglePower(d: DS2Device) {
  const devId = deviceIdOf(d);
  if (!devId) return;
  busyDeviceId.value = devId;
  try {
    const action = isDeviceRunning(d) ? 'STOP' : 'START';
    await ds2Client.executeAndWait('power', {
      pathParams: { sceneId: sceneId.value, deviceId: devId },
      body: { action },
    });
    await workspaceStore.refresh(sceneId.value);
    message.success(`${d.saved.name} 已${action === 'START' ? '开机' : '关机'}`);
  } catch (e) {
    message.error(e instanceof Error ? e.message : '操作失败');
  } finally {
    busyDeviceId.value = null;
  }
}

async function retryUpperRegistration(d: DS2Device, bindingId: string) {
  const devId = deviceIdOf(d);
  if (!devId) return;
  try {
    await ds2Client.executeAndWait('registration', {
      pathParams: { sceneId: sceneId.value, deviceId: devId, bindingId },
      body: { action: 'REGISTER' },
    });
    message.success('已重新发起该上级注册（其他正常连接保持不变）');
    await workspaceStore.refresh(sceneId.value);
  } catch (e) {
    message.error(e instanceof Error ? e.message : '重试注册失败');
  }
}

function jumpToRuntimeConflict(alert: DS2WorkspaceAlert) {
  // Page Decision 15 / AC-70: keep currentSceneId and Workbench filters untouched!
  uiStore.setReturnBanner({
    label: `来自工作台「${sceneStore.currentScene?.name || sceneId.value}」的冲突定位（原视图与筛选条件已保留）`,
    to: '/workbench',
  });
  router.push({
    path: '/runtime',
    query: {
      tab: 'ports',
      port: alert.port ? String(alert.port) : undefined,
      ownerSceneId: alert.ownerSceneId,
    },
  });
}

function openDeviceDetail(d: DS2Device) {
  router.push({ path: '/devices', query: { deviceId: deviceIdOf(d) } });
}

function openDeviceLab(d: DS2Device) {
  router.push({
    path: '/lab',
    query: {
      deviceId: deviceIdOf(d),
      channelId: d.status.channels?.[0]?.channelId,
    },
  });
}

async function startQuickTemplateDemo(protocol: 'GB28181' | 'ONVIF') {
  if (v2Unavailable.value) return;
  try {
    const res = await sceneStore.startDemo(protocol, instanceStore.viewId);
    router.push({ path: '/lab', query: res.labId ? { labId: res.labId } : undefined });
  } catch (e) {
    message.error(e instanceof Error ? e.message : '启动体验失败');
  }
}

const listColumns = [
  { title: '设备名称', key: 'name', dataIndex: ['saved', 'name'] },
  { title: '类型', key: 'kind', width: 96 },
  { title: '协议与连接状态', key: 'status' },
  { title: '端口 / 地址', key: 'network', width: 170 },
  { title: '操作', key: 'actions', width: 220 },
];
</script>

<template>
  <div class="space-y-4">
    <!-- Top Bar: Title, Adaptive View Switcher (自动|卡片|列表), Create Device -->
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="ds-page-title">工作台</h1>
        <p class="ds-caption m-0 mt-0.5">
          当前场景共 {{ configuredCount }} 台已配置设备（每台 NVR 计 1 台） · 运行中
          {{ workspaceStore.workspace?.running ?? 0 }} · 活跃出流 {{ workspaceStore.workspace?.activeStreams ?? 0 }} 路
        </p>
      </div>

      <div class="flex flex-wrap items-center gap-2">
        <a-segmented
          v-model:value="viewPref"
          data-testid="workbench-view-switcher"
          :options="[
            { label: '自动', value: 'auto' },
            { label: '卡片', value: 'card' },
            { label: '列表', value: 'list' },
          ]"
        />
        <a-button @click="workspaceStore.refresh(sceneId)">
          <RefreshCw class="w-3.5 h-3.5 inline mr-1" />
          刷新
        </a-button>
        <a-button
          type="primary"
          data-testid="workbench-create-device"
          :disabled="v2Unavailable"
          @click="createDrawerOpen = true"
        >
          <Plus class="w-4 h-4 inline mr-1" />
          创建设备
        </a-button>
      </div>
    </div>

    <a-alert
      v-if="v2Unavailable"
      type="warning"
      show-icon
      message="统一控制台未挂载设备实例接口，立即体验与创建设备不可用"
      description="立即体验和创建设备依赖设备实例的 /sim/v2 控制接口。请在以 --web 启动的设备实例控制台中使用（README 示例为 http://127.0.0.1:19760/）。本控制台提供单设备演示与压测入口。"
      data-testid="workbench-v2-unavailable"
    />

    <!-- Page Decision 15: Global/Cross-Scene Conflict Alerts Affecting Current Scene -->
    <div v-if="workspaceStore.workspace?.alerts?.length" class="space-y-2">
      <a-alert
        v-for="al in workspaceStore.workspace.alerts"
        :key="al.id || al.message"
        :type="al.level === 'ERROR' ? 'error' : 'warning'"
        show-icon
        :message="al.message"
        data-testid="workbench-alert"
      >
        <template #action>
          <a-button
            v-if="al.port"
            size="small"
            type="link"
            data-testid="jump-port-conflict-btn"
            @click="jumpToRuntimeConflict(al)"
          >
            查看占用详情
          </a-button>
          <a-button
            v-else-if="al.deviceId"
            size="small"
            type="link"
            @click="router.push({ path: '/devices', query: { deviceId: al.deviceId } })"
          >
            定位设备
          </a-button>
        </template>
      </a-alert>
    </div>

    <!-- Filter Bar (shown whenever scene has devices; never forces layout change) -->
    <div v-if="configuredCount > 0" class="ds-card p-3 flex flex-wrap items-center gap-2">
      <a-input-search
        v-model:value="filters.keyword"
        placeholder="搜索设备名或 ID"
        class="w-full sm:w-56"
        allow-clear
        data-testid="workbench-search-input"
      />
      <a-select v-model:value="filters.groupId" placeholder="全部分组" allow-clear class="w-36">
        <a-select-option v-for="g in workspaceStore.groups" :key="g.groupId" :value="g.groupId">
          {{ g.name }}
        </a-select-option>
      </a-select>
      <a-select v-model:value="filters.protocol" placeholder="全部协议" allow-clear class="w-32">
        <a-select-option value="GB28181">GB28181</a-select-option>
        <a-select-option value="ONVIF">ONVIF</a-select-option>
      </a-select>
      <a-select v-model:value="filters.statusFilter" class="w-32">
        <a-select-option value="ALL">全部状态</a-select-option>
        <a-select-option value="RUNNING">运行中</a-select-option>
        <a-select-option value="STOPPED">已关机</a-select-option>
        <a-select-option value="ALERT">存在异常</a-select-option>
      </a-select>
      <a-button v-if="hasActiveFilter" type="link" size="small" @click="workspaceStore.resetFilters(sceneId)">
        清除筛选
      </a-button>
    </div>

    <!-- Loading / Error States (Never misread loading as empty first-time view) -->
    <a-spin v-if="workspaceStore.loading && configuredCount === 0" class="w-full py-16" tip="加载场景状态中…" />
    <a-alert v-else-if="workspaceStore.error" type="error" show-icon :message="workspaceStore.error">
      <template #action>
        <a-button size="small" @click="workspaceStore.refresh(sceneId)">重试</a-button>
      </template>
    </a-alert>

    <!-- Layout 1: Empty Scene Guidance (0 configured devices) -->
    <div
      v-else-if="effectiveLayout === 'empty'"
      class="ds-card p-6 md:p-10 text-center space-y-5"
      data-testid="workbench-empty-view"
    >
      <div class="inline-flex items-center justify-center w-12 h-12 rounded-2xl bg-[var(--ds-primary-soft)] text-[var(--ds-primary)]">
        <Sparkles class="w-6 h-6" />
      </div>
      <div class="space-y-1.5 max-w-xl mx-auto">
        <h2 class="text-lg font-semibold m-0">当前场景尚无模拟设备</h2>
        <p class="ds-caption m-0">
          打开空场景不会自动创建设备。你可以直接启动独立体验环境验证协议，或按模板创建长期维护的双协议设备。
        </p>
      </div>
      <div class="flex flex-wrap justify-center gap-3">
        <a-button
          type="primary"
          size="large"
          data-testid="workbench-demo-gb"
          :disabled="v2Unavailable"
          @click="startQuickTemplateDemo('GB28181')"
        >
          <Play class="w-4 h-4 inline mr-1" />
          立即体验 GB28181
        </a-button>
        <a-button
          size="large"
          data-testid="workbench-demo-onvif"
          :disabled="v2Unavailable"
          @click="startQuickTemplateDemo('ONVIF')"
        >
          <Play class="w-4 h-4 inline mr-1" />
          立即体验 ONVIF
        </a-button>
        <a-button size="large" :disabled="v2Unavailable" @click="createDrawerOpen = true">
          <Plus class="w-4 h-4 inline mr-1" />
          创建设备
        </a-button>
        <a-button size="large" @click="router.push('/scenes')">导入或选用场景模板</a-button>
      </div>
    </div>

    <!-- Layout 2: Single-Device Direct Console (1 configured device, auto-preview current channel) -->
    <div
      v-else-if="effectiveLayout === 'single' && singleDevice"
      class="grid grid-cols-1 lg:grid-cols-12 gap-4"
      data-testid="workbench-single-view"
    >
      <div class="lg:col-span-7 ds-card p-4 space-y-3">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div>
            <div class="flex items-center gap-2">
              <span class="font-semibold text-base">{{ singleDevice.saved.name }}</span>
              <a-tag :color="powerTagColor(singleDevice)" data-testid="workbench-single-power-tag">
                {{ powerLabel(singleDevice) }}
              </a-tag>
            </div>
            <div class="ds-caption mt-0.5">{{ summarizeDeviceStatus(singleDevice) }}</div>
          </div>
          <a-select
            v-if="(singleDevice.status.channels?.length || 0) > 1"
            v-model:value="singleChannelId"
            class="w-44"
            size="small"
          >
            <a-select-option
              v-for="ch in singleDevice.status.channels"
              :key="ch.channelId"
              :value="ch.channelId"
            >
              {{ channelNameOf(singleDevice, ch.channelId) }}
            </a-select-option>
          </a-select>
        </div>

        <PreviewPlayer
          :scene-id="sceneId"
          :device-id="deviceIdOf(singleDevice)"
          :device-name="singleDevice.saved.name"
          :channel-id="singleChannelId"
          :channel-name="channelNameOf(singleDevice, singleChannelId)"
          mode="LOCAL"
          :online="isChannelOnline(singleDevice, singleChannelId)"
          :auto-play="isChannelOnline(singleDevice, singleChannelId)"
        />
      </div>

      <div class="lg:col-span-5 ds-card p-4 space-y-4">
        <div class="ds-section-title">快捷控制与连接状态</div>
        <div class="flex flex-wrap gap-2">
          <a-button
            :type="isDeviceRunning(singleDevice) ? 'default' : 'primary'"
            :loading="busyDeviceId === deviceIdOf(singleDevice)"
            data-testid="workbench-single-power-btn"
            @click="togglePower(singleDevice)"
          >
            <Power class="w-3.5 h-3.5 inline mr-1" />
            {{ isDeviceRunning(singleDevice) ? '关机' : '开机' }}
          </a-button>
          <a-button type="primary" ghost @click="openDeviceLab(singleDevice)">
            <FlaskConical class="w-3.5 h-3.5 inline mr-1" />
            进入协议调试
          </a-button>
          <a-button @click="openDeviceDetail(singleDevice)">
            <Settings2 class="w-3.5 h-3.5 inline mr-1" />
            设备详情与配置
          </a-button>
        </div>

        <div class="space-y-2">
          <div class="text-xs font-medium text-[var(--ds-text-muted)]">国标上级连接</div>
          <div
            v-for="u in upperBindingsOf(singleDevice)"
            :key="u.bindingId"
            class="p-2.5 rounded-lg border border-[var(--ds-border)] flex items-center justify-between gap-2"
          >
            <div class="min-w-0">
              <div class="text-sm font-medium truncate">{{ u.peerName || u.peerId }}</div>
              <div class="ds-caption">{{ u.issue?.message || `状态: ${u.state}` }}</div>
            </div>
            <a-button
              v-if="u.state !== 'REGISTERED'"
              size="small"
              type="link"
              @click="retryUpperRegistration(singleDevice, u.bindingId)"
            >
              重试注册
            </a-button>
            <a-tag v-else color="green" class="m-0">已注册</a-tag>
          </div>
        </div>
      </div>
    </div>

    <!-- Filtered Empty Result -->
    <div v-else-if="filteredDevices.length === 0" class="ds-card p-8 text-center space-y-2">
      <div class="text-sm font-medium">没有符合筛选条件的设备</div>
      <a-button type="link" @click="workspaceStore.resetFilters(sceneId)">清除筛选</a-button>
    </div>

    <!-- Layout 3: Card Grid (2-8 devices or manual card view; static preview until clicked) -->
    <div
      v-else-if="effectiveLayout === 'card'"
      class="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-3 gap-4"
      data-testid="workbench-card-view"
    >
      <div
        v-for="d in filteredDevices"
        :key="deviceIdOf(d)"
        class="ds-card ds-card-interactive p-3.5 flex flex-col gap-3"
        :class="hasDeviceAlert(d) ? 'border-amber-500/60' : ''"
      >
        <div class="flex items-start justify-between gap-2">
          <div class="min-w-0">
            <div class="flex items-center gap-1.5">
              <AlertTriangle v-if="hasDeviceAlert(d)" class="w-4 h-4 text-amber-500 shrink-0" />
              <span class="font-semibold truncate">{{ d.saved.name }}</span>
            </div>
            <div class="ds-caption truncate mt-0.5">{{ summarizeDeviceStatus(d) }}</div>
          </div>
          <a-tag :color="powerTagColor(d)" class="m-0 shrink-0">
            {{ d.saved.kind }} · {{ powerLabel(d) }}
          </a-tag>
        </div>

        <!-- Page Decision 16: Cards default to static preview; clicking plays ONLY this card -->
        <PreviewPlayer
          :scene-id="sceneId"
          :device-id="deviceIdOf(d)"
          :device-name="d.saved.name"
          :channel-id="d.status.channels?.[0]?.channelId"
          :channel-name="channelNameOf(d, d.status.channels?.[0]?.channelId)"
          mode="LOCAL"
          :online="isChannelOnline(d, d.status.channels?.[0]?.channelId)"
          :auto-play="Boolean(playingCardIds[deviceIdOf(d)])"
          compact
        />

        <!-- Failed upper bindings surface retry right beside the failed peer (AC-25) -->
        <div
          v-for="u in upperBindingsOf(d).filter((x) => x.state === 'REJECTED' || x.issue)"
          :key="u.bindingId"
          class="px-2.5 py-1.5 rounded-lg bg-red-500/10 text-xs flex items-center justify-between gap-2"
        >
          <span class="text-red-600 dark:text-red-400 truncate">
            {{ u.peerName || u.peerId }}：{{ u.issue?.message || u.state }}
          </span>
          <a-button size="small" type="link" class="p-0 h-auto" @click="retryUpperRegistration(d, u.bindingId)">
            重试
          </a-button>
        </div>

        <div class="flex items-center justify-between gap-2 pt-1 border-t border-[var(--ds-border)]">
          <div class="flex items-center gap-1.5">
            <a-button size="small" :loading="busyDeviceId === deviceIdOf(d)" @click="togglePower(d)">
              {{ isDeviceRunning(d) ? '关机' : '开机' }}
            </a-button>
            <a-button size="small" type="primary" ghost @click="openDeviceLab(d)">协议调试</a-button>
          </div>
          <a-button size="small" type="link" @click="openDeviceDetail(d)">详情</a-button>
        </div>
      </div>
    </div>

    <!-- Layout 4: Table List (9+ devices or manual list view; never auto-plays preview) -->
    <div v-else class="ds-card p-3" data-testid="workbench-list-view">
      <a-table
        :data-source="filteredDevices"
        :columns="listColumns"
        :row-key="(r: DS2Device) => deviceIdOf(r) || r.saved.name"
        :pagination="{ pageSize: 20, showSizeChanger: false }"
        size="middle"
        :scroll="{ x: 780 }"
      >
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'name'">
            <div class="flex items-center gap-1.5">
              <AlertTriangle v-if="hasDeviceAlert(record)" class="w-3.5 h-3.5 text-amber-500 shrink-0" />
              <a class="font-medium" @click="openDeviceDetail(record)">{{ record.saved.name }}</a>
            </div>
            <div class="ds-caption ds-mono">{{ record.saved.identity?.gbId || deviceIdOf(record) }}</div>
          </template>
          <template v-else-if="column.key === 'kind'">
            <a-tag>{{ record.saved.kind }}</a-tag>
          </template>
          <template v-else-if="column.key === 'status'">
            <div class="text-xs">{{ summarizeDeviceStatus(record) }}</div>
            <div
              v-for="u in upperBindingsOf(record).filter((x) => x.state === 'REJECTED' || x.issue)"
              :key="u.bindingId"
              class="text-xs text-red-600 mt-0.5 flex items-center gap-2"
            >
              <span>{{ u.peerName || u.peerId }}: {{ u.issue?.message || u.state }}</span>
              <a-button size="small" type="link" class="p-0 h-auto" @click="retryUpperRegistration(record, u.bindingId)">
                重试
              </a-button>
            </div>
          </template>
          <template v-else-if="column.key === 'network'">
            <span class="ds-mono text-xs">
              {{ record.saved.network?.bindIp || '127.0.0.1' }}:{{ record.saved.network?.sipPort || '-' }}
            </span>
          </template>
          <template v-else-if="column.key === 'actions'">
            <div class="flex items-center gap-1">
              <a-button size="small" :loading="busyDeviceId === deviceIdOf(record)" @click="togglePower(record)">
                {{ isDeviceRunning(record) ? '关机' : '开机' }}
              </a-button>
              <a-button size="small" type="primary" ghost @click="openDeviceLab(record)">调试</a-button>
              <a-button size="small" type="link" @click="openDeviceDetail(record)">详情</a-button>
            </div>
          </template>
        </template>
      </a-table>
    </div>

    <DeviceCreateDrawer
      v-model:open="createDrawerOpen"
      :scene-id="sceneId"
      @created="() => workspaceStore.refresh(sceneId)"
    />
  </div>
</template>
