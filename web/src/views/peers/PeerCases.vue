<script setup lang="ts">
import { ref, onMounted } from 'vue';
import { ds2Api } from '@/api/ds2';
import type { DS2Target } from '@/api/types';
import { explain, redact } from './peerOperations';

interface Evidence {
  runId: string; sceneId: string; seq: number; at: string; actor: DS2Target; recipient: DS2Target;
  observation: string; protocol: string; raw?: string; message: string; operationId?: string; bindingId?: string;
}
interface EventPage { items: Evidence[]; nextAfter: number; lastSeq: number; history: string }
const props = defineProps<{ sceneId: string; peerId: string }>();
const after = ref(0);
const more = ref(false);
const gap = ref(false);
const busy = ref(false);
const error = ref('');
const rows = ref<Evidence[]>([]);
const key = (e: Evidence) => [e.runId, e.sceneId, e.seq].join('/');
const seen = new Set<string>();

function belongsToPeer(t: DS2Target) {
  if (!t || (t.sceneId && t.sceneId !== props.sceneId)) return false;
  return t.kind === 'PEER' ? t.id === props.peerId : t.peerId === props.peerId;
}

async function load() {
  if (busy.value) return;
  busy.value = true;
  error.value = '';
  try {
    const page = await ds2Api.timeline<EventPage>({
      pathParams: { sceneId: props.sceneId },
      query: { peerId: props.peerId, after: after.value, includeHeartbeat: true, limit: 100 },
    });
    if (!Number.isInteger(page.nextAfter)) throw new Error('缺少时间线续读标识');
    if (page.history && page.history !== 'COMPLETE') gap.value = true;
    for (const e of page.items) {
      if (e.sceneId !== props.sceneId || !e.runId || !(belongsToPeer(e.recipient) || belongsToPeer(e.actor))) continue;
      if (seen.has(key(e))) continue;
      seen.add(key(e));
      rows.value.push(e);
    }
    after.value = page.nextAfter;
    more.value = page.lastSeq > page.nextAfter;
  } catch (e) { error.value = explain(e); }
  finally { busy.value = false; }
}
onMounted(load);
</script>

<template>
  <div class="space-y-3">
    <div class="flex flex-wrap justify-between gap-2 items-center">
      <span class="ds-caption">按上级续读。质询和拒绝仅作记录，不计入在线数。</span>
      <a-button size="small" data-testid="peer-case-more" :loading="busy" @click="load">{{ more ? '加载更多' : '读取新记录' }}</a-button>
    </div>
    <a-alert v-if="gap" type="warning" message="部分历史已过期或存在缺口" />
    <a-alert v-if="error" type="error" :message="error" />
    <div v-else-if="!busy && !rows.length" class="ds-caption py-3">当前上级暂无可见记录</div>
    <details v-for="e in rows" :key="key(e)" data-testid="case-record"
      class="rounded-lg border border-[var(--ds-border)] p-3 break-words">
      <summary class="cursor-pointer">
        <strong>{{ e.protocol }} · {{ redact(e.message) }}</strong>
        <div class="ds-caption mt-1">#{{ e.seq }} · {{ e.at }} · {{ e.observation }} · {{ e.actor?.id }} → {{ e.recipient?.id }}</div>
      </summary>
      <div class="ds-caption mt-2">{{ e.runId }} · {{ e.bindingId || '未关联绑定' }} · {{ e.operationId || '未关联操作' }}</div>
      <pre class="whitespace-pre-wrap break-all mt-2 mb-0 text-xs">{{ redact(e.raw) || '未提供脱敏报文' }}</pre>
    </details>
  </div>
</template>
