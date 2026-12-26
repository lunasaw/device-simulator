<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import type { DS2Plan } from '@/api/types';

const props = defineProps<{
  open: boolean;
  title: string;
  plan: DS2Plan | null;
  confirmWord?: 'DELETE' | 'RESET' | 'RESTORE' | '';
  loading?: boolean;
}>();

const emit = defineEmits<{
  (e: 'update:open', val: boolean): void;
  (e: 'confirm', payload: { planId: string; confirm?: string }): void;
}>();

const typedConfirm = ref('');

watch(
  () => props.open,
  (v) => {
    if (v) typedConfirm.value = '';
  },
);

const canExecute = computed(() => {
  if (!props.plan || !props.plan.executable) return false;
  if (props.confirmWord) {
    return typedConfirm.value.trim() === props.confirmWord;
  }
  return true;
});

function handleOk() {
  if (!props.plan || !canExecute.value) return;
  emit('confirm', {
    planId: props.plan.planId,
    confirm: props.confirmWord || undefined,
  });
}
</script>

<template>
  <a-modal
    :open="open"
    :title="title"
    ok-text="确认执行"
    cancel-text="取消"
    :ok-button-props="{ danger: Boolean(confirmWord), disabled: !canExecute }"
    :confirm-loading="loading"
    @update:open="(v: boolean) => emit('update:open', v)"
    @ok="handleOk"
  >
    <div v-if="plan" class="space-y-3">
      <div class="flex items-center justify-between text-xs text-[var(--ds-text-muted)]">
        <span class="ds-mono">计划 ID: {{ plan.planId }}</span>
        <span>有效期至: {{ plan.expiresAt }}</span>
      </div>

      <a-alert
        v-if="!plan.executable"
        type="error"
        show-icon
        message="当前计划不可执行，请先处理下列阻塞问题"
      />

      <a-alert
        v-if="plan.requiresRestart"
        type="warning"
        show-icon
        message="此操作将中断受影响设备或协议会话并触发重启"
      />

      <div v-if="plan.warnings?.length" class="space-y-1">
        <div class="text-xs font-medium text-[var(--ds-warning)]">影响提醒</div>
        <ul class="m-0 pl-4 text-xs space-y-1">
          <li v-for="(w, i) in plan.warnings" :key="i">
            {{ typeof w === 'string' ? w : w.message || JSON.stringify(w) }}
          </li>
        </ul>
      </div>

      <div v-if="plan.issues?.length" class="space-y-1" data-testid="plan-issues-list">
        <div class="text-xs font-medium text-[var(--ds-danger)]">校验问题</div>
        <ul class="m-0 pl-4 text-xs text-[var(--ds-danger)] space-y-1">
          <li v-for="(iss, i) in plan.issues" :key="i">
            <span v-if="iss.code" class="ds-mono font-medium">{{ iss.code }}</span>
            <span v-if="iss.field" class="ds-mono">{{ iss.code ? ' ' : '' }}[{{ iss.field }}]</span>
            <template v-if="iss.message">
              {{ iss.code || iss.field ? '：' : '' }}{{ iss.message }}
            </template>
            <template v-else-if="!iss.code">校验未通过</template>
            <template v-if="Array.isArray(iss.changes) && iss.changes.length">
              <div v-for="(ch, ci) in iss.changes" :key="ci" class="ds-mono text-[11px] opacity-90 pl-2">
                <template v-if="ch.after">值: {{ ch.after }}</template>
                <template v-if="ch.owner">
                  {{ ch.after ? ' · ' : '' }}占用: {{ ch.owner.kind }}
                  {{ ch.owner.sceneId ? `${ch.owner.sceneId}/` : '' }}{{ ch.owner.id }}
                </template>
              </div>
            </template>
          </li>
        </ul>
      </div>

      <div v-if="plan.changes?.length" class="rounded-lg bg-[var(--ds-canvas)] p-2.5 text-xs space-y-1">
        <div class="font-medium">影响摘要（{{ plan.changes.length }} 项）</div>
        <div v-for="(c, i) in plan.changes.slice(0, 8)" :key="i" class="ds-mono truncate">
          {{ c.summary || c.field || JSON.stringify(c) }}
        </div>
      </div>

      <slot name="details" :plan="plan" />

      <div v-if="confirmWord" class="pt-1">
        <div class="text-xs mb-1">
          请输入 <code class="px-1 py-0.5 rounded bg-red-500/10 text-red-600 ds-mono">{{ confirmWord }}</code> 确认执行：
        </div>
        <a-input
          v-model:value="typedConfirm"
          :placeholder="`输入 ${confirmWord}`"
          data-testid="plan-confirm-input"
        />
      </div>
    </div>
  </a-modal>
</template>
