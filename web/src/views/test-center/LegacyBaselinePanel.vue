<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue';
import { message } from 'ant-design-vue';
import {
  fetchConsoleStatus,
  postConsoleInit,
  postConsoleStart,
  postConsoleStop,
  type LegacyConsoleStatus,
} from '@/api/legacy-console';

const status = ref<LegacyConsoleStatus | null>(null);
const connectivity = ref<'同步中' | '状态已同步' | '控制台接口未启用'>('同步中');
const busy = ref(false);
const mode = ref<'count' | 'ratio'>('count');

const form = reactive({
  gb: 2,
  onvif: 0,
  total: 2,
  gbWeight: 1,
  onvifWeight: 0,
  rate: 2,
  steady: 60,
});

// Deterministic GB tie-break matching legacy Compose smoke expectations
const previewCounts = computed(() => {
  if (mode.value === 'count') {
    return { gb: Math.max(0, Math.floor(form.gb || 0)), onvif: Math.max(0, Math.floor(form.onvif || 0)) };
  }
  const total = Math.max(0, Math.floor(form.total || 0));
  const gw = Math.max(0, Number(form.gbWeight || 0));
  const ow = Math.max(0, Number(form.onvifWeight || 0));
  if (gw + ow <= 0) return { gb: total, onvif: 0 };
  const gb = Math.ceil((total * gw) / (gw + ow));
  return { gb, onvif: Math.max(0, total - gb) };
});

const stateLabel = computed(() => {
  switch (status.value?.state) {
    case 'IDLE':
      return '空闲';
    case 'READY':
    case 'INITIALIZED':
      return '就绪';
    case 'STARTING':
    case 'RAMPING':
      return '启动中';
    case 'STEADY':
    case 'RUNNING':
      return '稳态维持';
    case 'INITIALIZING':
      return '初始化中';
    case 'DESTROYING':
    case 'DRAINING':
    case 'STOPPING':
      return '停止中';
    case 'DESTROYED':
      return '已销毁';
    default:
      return status.value?.state || '未连接';
  }
});

const localCleanupLabel = computed(() => {
  switch (status.value?.localCleanup) {
    case 'COMPLETE':
      return '已完成';
    case 'IN_PROGRESS':
    case 'PENDING':
      return '清理中';
    case 'INCOMPLETE':
    case 'FAILED':
      return '未完成';
    default:
      return status.value?.localCleanup || '已完成';
  }
});

const remoteCleanupLabel = computed(() => {
  switch (status.value?.remoteCleanup) {
    case 'NO_PENDING_ACK':
    case 'CONFIRMED':
      return '无待确认';
    case 'PENDING_ACK':
    case 'UNKNOWN':
    case 'UNCONFIRMED':
      return '存在待确认';
    default:
      return status.value?.remoteCleanup || '无待确认';
  }
});

const invalidSize = computed(() =>
  [form.steady, form.rate].some((v) => !Number.isInteger(v) || v < 1)
  || form.steady > 7200 || form.rate > 1000
  || previewCounts.value.gb + previewCounts.value.onvif < 1
  || (mode.value === 'count'
    ? [form.gb, form.onvif].some((v) => !Number.isInteger(v) || v < 0)
    : !Number.isInteger(form.total) || form.gbWeight < 0 || form.onvifWeight < 0 || form.gbWeight + form.onvifWeight <= 0),
);
const canInit = computed(() => !!status.value && !invalidSize.value && ['IDLE', 'DESTROYED'].includes(status.value.state));
const canStart = computed(() => status.value?.state === 'READY' || status.value?.state === 'INITIALIZED');
const canStop = computed(
  () =>
    status.value != null &&
    ['INITIALIZING', 'READY', 'INITIALIZED', 'STARTING', 'RAMPING', 'STEADY', 'RUNNING'].includes(status.value.state),
);

let pollTimer: ReturnType<typeof setInterval> | null = null;

async function poll() {
  try {
    status.value = await fetchConsoleStatus();
    connectivity.value = '状态已同步';
  } catch {
    connectivity.value = '控制台接口未启用';
  }
}

