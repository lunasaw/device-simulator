<script setup lang="ts">
import { message } from 'ant-design-vue';
import { Activity, Cpu, HardDrive, Network, RefreshCw, Search } from 'lucide-vue-next';
import { computed, onMounted, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { ds2Api } from '@/api/ds2';
import type { DS2ListResponse, DS2Runtime, DS2Session } from '@/api/types';
import { useInstanceStore } from '@/stores/instance';
import {
  RUNTIME_SOURCE_LABELS,
  RUNTIME_SOURCE_PATHS,
  classifySampleError,
  describeFailure,
  formatClock,
  normalizeCheck,
  normalizeLog,
  normalizePort,
  normalizeResources,
  normalizeService,
  type RuntimeSource,
  type SourceState,
} from './runtimeSampling';

type Rec = Record<string, unknown>;

const route = useRoute();
const instanceStore = useInstanceStore();

const activeTab = ref(String(route.query.tab || 'overview'));
const portFilter = ref(String(route.query.port || ''));
const logSearch = ref('');
const loading = ref(false);
const lastSampleAt = ref<number | null>(null);

const runtimeState = ref<SourceState<DS2Runtime>>({ status: 'idle' });
const portsState = ref<SourceState<Rec[]>>({ status: 'idle' });
const streamsState = ref<SourceState<DS2Session[]>>({ status: 'idle' });
const logsState = ref<SourceState<Rec[]>>({ status: 'idle' });

const runtime = computed(() => (runtimeState.value.status === 'ok' ? runtimeState.value.data : null));
const resources = computed(() => normalizeResources(runtime.value?.resources));
const checks = computed(() => (runtime.value?.checks || []).map((c) => normalizeCheck(c as Rec)));
const services = computed(() => (runtime.value?.services || []).map((s) => normalizeService(s as Rec)));
const ports = computed(() => (portsState.value.status === 'ok' ? portsState.value.data : []));
const streams = computed(() => (streamsState.value.status === 'ok' ? streamsState.value.data : []));
const logs = computed(() => (logsState.value.status === 'ok' ? logsState.value.data : []));

const states = computed<Record<RuntimeSource, SourceState<unknown>>>(() => ({
  runtime: runtimeState.value,
  ports: portsState.value,
  streams: streamsState.value,
  logs: logsState.value,
}));

const failedSources = computed(() =>
  (Object.keys(states.value) as RuntimeSource[]).filter((k) => states.value[k].status === 'failed'),
);

/** All sources answered with a bare 404 → the DS2 runtime routes are not mounted on this entry. */
const allUnmounted = computed(
  () =>
    failedSources.value.length === 4 &&
    failedSources.value.every((k) => {
      const s = states.value[k];
      return s.status === 'failed' && s.failure.kind === 'UNMOUNTED';
    }),
);

const filteredPorts = computed(() => {
  const q = portFilter.value.trim().toLowerCase();
  const rows = ports.value.filter((p) => !q || JSON.stringify(p).toLowerCase().includes(q));
  return rows.map((p, i) => normalizePort(p, i));
});

const filteredLogs = computed(() => {
  const q = logSearch.value.trim().toLowerCase();
  const rows = logs.value.filter((l) => !q || JSON.stringify(l).toLowerCase().includes(q));
  return rows.map((l, i) => normalizeLog(l, i));
});

function failureText(s: SourceState<unknown>): string {
  return s.status === 'failed' ? describeFailure(s.failure) : '';
}

function sampleClock(s: SourceState<unknown>): string {
  return s.status === 'idle' ? '' : formatClock(s.at);
}

async function sample<T>(fn: () => Promise<T>): Promise<SourceState<T>> {
  try {
    const data = await fn();
    return { status: 'ok', data, at: Date.now() };
  } catch (err) {
    return { status: 'failed', failure: classifySampleError(err), at: Date.now() };
  }
}

async function loadAll(opts: { notify?: boolean } = {}) {
  loading.value = true;
  try {
    const [rt, pt, st, lg] = await Promise.all([
      sample(() => ds2Api.runtime<DS2Runtime>()),
      sample(() => ds2Api.ports<DS2ListResponse<Rec>>()),
      sample(() => ds2Api.streams<DS2ListResponse<DS2Session>>()),
      sample(() => ds2Api.logs<DS2ListResponse<Rec>>()),
    ]);
    runtimeState.value = rt;
    portsState.value = pt.status === 'ok' ? { ...pt, data: pt.data?.items || [] } : pt;
    streamsState.value = st.status === 'ok' ? { ...st, data: st.data?.items || [] } : st;
    logsState.value = lg.status === 'ok' ? { ...lg, data: lg.data?.items || [] } : lg;
    lastSampleAt.value = Date.now();
  } finally {
    loading.value = false;
  }
  if (opts.notify) {
    const clock = formatClock(lastSampleAt.value || Date.now());
    const failed = failedSources.value;
    if (failed.length === 0) {
      message.success(`采样已刷新（${clock}），4 项接口均返回成功`);
    } else if (allUnmounted.value) {
      message.warning(`采样失败（${clock}）：当前入口未挂载运行中心接口，页面数据不可用`);
    } else {
      message.warning(
        `采样部分失败（${clock}）：${failed.map((k) => RUNTIME_SOURCE_LABELS[k]).join('、')} 未取得数据`,
      );
    }
  }
}

onMounted(() => loadAll());

watch(
  () => route.query,
  (q) => {
    if (q.tab) activeTab.value = String(q.tab);
    if (q.port) portFilter.value = String(q.port);
  },
);
</script>

<template>
  <div class="space-y-4">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="ds-page-title">运行中心</h1>
        <p class="ds-caption m-0 mt-0.5">
          全实例视角：启动自检、协议服务、资源用量、端口占用反查（不自动切换当前工作台场景）与脱敏系统日志
        </p>
      </div>
      <div class="flex items-center gap-2">
        <span v-if="lastSampleAt" class="ds-caption" data-testid="runtime-last-sample">
          最近采样 {{ formatClock(lastSampleAt) }}
          <template v-if="runtime?.sampleAt"> · 服务端 {{ runtime.sampleAt }}</template>
        </span>
        <a-button :loading="loading" data-testid="runtime-refresh" @click="loadAll({ notify: true })">
          <RefreshCw class="w-3.5 h-3.5 inline mr-1" />
          刷新采样
        </a-button>
      </div>
    </div>

    <a-alert
      v-if="allUnmounted"
      type="warning"
      show-icon
      data-testid="runtime-unmounted"
      message="运行中心接口不可用：当前服务未挂载 DS2 控制面"
    >
      <template #description>
        <div class="text-xs space-y-1">
          <div>
            /sim/v2/runtime、/runtime/ports、/runtime/sessions、/runtime/logs 均返回 HTTP 404（无 DS2 错误信封）<template
              v-if="instanceStore.entryMode === 'console'"
            >，当前页面入口模式为统一控制台（console）</template>。
          </div>
          <div>下方自检、服务、端口、会话与日志均未取得，不代表实例空闲或无占用。请改用挂载 DS2 控制面的实例入口后再刷新采样。</div>
        </div>
      </template>
    </a-alert>
    <a-alert
      v-else-if="failedSources.length > 0"
      type="error"
      show-icon
      data-testid="runtime-partial-failure"
      :message="`${failedSources.length} 项采样失败，对应区域数据不可用（非空态）`"
    >
      <template #description>
        <div class="text-xs space-y-0.5">
          <div v-for="k in failedSources" :key="k" class="ds-mono">
            {{ RUNTIME_SOURCE_LABELS[k] }} · GET {{ RUNTIME_SOURCE_PATHS[k] }} → {{ failureText(states[k]) }}
          </div>
        </div>
      </template>
    </a-alert>

    <!-- Resource Summary Strip -->
    <div v-if="runtime" class="grid grid-cols-2 sm:grid-cols-4 gap-3" data-testid="runtime-resources">
      <div class="ds-card p-3.5 flex items-center gap-3">
        <Cpu class="w-5 h-5 text-[var(--ds-primary)]" />
        <div>
          <div class="ds-caption">模拟器 CPU</div>
          <div class="text-lg font-semibold ds-mono">{{ resources.cpuPercent ?? '—' }}<template v-if="resources.cpuPercent !== null">%</template></div>
        </div>
      </div>
      <div class="ds-card p-3.5 flex items-center gap-3">
        <HardDrive class="w-5 h-5 text-emerald-500" />
        <div>
          <div class="ds-caption">进程内存</div>
          <div class="text-lg font-semibold ds-mono">{{ resources.memoryMb ?? '—' }}<template v-if="resources.memoryMb !== null"> MB</template></div>
        </div>
      </div>
      <div class="ds-card p-3.5 flex items-center gap-3">
        <Network class="w-5 h-5 text-amber-500" />
        <div>
          <div class="ds-caption">占用端口</div>
          <div class="text-lg font-semibold ds-mono">{{ resources.portsUsed ?? '—' }}</div>
        </div>
      </div>
      <div class="ds-card p-3.5 flex items-center gap-3">
        <Activity class="w-5 h-5 text-sky-500" />
        <div>
          <div class="ds-caption">活跃媒体流</div>
          <div class="text-lg font-semibold ds-mono">{{ resources.activeStreams ?? '—' }}</div>
        </div>
      </div>
    </div>
    <a-alert
      v-if="resources.warnings.length"
      type="warning"
      show-icon
      :message="`资源告警：${resources.warnings.join('；')}`"
    />

    <a-tabs v-model:active-key="activeTab">
      <a-tab-pane key="overview" tab="自检与服务">
        <div class="grid grid-cols-1 lg:grid-cols-2 gap-4">
          <div class="ds-card p-4 space-y-2" data-testid="runtime-checks">
            <div class="ds-section-title">启动自检</div>
            <div v-if="runtimeState.status === 'idle' || (loading && !runtime)" class="py-4 text-center ds-caption">采样中…</div>
            <div v-else-if="runtimeState.status === 'failed'" class="py-4 text-center text-xs text-red-500" data-testid="runtime-checks-error">
              未取得自检结果：{{ failureText(runtimeState) }}
            </div>
            <div v-else-if="checks.length === 0" class="py-4 text-center ds-caption" data-testid="runtime-checks-empty">
              服务端未返回自检项（采样于 {{ sampleClock(runtimeState) }}）
            </div>
            <template v-else>
              <div
                v-for="(c, idx) in checks"
                :key="idx"
                class="p-2.5 rounded-lg bg-[var(--ds-canvas)] flex items-center justify-between text-xs"
                data-testid="runtime-check-row"
              >
                <div>
                  <div class="font-medium ds-mono">{{ c.label }}</div>
                  <div v-if="c.detail" class="ds-caption">{{ c.detail }}</div>
                </div>
                <a-tag :color="c.tone" class="m-0">{{ c.state }}</a-tag>
              </div>
            </template>
          </div>

          <div class="ds-card p-4 space-y-2" data-testid="runtime-services">
            <div class="ds-section-title">运行中的协议服务</div>
            <div v-if="runtimeState.status === 'idle' || (loading && !runtime)" class="py-4 text-center ds-caption">采样中…</div>
            <div v-else-if="runtimeState.status === 'failed'" class="py-4 text-center text-xs text-red-500" data-testid="runtime-services-error">
              未取得服务状态：{{ failureText(runtimeState) }}
            </div>
            <div v-else-if="services.length === 0" class="py-4 text-center ds-caption" data-testid="runtime-services-empty">
              服务端报告当前无协议服务（采样于 {{ sampleClock(runtimeState) }}）
            </div>
            <template v-else>
              <div
                v-for="(s, idx) in services"
                :key="idx"
                class="p-2.5 rounded-lg bg-[var(--ds-canvas)] flex items-center justify-between text-xs"
                data-testid="runtime-service-row"
              >
                <div>
                  <div class="font-medium">{{ s.name }}</div>
                  <div v-if="s.detail" class="ds-caption ds-mono">{{ s.detail }}</div>
                </div>
                <a-tag :color="s.tone" class="m-0">{{ s.state }}</a-tag>
              </div>
            </template>
          </div>
        </div>
      </a-tab-pane>

      <a-tab-pane key="ports" tab="端口占用反查">
        <div class="ds-card p-4 space-y-3" data-testid="runtime-ports-panel">
          <div class="flex flex-wrap items-center justify-between gap-2">
            <a-input-search
              v-model:value="portFilter"
              placeholder="按端口、IP、场景或设备反查"
              class="w-full sm:w-72"
              allow-clear
              data-testid="runtime-port-filter"
            />
            <span class="ds-caption">查看详情不会切换当前场景、停止占用设备或自动重试（AC-70）</span>
          </div>

          <div v-if="portsState.status === 'failed'" class="py-6 text-center text-xs text-red-500" data-testid="runtime-ports-error">
            未取得端口占用：{{ failureText(portsState) }}
          </div>
          <a-table
            v-else
            :data-source="filteredPorts"
            row-key="key"
            size="small"
            :loading="loading && portsState.status === 'idle'"
            :pagination="false"
            :scroll="{ x: 700 }"
            :locale="{
              emptyText:
                portsState.status === 'ok'
                  ? ports.length === 0
                    ? `当前无端口占用（采样于 ${sampleClock(portsState)}）`
                    : '无匹配的端口占用'
                  : '采样中…',
            }"
            :columns="[
              { title: '地址与端口', dataIndex: 'addr', key: 'addr' },
              { title: '协议 / 传输', dataIndex: 'transport', key: 'transport' },
              { title: '用途', dataIndex: 'purpose', key: 'purpose' },
              { title: '状态', dataIndex: 'state', key: 'state' },
              { title: '占用对象', dataIndex: 'owners', key: 'owners' },
            ]"
          >
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'addr'">
                <span class="ds-mono font-semibold">{{ record.addr }}</span>
              </template>
              <template v-else-if="column.key === 'transport'">
                <a-tag class="m-0">{{ record.transport }}</a-tag>
              </template>
            </template>
          </a-table>
        </div>
      </a-tab-pane>

      <a-tab-pane key="streams" tab="全局会话与媒体流">
        <div class="ds-card p-4">
          <div v-if="streamsState.status === 'failed'" class="py-6 text-center text-xs text-red-500" data-testid="runtime-streams-error">
            未取得全局会话：{{ failureText(streamsState) }}
          </div>
          <div v-else-if="streamsState.status === 'idle'" class="py-6 text-center ds-caption">采样中…</div>
          <div v-else-if="streams.length === 0" class="py-6 text-center ds-caption" data-testid="runtime-streams-empty">
            当前无活跃全局媒体会话（采样于 {{ sampleClock(streamsState) }}）
          </div>
          <a-table
            v-else
            :data-source="streams"
            row-key="sessionId"
            size="small"
            :pagination="false"
            :columns="[
              { title: '会话 ID', dataIndex: 'sessionId', key: 'sessionId' },
              { title: '场景', dataIndex: 'sceneId', key: 'sceneId' },
              { title: '类型', dataIndex: 'type', key: 'type' },
              { title: '协议', dataIndex: 'protocol', key: 'protocol' },
              { title: '状态', dataIndex: 'state', key: 'state' },
              { title: '开始时间', dataIndex: 'startedAt', key: 'startedAt' },
            ]"
          />
        </div>
      </a-tab-pane>

      <a-tab-pane key="logs" tab="系统日志（已脱敏）">
        <div class="ds-card p-4 space-y-3">
          <a-input-search v-model:value="logSearch" placeholder="过滤日志关键字" class="w-full sm:w-72" allow-clear>
            <template #prefix><Search class="w-3.5 h-3.5" /></template>
          </a-input-search>
          <div v-if="logsState.status === 'failed'" class="py-6 text-center text-xs text-red-500" data-testid="runtime-logs-error">
            未取得系统日志：{{ failureText(logsState) }}
          </div>
          <div v-else-if="logsState.status === 'idle'" class="py-6 text-center ds-caption">采样中…</div>
          <div v-else-if="filteredLogs.length === 0" class="py-6 text-center ds-caption" data-testid="runtime-logs-empty">
            <template v-if="logs.length === 0">服务端暂无系统日志（采样于 {{ sampleClock(logsState) }}）</template>
            <template v-else>无匹配“{{ logSearch }}”的日志（共 {{ logs.length }} 条）</template>
          </div>
          <div v-else class="space-y-1.5 font-mono text-xs max-h-[380px] overflow-y-auto ds-scroll-thin">
            <div
              v-for="l in filteredLogs"
              :key="l.key"
              class="p-2 rounded bg-[var(--ds-canvas)] border border-[var(--ds-border)] flex flex-wrap gap-2"
            >
              <span class="text-[var(--ds-text-muted)]">{{ l.at }}</span>
              <a-tag :color="l.level === 'WARN' ? 'orange' : l.level === 'ERROR' ? 'red' : 'blue'" class="m-0">
                {{ l.level }}
              </a-tag>
              <span v-if="l.source" class="font-semibold">[{{ l.source }}]</span>
              <span>{{ l.message }}</span>
            </div>
          </div>
        </div>
      </a-tab-pane>
    </a-tabs>
  </div>
</template>
