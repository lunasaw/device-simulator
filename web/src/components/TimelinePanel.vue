<script setup lang="ts">
import { ChevronDown, ChevronRight, Download, Maximize2, Pause, Play, Sparkles } from 'lucide-vue-next';
import { computed, ref } from 'vue';
import type { DS2Stage } from '@/api/types';

const props = defineProps<{
  events: Array<Record<string, unknown>>;
  hideHeartbeat: boolean;
  followLatest: boolean;
  keyword: string;
}>();

const emit = defineEmits<{
  (e: 'update:hideHeartbeat', v: boolean): void;
  (e: 'update:followLatest', v: boolean): void;
  (e: 'update:keyword', v: string): void;
  (e: 'extract', selectedIds: string[]): void;
  (e: 'export', selectedIds: string[]): void;
}>();

const expandedIds = ref<Record<string, boolean>>({});
const selectedIds = ref<string[]>([]);
const detailEvent = ref<Record<string, unknown> | null>(null);
const zoomedEvent = ref<Record<string, unknown> | null>(null);

const visibleEvents = computed(() => {
  const kw = props.keyword.trim().toLowerCase();
  return props.events.filter((ev) => {
    if (props.hideHeartbeat && ev.isHeartbeat) return false;
    if (!kw) return true;
    return JSON.stringify(ev).toLowerCase().includes(kw);
  });
});

function toggleExpand(id: string) {
  expandedIds.value = { ...expandedIds.value, [id]: !expandedIds.value[id] };
}

function toggleSelect(id: string) {
  if (selectedIds.value.includes(id)) {
    selectedIds.value = selectedIds.value.filter((x) => x !== id);
  } else {
    selectedIds.value = [...selectedIds.value, id];
  }
}

const stageLabels: Record<string, string> = {
  SIGNAL: '信令确认',
  SEND: '设备发流',
  FIRST_PACKET: '接收首包',
  DECODE: '解码首帧',
  PRESENT: '画面呈现',
};

function statusText(state: string): string {
  switch (state) {
    case 'SUCCEEDED':
      return '通过';
    case 'PRESENTED':
      return '播放器已呈现';
    case 'PRESENTED_HISTORY':
      return '曾呈现（已停播）';
    case 'TIMEOUT':
      return '超时';
    case 'FAILED':
      return '失败';
    case 'UNCONFIRMED':
      return '未确认';
    case 'NOT_STARTED':
      return '未开始';
    case 'SKIPPED':
      return '跳过';
    case 'SENT':
      return '已发送';
    case 'LOCAL':
      return '本地记录';
    default:
      return state;
  }
}

function stepsOf(ev: Record<string, unknown>): Array<Record<string, unknown>> {
  return Array.isArray(ev.steps) && ev.steps.length ? (ev.steps as Array<Record<string, unknown>>) : [ev];
}

function detailFieldsOf(ev: Record<string, unknown> | null): Array<{ key: string; value: string }> {
  if (!ev || !Array.isArray(ev.fields)) return [];
  return (ev.fields as Array<{ key?: unknown; value?: unknown }>)
    .filter((f) => f && f.key !== undefined && f.value !== undefined)
    .map((f) => ({ key: String(f.key), value: String(f.value) }));
}

function stepArrow(step: Record<string, unknown>, group: Record<string, unknown>): string {
  const stepFrom = String(step.from || '');
  const groupFrom = String(group.from || '');
  if (step.direction === 'INBOUND' || (groupFrom && stepFrom && stepFrom !== groupFrom)) return '←';
  return '→';
}

function stepRowKey(step: Record<string, unknown>, idx: number): string {
  return String(step.evidenceId || step.seq || idx);
}
</script>