onMounted(() => {
  poll();
  pollTimer = setInterval(poll, 800);
});

onBeforeUnmount(() => {
  if (pollTimer) clearInterval(pollTimer);
});

async function handleInit() {
  busy.value = true;
  try {
    status.value = await postConsoleInit({
      gb: previewCounts.value.gb,
      onvif: previewCounts.value.onvif,
      rate: form.rate,
      steady: form.steady,
    });
  } catch (e) {
    message.error(e instanceof Error ? e.message : '初始化设备失败');
  } finally {
    busy.value = false;
  }
}

async function handleStart() {
  busy.value = true;
  try {
    status.value = await postConsoleStart();
  } catch (e) {
    message.error(e instanceof Error ? e.message : '启动压测失败');
  } finally {
    busy.value = false;
  }
}

async function handleStop() {
  busy.value = true;
  try {
    status.value = await postConsoleStop();
  } catch (e) {
    message.error(e instanceof Error ? e.message : '停止并销毁失败');
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <div class="space-y-4" data-testid="legacy-baseline-panel">
    <p class="ds-caption m-0">基线测试使用独立的本机国标上级和 ONVIF 探测器。要验证 Voglander，请切换到「专用压力测试」并选择对应平台。</p>
    <a-alert v-if="status?.error" type="error" :message="String(status.error)" />
    <div class="ds-card p-4 space-y-3">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <h2 class="text-base font-semibold m-0">配置设备规模</h2>
        <div class="flex items-center gap-2 text-xs">
          <a-tag :color="connectivity === '状态已同步' ? 'green' : 'default'" id="connectivity">{{ connectivity }}</a-tag>
          <a-tag color="blue" id="state-label">{{ stateLabel }}</a-tag>
        </div>
      </div>

      <div class="flex items-center gap-4 text-sm">
        <label class="inline-flex items-center gap-1.5 cursor-pointer">
          <input id="mode-count" v-model="mode" type="radio" value="count" />
          <span>按数量</span>
        </label>
        <label class="inline-flex items-center gap-1.5 cursor-pointer">
          <input id="mode-ratio" v-model="mode" type="radio" value="ratio" />
          <span>按比例</span>
        </label>
      </div>

      <div v-if="mode === 'count'" class="grid grid-cols-2 sm:grid-cols-4 gap-3">
        <label class="text-xs space-y-1 block">
          <span>GB28181 台数</span>
          <input id="gb" v-model.number="form.gb" type="number" min="0" class="w-full px-2.5 py-1.5 rounded border border-[var(--ds-border-strong)] bg-[var(--ds-surface)]" />
        </label>
        <label class="text-xs space-y-1 block">
          <span>ONVIF 台数</span>
          <input id="onvif" v-model.number="form.onvif" type="number" min="0" class="w-full px-2.5 py-1.5 rounded border border-[var(--ds-border-strong)] bg-[var(--ds-surface)]" />
        </label>
        <label class="text-xs space-y-1 block">
          <span>启动速率 (/s)</span>
          <input id="rate" v-model.number="form.rate" type="number" min="1" class="w-full px-2.5 py-1.5 rounded border border-[var(--ds-border-strong)] bg-[var(--ds-surface)]" />
        </label>
        <label class="text-xs space-y-1 block">
          <span>稳态时长 (s)</span>
          <input id="steady" v-model.number="form.steady" type="number" min="1" class="w-full px-2.5 py-1.5 rounded border border-[var(--ds-border-strong)] bg-[var(--ds-surface)]" />
        </label>
      </div>

      <div v-else class="grid grid-cols-2 sm:grid-cols-5 gap-3">
        <label class="text-xs space-y-1 block">
          <span>总台数</span>
          <input id="total" v-model.number="form.total" type="number" min="0" class="w-full px-2.5 py-1.5 rounded border border-[var(--ds-border-strong)] bg-[var(--ds-surface)]" />
        </label>
        <label class="text-xs space-y-1 block">
          <span>GB 权重</span>
          <input id="gb-weight" v-model.number="form.gbWeight" type="number" min="0" class="w-full px-2.5 py-1.5 rounded border border-[var(--ds-border-strong)] bg-[var(--ds-surface)]" />
        </label>
        <label class="text-xs space-y-1 block">
          <span>ONVIF 权重</span>
          <input id="onvif-weight" v-model.number="form.onvifWeight" type="number" min="0" class="w-full px-2.5 py-1.5 rounded border border-[var(--ds-border-strong)] bg-[var(--ds-surface)]" />
        </label>
        <label class="text-xs space-y-1 block">
          <span>启动速率 (/s)</span>
          <input id="rate" v-model.number="form.rate" type="number" min="1" class="w-full px-2.5 py-1.5 rounded border border-[var(--ds-border-strong)] bg-[var(--ds-surface)]" />
        </label>
        <label class="text-xs space-y-1 block">
          <span>稳态时长 (s)</span>
          <input id="steady" v-model.number="form.steady" type="number" min="1" class="w-full px-2.5 py-1.5 rounded border border-[var(--ds-border-strong)] bg-[var(--ds-surface)]" />
        </label>
      </div>

      <p v-if="invalidSize" class="ds-caption" role="alert">请检查设备数和权重，速率范围为 1–1000，稳态时长为 1–7200 秒。</p>
      <div class="flex flex-wrap items-center justify-between gap-2 pt-2 border-t border-[var(--ds-border)] text-xs">
        <div class="ds-mono">
          预计分配：GB <strong id="gb-preview">{{ previewCounts.gb }}</strong> · ONVIF
          <strong id="onvif-preview">{{ previewCounts.onvif }}</strong>
        </div>
        <div class="flex flex-wrap gap-2">
          <a-button :loading="busy" :disabled="!canInit" @click="handleInit">初始化设备</a-button>
          <a-button type="primary" :disabled="!canStart" :loading="busy" @click="handleStart">启动压测</a-button>
          <a-button id="stop" danger :disabled="!canStop" :loading="busy" @click="handleStop">停止并销毁</a-button>
        </div>
      </div>
    </div>

    <!-- Live Metrics & Cleanup Evidence -->
    <div class="grid grid-cols-2 sm:grid-cols-4 gap-3">
      <div class="ds-card p-3">
        <div class="ds-caption">已初始化</div>
        <div id="metric-initialized" class="text-xl font-semibold ds-mono">{{ status?.initialized ?? 0 }}</div>
      </div>
      <div class="ds-card p-3">
        <div class="ds-caption">已注册</div>
        <div id="metric-registered" class="text-xl font-semibold ds-mono text-emerald-600">{{ status?.registered ?? 0 }}</div>
      </div>
      <div class="ds-card p-3">
        <div class="ds-caption">失败</div>
        <div id="metric-failed" class="text-xl font-semibold ds-mono text-red-600">{{ status?.failed ?? 0 }}</div>
      </div>
      <div class="ds-card p-3">
        <div class="ds-caption">已释放</div>
        <div id="metric-released" class="text-xl font-semibold ds-mono">{{ status?.released ?? 0 }}</div>
      </div>
      <div class="ds-card p-3">
        <div class="ds-caption">远端待确认</div>
        <div id="metric-remoteUnconfirmed" class="text-xl font-semibold ds-mono">{{ status?.remoteUnconfirmed ?? 0 }}</div>
      </div>
      <div class="ds-card p-3">
        <div class="ds-caption">已分配资源</div>
        <div id="metric-allocated" class="text-xl font-semibold ds-mono">{{ status?.allocated ?? 0 }}</div>
      </div>
      <div class="ds-card p-3">
        <div class="ds-caption">在途请求</div>
        <div id="metric-inFlight" class="text-xl font-semibold ds-mono">{{ status?.inFlight ?? 0 }}</div>
      </div>
      <div class="ds-card p-3 text-xs space-y-1">
        <div>本地清理：<strong id="localCleanup">{{ localCleanupLabel }}</strong></div>
        <div>远端清理：<strong id="remoteCleanup">{{ remoteCleanupLabel }}</strong></div>
      </div>
    </div>
  </div>
</template>
