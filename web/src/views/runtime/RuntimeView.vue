<script setup lang="ts">
import { Activity, Cpu, HardDrive, RefreshCw, Search } from 'lucide-vue-next';
import { computed, onMounted, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { ds2Api } from '@/api/ds2';
import type { DS2ListResponse, DS2Runtime, DS2Session } from '@/api/types';

const route = useRoute();

const activeTab = ref(String(route.query.tab || 'overview'));
const portFilter = ref(String(route.query.port || ''));
const logSearch = ref('');
const loading = ref(false);

const runtime = ref<DS2Runtime | null>(null);
const ports = ref<Array<Record<string, unknown>>>([]);
const streams = ref<DS2Session[]>([]);
const logs = ref<Array<Record<string, unknown>>>([]);

const filteredPorts = computed(() => {
  const q = portFilter.value.trim().toLowerCase();
  if (!q) return ports.value;
  return ports.value.filter((p) => JSON.stringify(p).toLowerCase().includes(q));
});

const filteredLogs = computed(() => {
  const q = logSearch.value.trim().toLowerCase();
  if (!q) return logs.value;
  return logs.value.filter((l) => JSON.stringify(l).toLowerCase().includes(q));
});

async function loadAll() {
  loading.value = true;
  try {
    const [rt, pt, st, lg] = await Promise.all([
      ds2Api.runtime<DS2Runtime>().catch(() => null),
      ds2Api.ports<DS2ListResponse<Record<string, unknown>>>().catch(() => ({ items: [] })),
      ds2Api.streams<DS2ListResponse<DS2Session>>().catch(() => ({ items: [] })),
      ds2Api.logs<DS2ListResponse<Record<string, unknown>>>().catch(() => ({ items: [] })),
    ]);
    runtime.value = rt;
    ports.value = pt.items || [];
    streams.value = st.items || [];
    logs.value = lg.items || [];
  } finally {
    loading.value = false;
  }
}

onMounted(loadAll);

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
      <a-button :loading="loading" @click="loadAll">
        <RefreshCw class="w-3.5 h-3.5 inline mr-1" />
        刷新采样
      </a-button>
    </div>

    <!-- Resource Summary Strip -->
    <div v-if="runtime" class="grid grid-cols-2 sm:grid-cols-4 gap-3">
      <div class="ds-card p-3.5 flex items-center gap-3">
        <Cpu class="w-5 h-5 text-[var(--ds-primary)]" />
        <div>
          <div class="ds-caption">模拟器 CPU</div>
          <div class="text-lg font-semibold ds-mono">{{ runtime.resources?.cpuPercent ?? 0 }}%</div>
        </div>
      </div>
      <div class="ds-card p-3.5 flex items-center gap-3">
        <HardDrive class="w-5 h-5 text-emerald-500" />
        <div>
          <div class="ds-caption">进程内存</div>
          <div class="text-lg font-semibold ds-mono">{{ runtime.resources?.memoryMb ?? 0 }} MB</div>
        </div>
      </div>
      <div class="ds-card p-3.5 flex items-center gap-3">
        <Activity class="w-5 h-5 text-amber-500" />
        <div>
          <div class="ds-caption">文件描述符</div>
          <div class="text-lg font-semibold ds-mono">{{ runtime.resources?.openFds ?? 0 }}</div>
        </div>
      </div>
      <div class="ds-card p-3.5 flex items-center gap-3">
        <Activity class="w-5 h-5 text-sky-500" />
        <div>
          <div class="ds-caption">活跃会话</div>
          <div class="text-lg font-semibold ds-mono">{{ runtime.resources?.activeSessions ?? streams.length }}</div>
        </div>
      </div>
    </div>

    <a-tabs v-model:active-key="activeTab">
      <a-tab-pane key="overview" tab="自检与服务">
        <div class="grid grid-cols-1 lg:grid-cols-2 gap-4">
          <div class="ds-card p-4 space-y-2">
            <div class="ds-section-title">启动自检</div>
            <div
              v-for="(c, idx) in runtime?.checks || []"
              :key="idx"
              class="p-2.5 rounded-lg bg-[var(--ds-canvas)] flex items-center justify-between text-xs"
            >
              <div>
                <div class="font-medium">{{ c.name }}</div>
                <div class="ds-caption">{{ c.detail }}</div>
              </div>
              <a-tag :color="c.status === 'PASS' ? 'green' : 'red'" class="m-0">{{ c.status }}</a-tag>
            </div>
          </div>

          <div class="ds-card p-4 space-y-2">
            <div class="ds-section-title">运行中的协议服务</div>
            <div
              v-for="(s, idx) in runtime?.services || []"
              :key="idx"
              class="p-2.5 rounded-lg bg-[var(--ds-canvas)] flex items-center justify-between text-xs"
            >
              <div>
                <div class="font-medium">{{ s.name }}</div>
                <div class="ds-caption ds-mono">{{ s.protocol }} · {{ s.bind }}</div>
              </div>
              <a-tag :color="s.state === 'RUNNING' ? 'green' : 'default'" class="m-0">{{ s.state }}</a-tag>
            </div>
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

          <a-table
            :data-source="filteredPorts"
            size="small"
            :pagination="false"
            :scroll="{ x: 700 }"
            :columns="[
              { title: '地址与端口', key: 'addr' },
              { title: '传输 / 协议', key: 'proto' },
              { title: '用途', dataIndex: 'purpose', key: 'purpose' },
              { title: '所属场景', dataIndex: 'sceneName', key: 'sceneName' },
              { title: '占用对象', dataIndex: 'ownerName', key: 'ownerName' },
            ]"
          >
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'addr'">
                <span class="ds-mono font-semibold">{{ record.bindIp }}:{{ record.port }}</span>
              </template>
              <template v-else-if="column.key === 'proto'">
                <a-tag class="m-0">{{ record.protocol }} / {{ record.transport }}</a-tag>
              </template>
            </template>
          </a-table>
        </div>
      </a-tab-pane>

      <a-tab-pane key="streams" tab="全局会话与媒体流">
        <div class="ds-card p-4">
          <div v-if="streams.length === 0" class="py-6 text-center ds-caption">当前无活跃全局媒体会话</div>
          <a-table
            v-else
            :data-source="streams"
            size="small"
            :pagination="false"
            :columns="[
              { title: '会话 ID', dataIndex: 'sessionId', key: 'sessionId' },
              { title: '场景', dataIndex: 'sceneId', key: 'sceneId' },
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
          <div class="space-y-1.5 font-mono text-xs max-h-[380px] overflow-y-auto ds-scroll-thin">
            <div
              v-for="l in filteredLogs"
              :key="String(l.seq)"
              class="p-2 rounded bg-[var(--ds-canvas)] border border-[var(--ds-border)] flex flex-wrap gap-2"
            >
              <span class="text-[var(--ds-text-muted)]">{{ l.at }}</span>
              <a-tag :color="l.level === 'WARN' ? 'orange' : l.level === 'ERROR' ? 'red' : 'blue'" class="m-0">
                {{ l.level }}
              </a-tag>
              <span class="font-semibold">[{{ l.component }}]</span>
              <span>{{ l.message }}</span>
            </div>
          </div>
        </div>
      </a-tab-pane>
    </a-tabs>
  </div>
</template>