<template>
  <div class="ds-card p-3.5 space-y-3" data-testid="lab-timeline-panel">
    <div class="flex flex-wrap items-center justify-between gap-2">
      <div class="flex items-center gap-2">
        <span class="ds-section-title">交互时间线（页面决策 07 · 默认收起时序）</span>
        <a-tag class="m-0">{{ visibleEvents.length }} 条</a-tag>
      </div>

      <div class="flex flex-wrap items-center gap-2">
        <a-input-search
          :value="keyword"
          size="small"
          class="w-44"
          placeholder="检索操作/会话/报文"
          allow-clear
          @update:value="(v: string) => emit('update:keyword', v)"
        />
        <a-checkbox
          :checked="hideHeartbeat"
          @update:checked="(v: boolean) => emit('update:hideHeartbeat', v)"
        >
          <span class="text-xs">隐藏心跳</span>
        </a-checkbox>
        <a-button
          size="small"
          @click="emit('update:followLatest', !followLatest)"
        >
          <Pause v-if="followLatest" class="w-3 h-3 inline mr-1" />
          <Play v-else class="w-3 h-3 inline mr-1" />
          {{ followLatest ? '暂停跟随' : '返回实时' }}
        </a-button>
        <a-button
          size="small"
          type="primary"
          ghost
          data-testid="timeline-extract-btn"
          @click="emit('extract', selectedIds)"
        >
          <Sparkles class="w-3 h-3 inline mr-1" />
          提取操作记录
        </a-button>
        <a-button size="small" @click="emit('export', selectedIds)">
          <Download class="w-3 h-3 inline mr-1" />
          导出脱敏记录
        </a-button>
      </div>
    </div>

    <div v-if="visibleEvents.length === 0" class="py-6 text-center ds-caption">
      暂无交互记录。发起注册、查询或点播后将在此按操作汇总阶段与脱敏时序。
    </div>

    <div class="space-y-2 max-h-[360px] overflow-y-auto ds-scroll-thin">
      <div
        v-for="ev in visibleEvents"
        :key="String(ev.evidenceId || ev.seq)"
        class="rounded-xl border border-[var(--ds-border)] bg-[var(--ds-canvas)] p-3 space-y-2"
      >
        <!-- Layer 1: Operation Summary -->
        <div class="flex flex-wrap items-start justify-between gap-2">
          <div class="flex items-start gap-2 min-w-0">
            <a-checkbox
              :checked="selectedIds.includes(String(ev.evidenceId || ev.seq))"
              @change="toggleSelect(String(ev.evidenceId || ev.seq))"
            />
            <div class="min-w-0">
              <div class="flex items-center gap-2 flex-wrap">
                <span class="font-medium text-sm">{{ ev.action || ev.messageName || '协议交互' }}</span>
                <a-tag
                  :color="
                    ev.status === 'SUCCEEDED'
                      ? 'green'
                      : ev.status === 'FAILED' || ev.status === 'TIMEOUT'
                        ? 'red'
                        : ev.status === 'LOCAL'
                          ? 'blue'
                          : 'orange'
                  "
                  class="m-0 text-xs"
                >
                  {{ statusText(String(ev.status || 'UNCONFIRMED')) }}
                </a-tag>
                <span class="ds-caption ds-mono">
                  {{ ev.protocol || 'GB28181' }} · {{ ev.durationMs ? `${ev.durationMs}ms` : '-' }}
                </span>
              </div>
              <div class="text-xs text-[var(--ds-text-secondary)] mt-0.5">{{ ev.summary }}</div>
            </div>
          </div>

          <div class="flex items-center gap-1 shrink-0">
            <a-button
              size="small"
              type="link"
              @click="toggleExpand(String(ev.evidenceId || ev.seq))"
            >
              <ChevronDown v-if="expandedIds[String(ev.evidenceId || ev.seq)]" class="w-3.5 h-3.5 inline mr-0.5" />
              <ChevronRight v-else class="w-3.5 h-3.5 inline mr-0.5" />
              {{ expandedIds[String(ev.evidenceId || ev.seq)] ? '收起时序' : '查看时序' }}
            </a-button>
            <a-button
              size="small"
              type="text"
              title="放大时序图"
              @click="zoomedEvent = ev"
            >
              <Maximize2 class="w-3.5 h-3.5" />
            </a-button>
          </div>
        </div>

        <!-- 5-stage progress pills when present -->
        <div v-if="Array.isArray(ev.stages) && ev.stages.length" class="flex flex-wrap gap-1.5 pl-6">
          <span
            v-for="st in ev.stages as Array<DS2Stage & { detail?: string }>"
            :key="st.name"
            class="ds-stage-pill"
            :data-state="st.state === 'PRESENTED' ? 'SUCCEEDED' : st.state === 'PRESENTED_HISTORY' ? 'LOCAL' : st.state"
            :title="
              st.state === 'PRESENTED'
                ? '由当前浏览器 video 元素解码并呈现真实帧确认（后端原始证据保持 UNCONFIRMED）'
                : st.state === 'PRESENTED_HISTORY'
                  ? '该会话停播前曾在本标签页真实呈现过画面；后端原始 session.stages[PRESENT] 保持 UNCONFIRMED'
                  : undefined
            "
          >
            <span>{{ stageLabels[st.name] || st.name }}</span>
            <span>· {{ statusText(st.state) }}</span>
            <span v-if="st.detail" class="ds-mono opacity-85">{{ st.detail }}</span>
            <span v-if="st.durationMs !== undefined" class="ds-mono opacity-75">{{ st.durationMs }}ms</span>
          </span>
        </div>

        <!-- Layer 2: Inline Compact Sequence Diagram (all real captured rows) -->
        <div
          v-if="expandedIds[String(ev.evidenceId || ev.seq)]"
          class="ml-6 mt-2 p-2.5 rounded-lg bg-[var(--ds-surface)] border border-[var(--ds-border)] text-xs space-y-1"
        >
          <div class="grid grid-cols-3 font-medium text-[var(--ds-text-muted)] border-b border-[var(--ds-border)] pb-1">
            <span>{{ ev.from || '发起端' }}</span>
            <span class="text-center">方向与消息（共 {{ stepsOf(ev).length }} 条）</span>
            <span class="text-right">{{ ev.to || '对端' }}</span>
          </div>
          <div
            v-for="(step, sIdx) in stepsOf(ev)"
            :key="stepRowKey(step, sIdx)"
            class="grid grid-cols-3 items-center py-1 px-1.5 rounded hover:bg-[var(--ds-primary-soft)] cursor-pointer"
            @click="detailEvent = step"
          >
            <span class="ds-mono text-[11px]">+{{ step.durationMs ?? 0 }}ms</span>
            <span class="text-center font-medium text-[var(--ds-primary)]">
              {{ stepArrow(step, ev) }} {{ step.messageName || step.action }}
              <span v-if="step.protocol" class="opacity-60 text-[10px] ml-1">{{ step.protocol }}</span>
            </span>
            <span class="text-right ds-caption">
              {{ step.raw ? '查看脱敏原文' : '无原始报文' }}
            </span>
          </div>
        </div>
      </div>
    </div>

    <!-- Layer 3: Single Redacted Message Detail Drawer -->
    <a-drawer
      :open="Boolean(detailEvent)"
      title="单条消息与脱敏报文详情"
      :width="520"
      @close="detailEvent = null"
    >
      <div v-if="detailEvent" class="space-y-3 text-xs">
        <a-descriptions :column="1" size="small" bordered>
          <a-descriptions-item label="操作 / 动作">{{ detailEvent.action }}</a-descriptions-item>
          <a-descriptions-item label="发起方 → 对端">{{ detailEvent.from }} → {{ detailEvent.to }}</a-descriptions-item>
          <a-descriptions-item label="时间">{{ detailEvent.at }}</a-descriptions-item>
          <a-descriptions-item label="关联标识">
            <span class="ds-mono">{{ detailEvent.operationId || '-' }} / {{ detailEvent.sessionId || '-' }}</span>
          </a-descriptions-item>
        </a-descriptions>
        <div v-if="detailFieldsOf(detailEvent).length">
          <div class="font-medium mb-1">结构化观测字段</div>
          <a-descriptions :column="1" size="small" bordered>
            <a-descriptions-item
              v-for="f in detailFieldsOf(detailEvent)"
              :key="f.key"
              :label="f.key"
            >
              <span class="ds-mono break-all">{{ f.value }}</span>
            </a-descriptions-item>
          </a-descriptions>
        </div>
        <div>
          <div class="font-medium mb-1">脱敏原始报文（仅展示实际采集的协议报文；未采集时留空）</div>
          <pre class="p-3 rounded-lg bg-slate-950 text-slate-100 ds-mono overflow-x-auto text-[11px] whitespace-pre-wrap">{{
            detailEvent.raw || '（未采集原始协议报文：当前仅记录观测摘要，不以 loopback 状态对象伪造报文体）'
          }}</pre>
        </div>
      </div>
    </a-drawer>

    <!-- Zoomed Sequence Modal -->
    <a-modal
      :open="Boolean(zoomedEvent)"
      title="协议交互时序（放大视图）"
      :footer="null"
      :width="760"
      @cancel="zoomedEvent = null"
    >
      <div v-if="zoomedEvent" class="space-y-3 text-xs">
        <div class="font-medium text-sm">{{ zoomedEvent.action }} · {{ zoomedEvent.summary }}</div>
        <div class="p-4 rounded-xl bg-[var(--ds-canvas)] border border-[var(--ds-border)] space-y-2">
          <div class="grid grid-cols-3 font-semibold pb-1 border-b border-[var(--ds-border)]">
            <span>{{ zoomedEvent.from || '发起端' }}</span>
            <span class="text-center">实际交互序列（{{ stepsOf(zoomedEvent).length }} 条）</span>
            <span class="text-right">{{ zoomedEvent.to || '对端' }}</span>
          </div>
          <div
            v-for="(step, sIdx) in stepsOf(zoomedEvent)"
            :key="stepRowKey(step, sIdx)"
            class="space-y-1.5 py-2 border-b border-dashed border-[var(--ds-border)] last:border-b-0"
          >
            <div class="grid grid-cols-3 items-center gap-2 cursor-pointer" @click="detailEvent = step">
              <span class="ds-mono text-[11px]">+{{ step.durationMs ?? 0 }}ms</span>
              <span class="text-center ds-mono font-medium text-[var(--ds-primary)]">
                {{ stepArrow(step, zoomedEvent) }} {{ step.messageName || step.action }}
              </span>
              <span class="text-right ds-caption">{{ step.protocol || '-' }} · {{ step.observation || '-' }}</span>
            </div>
            <pre
              v-if="step.raw"
              class="p-2.5 rounded-lg bg-slate-950 text-slate-100 ds-mono overflow-x-auto text-[11px] whitespace-pre-wrap"
            >{{ step.raw }}</pre>
            <div v-else class="text-[11px] text-[var(--ds-text-muted)] text-center">
              （未采集原始协议报文：当前仅记录观测摘要，不以 loopback 状态对象伪造报文体）
            </div>
          </div>
        </div>
      </div>
    </a-modal>
  </div>
</template>
