<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { ds2Api } from '@/api/ds2';
import type { DS2Issue, DS2ListResponse, DS2Task } from '@/api/types';
import { describeTestCenterError } from './pressureReadiness';

interface Sample {
  online?: number;
  registered?: number;
  heartbeatAcks?: number;
  reconnects?: number;
  requests?: number;
  accepted?: number;
  concurrency?: number;
  requestConcurrency?: number;
  requestedConcurrency?: number;
  attemptedPerSecond?: number;
  successRate?: number;
  p50Ms?: number;
  p95Ms?: number;
  p99Ms?: number;
  firstPackets?: number;
  firstFrames?: number;
  receiverObservation?: string;
  sampleAt?: string;
  resources?: {
    cpuPercent?: number;
    memoryBytes?: number;
    bandwidthKbps?: number;
    activeStreams?: number;
    portsUsed?: number;
    warnings?: DS2Issue[];
  };
}

interface Item {
  itemId: string;
  ordinal: number;
  state: string;
  target?: { id: string };
  device?: { bindings?: Array<{ gbId?: string }> };
  allocation?: { identity?: { gbId?: string; serial?: string; onvifUuid?: string } };
  issue?: DS2Issue;
  stages?: Array<{ phase: string; state: string; elapsedMs?: number }>;
  cleanup?: DS2Task['cleanup'];
}

const props = defineProps<{ task: DS2Task }>();
const latest = computed(() => props.task.latest as Sample | undefined);
const usage = computed(() => latest.value?.resources);
const load = computed(() => props.task.pressure?.load as { durationSeconds?: number; ratePerSecond?: number; action?: string; mode?: string } | undefined);
const passive = computed(() => load.value?.mode === 'PASSIVE');
const media = computed(() => ['LIVE', 'STOP'].includes(load.value?.action ?? ''));
const elapsed = computed(() => {
  const end = props.task.endedAt || latest.value?.sampleAt;
  if (!end || !props.task.startedAt) return '—';
  const seconds = (Date.parse(end) - Date.parse(props.task.startedAt)) / 1000;
  return Number.isFinite(seconds) ? Math.max(0, seconds).toFixed(1) : '—';
});
const details = ref(false);
const failedOnly = ref(false);
const rows = ref<Item[]>([]);
const error = ref('');
const loading = ref(false);
const next = ref<string>();
const soapAddresses = ref<Record<string, string>>({});
const showEndpoints = computed(() => props.task.pressure?.role === 'ONVIF_DEVICE' && !props.task.endedAt);
interface Port { ip: string; port: number; purpose: string; owners: Array<{ kind: string; id: string }> }

async function readAddresses(ticket: number) {
  const endpoints: Record<string, string> = {};
  const visible = new Set(rows.value.map((r) => r.target?.id).filter(Boolean));
  let cursor: string | undefined;
  do {
    const page: DS2ListResponse<Port> = await ds2Api.ports({
      query: { sceneId: props.task.sceneId, transport: 'TCP', limit: 200, cursor },
    });
    if (ticket !== seq) return;
    for (const entry of page.items) {
      if (entry.purpose !== 'ONVIF_SOAP') continue;
      for (const owner of entry.owners) {
        if (owner.kind === 'DEVICE' && visible.has(owner.id)) {
          endpoints[owner.id] = `http://${entry.ip}:${entry.port}/onvif/device_service`;
        }
      }
    }
    cursor = page.nextCursor;
  } while (cursor && Object.keys(endpoints).length < visible.size);
  soapAddresses.value = endpoints;
}
let seq = 0;
async function readItems(append = false) {
  const ticket = ++seq;
  loading.value = true;
  error.value = '';
  try {
    const page = await ds2Api.taskItems<DS2ListResponse<Item>>({
      pathParams: { sceneId: props.task.sceneId, taskId: props.task.taskId },
      query: { limit: 50, cursor: append ? next.value : undefined, failedOnly: failedOnly.value || undefined },
    });
    if (seq !== ticket) return;
    rows.value = append ? [...rows.value, ...page.items] : page.items;
    next.value = page.nextCursor;
    if (showEndpoints.value) await readAddresses(ticket);
  } catch (e) {
    if (seq === ticket) error.value = describeTestCenterError(e, '读取压测明细失败');
  } finally {
    if (seq === ticket) loading.value = false;
  }
}
watch(() => latest.value?.sampleAt, () => {
  if (details.value && showEndpoints.value && !loading.value && rows.value.length <= 50
    && Object.keys(soapAddresses.value).length < props.task.counts.planned) void readItems();
});
watch([details, failedOnly, () => props.task.state], () => {
  if (details.value) void readItems();
});
</script>

