<script setup lang="ts">
import { computed } from 'vue';
import type { DS2Change } from '@/api/types';

const props = defineProps<{
  open: boolean;
  currentRevision?: number;
  changes?: DS2Change[];
  diff?: Array<{ field: string; before?: unknown; after?: unknown }>;
}>();

const emit = defineEmits<{
  (e: 'update:open', val: boolean): void;
  (e: 'reload'): void;
}>();

const normalizedDiff = computed(() => {
  if (props.changes?.length) {
    return props.changes.map((c) => ({ field: c.path, before: c.before, after: c.after }));
  }
  return props.diff || [];
});
</script>

<template>
  <a-modal
    :open="open"
    title="配置版本冲突（412 STALE_REVISION）"
    ok-text="读取最新配置并保留当前草稿"
    cancel-text="留在当前编辑"
    @update:open="(v: boolean) => emit('update:open', v)"
    @ok="emit('reload')"
  >
    <p class="text-sm text-[var(--ds-text-secondary)]">
      其他入口（例如 CLI 或另一页面）已保存了更新版本
      <span v-if="currentRevision !== undefined" class="ds-mono font-semibold">v{{ currentRevision }}</span>。
      为防止覆盖他人修改，本次提交已被拒绝，你的本地输入已完整保留。
    </p>

    <div v-if="normalizedDiff.length" class="mt-3 rounded-lg border border-[var(--ds-border)] overflow-hidden" data-testid="revision-conflict-diff">
      <div class="px-3 py-1.5 bg-[var(--ds-canvas)] text-xs font-medium">脱敏字段差异</div>
      <div class="divide-y divide-[var(--ds-border)] text-xs">
        <div v-for="(item, idx) in normalizedDiff" :key="idx" class="p-2.5 space-y-1">
          <div class="ds-mono font-semibold">{{ item.field }}</div>
          <div class="text-[var(--ds-text-muted)]">当前值: {{ JSON.stringify(item.before) }}</div>
          <div class="text-[var(--ds-primary)]">变更后: {{ JSON.stringify(item.after) }}</div>
        </div>
      </div>
    </div>
  </a-modal>
</template>