<template>
  <section class="space-y-2 text-xs" data-testid="pressure-evidence">
    <div class="flex flex-wrap justify-between gap-2 ds-caption">
      <span>目标 {{ task.pressure?.peerId }} · {{ task.pressure?.protocol }} {{ task.pressure?.version || '' }}</span>
      <span>{{ elapsed }} / {{ load?.durationSeconds ?? '—' }} 秒</span>
      <span>进行中 {{ task.counts.inProgress ?? 0 }} · 未启动 {{ task.counts.notStarted ?? 0 }}</span>
    </div>
    <p v-if="task.endedAt && latest && latest.attemptedPerSecond === undefined" class="text-amber-600">
      此历史记录缺少逐秒采样，请重新压测以核实平台接入情况。
    </p>
    <div v-else-if="latest" class="space-y-1.5">
      <div class="grid grid-cols-2 sm:grid-cols-3 gap-2">
        <span v-if="task.pressure?.protocol === 'GB28181'">在线 / 注册 <b>{{ latest.online ?? '—' }} / {{ latest.registered ?? '—' }}</b></span>
        <span v-if="task.pressure?.protocol === 'GB28181'">心跳应答 <b>{{ latest.heartbeatAcks ?? '—' }}</b></span>
        <span v-if="load?.action === 'RECONNECT'">重连成功 <b>{{ latest.reconnects ?? '—' }}</b></span>
        <span>{{ passive ? '应答 / 收到' : '成功 / 请求' }} <b>{{ latest.accepted ?? '—' }} / {{ latest.requests ?? '—' }}</b></span>
        <span v-if="!passive">当前 / 峰值并发 <b>{{ latest.requestConcurrency ?? '—' }} / {{ latest.concurrency ?? '—' }}</b></span>
        <span v-if="!passive">近 1 秒 / 目标 <b>{{ latest.attemptedPerSecond ?? '—' }} / {{ load?.ratePerSecond ?? '—' }}</b></span>
        <span>成功率 <b>{{ latest.successRate === undefined ? '—' : (latest.successRate * 100).toFixed(1) + '%' }}</b></span>
      </div>
      <div v-if="latest.p95Ms !== undefined" class="ds-caption">
        设备耗时 P50 / P95 / P99　{{ latest.p50Ms }} / {{ latest.p95Ms }} / {{ latest.p99Ms }} ms
      </div>
      <div v-if="load?.action === 'ALARM'" class="ds-caption">成功数按报警信令应答统计。可在平台事件中心按设备、通道和任务时间核对入库结果。</div>
      <div v-if="passive && task.pressure?.protocol === 'ONVIF'" class="ds-caption">按本轮设备统计入站请求，客户端身份需在平台侧核对。</div>
      <div v-if="passive" class="ds-caption">
        本端活动流 {{ usage?.activeStreams ?? '—' }} · 发送 {{ usage?.bandwidthKbps ?? '—' }} kbps · 接收与解码需在平台核对
      </div>
      <div v-if="task.state === 'CLEANING' && usage?.activeStreams" class="text-amber-600">
        等待本轮媒体会话释放，最多 65 秒。紧急停止会结束等待。
      </div>
      <div v-if="media" class="ds-caption">
        接收端首包 {{ latest.firstPackets ?? '未观测' }} · 解码 {{ latest.firstFrames ?? '未观测' }} · 活动流 {{ usage?.activeStreams ?? '—' }} · {{ usage?.bandwidthKbps ?? '—' }} kbps
      </div>
      <div v-if="usage" class="ds-caption">
        模拟器 CPU {{ usage.cpuPercent?.toFixed(1) ?? '—' }}% · 堆内存 {{ usage.memoryBytes === undefined ? '—' : (usage.memoryBytes / 1048576).toFixed(1) }} MiB · 监听端口 {{ usage.portsUsed ?? '—' }}
      </div>
      <div v-for="w in usage?.warnings" :key="w.message" class="text-amber-600">{{ w.message }}</div>
      <div v-if="task.endedAt" class="ds-caption">在线数取自清理前的最后一次采样。成功率仅统计已有明确结果的设备。</div>
    </div>
    <p v-if="task.issue" class="text-red-600">{{ task.issue.message }}</p>
    <div class="flex flex-wrap items-center gap-3">
      <a-button size="small" @click="details = !details">{{ details ? '收起明细' : '设备明细' }}</a-button>
      <template v-if="details">
        <a-checkbox v-model:checked="failedOnly">只看失败</a-checkbox>
        <a-button type="link" size="small" :loading="loading" @click="readItems()">刷新明细</a-button>
      </template>
    </div>
    <div v-if="details" class="max-h-72 overflow-auto" data-testid="pressure-items">
      <div v-if="error" class="text-red-600">{{ error }}</div>
      <div v-else-if="!rows.length && !loading" class="ds-caption">没有匹配的明细</div>
      <div v-for="row in rows" :key="row.itemId" class="border-t border-[var(--ds-border)] py-2 space-y-1 break-all">
        <div class="flex flex-wrap justify-between gap-1">
          <span v-if="showEndpoints && row.target && soapAddresses[row.target.id]" class="ds-mono select-all">{{ soapAddresses[row.target.id] }}</span>
          <span>{{ row.ordinal }} · {{ row.allocation?.identity?.gbId || row.device?.bindings?.[0]?.gbId || row.allocation?.identity?.onvifUuid || row.target?.id || row.itemId }}</span>
          <strong>{{ row.state }}</strong>
        </div>
        <div v-if="row.issue" class="text-amber-600">{{ row.issue.message }} · {{ row.issue.next }}</div>
        <div class="flex flex-wrap gap-2 ds-caption">
          <span v-for="(stage, i) in row.stages" :key="i">{{ stage.phase }} {{ stage.state }} {{ stage.elapsedMs == null ? '' : stage.elapsedMs + ' ms' }}</span>
        </div>
        <div v-if="row.cleanup" class="ds-caption">释放 {{ row.cleanup.local }} · 对端 {{ row.cleanup.remote }} · 恢复 {{ row.cleanup.restored }}</div>
      </div>
      <a-button v-if="next" :loading="loading" block size="small" @click="readItems(true)">加载更多</a-button>
    </div>
  </section>
</template>
