<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { message } from 'ant-design-vue';
import { DS2ApiError } from '@/api/client';
import { ds2Client } from '@/api/ds2';
import type { DS2Change, DS2Device, DS2Plan, DS2Template } from '@/api/types';
import RevisionConflictModal from '@/components/RevisionConflictModal.vue';
import {
  buildApplyTemplateRequest,
  describeTemplateError,
  requireTemplateSucceeded,
  type DS2FaultScopePayload,
  type PersistentFaultScopeType,
} from './templateContract';
import { resolveDeviceId } from './deviceConfigContract';

const props = defineProps<{
  open: boolean;
  sceneId: string;
  device: DS2Device | null;
  template: DS2Template | null;
}>();

const emit = defineEmits<{
  (e: 'update:open', val: boolean): void;
  (e: 'applied'): void;
  (e: 'refresh'): void;
}>();

const applyMode = ref<'NOW' | 'LATER'>('NOW');
const faultScopeType = ref<PersistentFaultScopeType>('DEVICE');
const faultChannelId = ref('');
const faultProtocol = ref<'GB28181' | 'ONVIF'>('GB28181');
const faultBindingId = ref('');
const previewing = ref(false);
const executing = ref(false);
const errorText = ref('');
const plan = ref<DS2Plan | null>(null);
const conflictOpen = ref(false);
const conflictRev = ref<number | undefined>();
const conflictChanges = ref<DS2Change[] | undefined>();
const conflictDiff = ref<Array<{ field: string; before?: unknown; after?: unknown }>>([]);
const conflictNotice = ref('');
const preserveOptionsOnce = ref(false);

const isFaultTemplate = computed(() => props.template?.value?.type === 'FAULT');
const deviceId = computed(() => resolveDeviceId(props.device));
const channelOptions = computed(() =>
  (props.device?.status.channels || []).map((c) => ({
    value: c.channelId,
    label: c.name ? `${c.name} (${c.channelId})` : c.channelId,
  })),
);
const bindingOptions = computed(() => {
  const list = (props.device?.status as Record<string, unknown> | undefined)?.bindings;
  const arr = Array.isArray(list) ? list : props.device?.status.uppers || [];
  return arr
    .filter((b): b is Record<string, unknown> => Boolean(b && typeof b === 'object' && b.bindingId))
    .map((b) => ({
      value: String(b.bindingId),
      label: `${String(b.peerId || b.peerName || b.bindingId)} (${String(b.bindingId)})`,
    }));
});

function invalidatePlan() {
  plan.value = null;
  errorText.value = '';
}

watch(
  () => [props.open, props.template?.templateId, deviceId.value],
  ([isOpen]) => {
    if (isOpen) {
      applyMode.value = 'NOW';
      faultScopeType.value = 'DEVICE';
      faultChannelId.value = channelOptions.value[0]?.value || '';
      faultProtocol.value = 'GB28181';
      faultBindingId.value = bindingOptions.value[0]?.value || '';
      plan.value = null;
      errorText.value = '';
      conflictOpen.value = false;
      conflictNotice.value = '';
      preserveOptionsOnce.value = false;
    } else {
      conflictOpen.value = false;
      conflictNotice.value = '';
      preserveOptionsOnce.value = false;
    }
  },
);

watch(
  () => props.device?.revision,
  (curRev, prevRev) => {
    if (!props.open || !preserveOptionsOnce.value || curRev === prevRev) return;
    preserveOptionsOnce.value = false;
    plan.value = null;
    errorText.value = '';
    conflictNotice.value = `已同步最新版本 v${String(curRev ?? '')}，当前应用选项已保留；请重新预览后再确认应用。`;
  },
);

watch([applyMode, faultScopeType, faultChannelId, faultProtocol, faultBindingId], invalidatePlan);

function buildScope(): DS2FaultScopePayload | { error: string } | undefined {
  if (!isFaultTemplate.value) return undefined;
  switch (faultScopeType.value) {
    case 'DEVICE':
      return { scope: 'DEVICE' };
    case 'CHANNEL':
      if (!faultChannelId.value) return { error: '请选择通道作用域目标 channelId' };
      return { scope: 'CHANNEL', channelId: faultChannelId.value };
    case 'PROTOCOL':
      return { scope: 'PROTOCOL', protocol: faultProtocol.value };
    case 'BINDING':
      if (!faultBindingId.value) return { error: '当前设备无上级绑定，无法选择 BINDING 作用域' };
      return { scope: 'BINDING', bindingId: faultBindingId.value };
  }
}

async function handlePreview() {
  if (!props.device || !props.template || !deviceId.value) return;
  errorText.value = '';
  const scope = buildScope();
  if (scope && 'error' in scope) {
    errorText.value = scope.error;
    return;
  }
  previewing.value = true;
  try {
    const body = buildApplyTemplateRequest(props.template, applyMode.value, scope);
    plan.value = await ds2Client.preview('applyTemplate', {
      pathParams: { sceneId: props.sceneId, deviceId: deviceId.value },
      revision: props.device.revision,
      body,
    });
  } catch (e) {
    plan.value = null;
    if (e instanceof DS2ApiError && e.isRevisionConflict) {
      conflictRev.value = e.currentRevision;
      conflictChanges.value = e.changes;
      conflictDiff.value = e.diff || [];
      conflictOpen.value = true;
    } else {
      errorText.value = describeTemplateError(e, '应用模板预检失败');
    }
  } finally {
    previewing.value = false;
  }
}

async function handleExecute() {
  if (!props.device || !props.template || !deviceId.value || !plan.value?.executable) return;
  errorText.value = '';
  const scope = buildScope();
  if (scope && 'error' in scope) {
    errorText.value = scope.error;
    return;
  }
  executing.value = true;
  try {
    const body = buildApplyTemplateRequest(props.template, applyMode.value, scope);
    const op = await ds2Client.executeAndWait('applyTemplate', {
      pathParams: { sceneId: props.sceneId, deviceId: deviceId.value },
      revision: props.device.revision,
      mode: 'EXECUTE',
      planId: plan.value.planId,
      body,
    });
    requireTemplateSucceeded(op, '应用模板');
    message.success(
      applyMode.value === 'LATER'
        ? `模板「${props.template.name}」已保存为待生效`
        : `已将模板「${props.template.name}」应用到设备`,
    );
    emit('update:open', false);
    emit('applied');
  } catch (e) {
    if (e instanceof DS2ApiError && e.isRevisionConflict) {
      plan.value = null;
      conflictRev.value = e.currentRevision;
      conflictChanges.value = e.changes;
      conflictDiff.value = e.diff || [];
      conflictOpen.value = true;
    } else {
      errorText.value = describeTemplateError(e, '应用模板失败');
    }
  } finally {
    executing.value = false;
  }
}

function handleConflictReload() {
  conflictOpen.value = false;
  preserveOptionsOnce.value = true;
  plan.value = null;
  errorText.value = '';
  emit('refresh');
}
</script>

<template>
  <a-modal
    :open="open"
    :title="template && device ? `应用模板「${template.name}」到「${device.saved.name}」` : '应用模板'"
    :width="520"
    :footer="null"
    @update:open="(v: boolean) => emit('update:open', v)"
  >
    <div v-if="template && device" class="space-y-3" data-testid="apply-template-modal">
      <div class="ds-caption">
        模板 <code class="ds-mono">{{ template.templateId }}</code> v{{ template.revision }}
        （{{ String(template.value?.type || 'DEVICE') }}）→ 设备
        <code class="ds-mono">{{ deviceId }}</code> v{{ device.revision }}。
        应用后副本独立保存，后续修改或删除模板不影响本设备（规则 36）。
      </div>

      <a-alert
        v-if="conflictNotice"
        type="info"
        show-icon
        closable
        data-testid="apply-template-conflict-retained"
        :message="conflictNotice"
        @close="conflictNotice = ''"
      />

      <a-alert
        v-if="errorText"
        type="error"
        show-icon
        data-testid="apply-template-error"
        :message="errorText"
      />

      <a-form layout="vertical" class="space-y-2">
        <a-form-item label="生效时机" class="mb-2">
          <a-radio-group v-model:value="applyMode" data-testid="apply-template-mode">
            <a-radio value="NOW">立即生效（NOW）</a-radio>
            <a-radio value="LATER">仅保存，稍后应用（LATER）</a-radio>
          </a-radio-group>
        </a-form-item>

        <template v-if="isFaultTemplate">
          <a-form-item label="持久故障作用域（禁止绑定临时 SESSION）" class="mb-2">
            <a-select v-model:value="faultScopeType" data-testid="apply-template-fault-scope">
              <a-select-option value="DEVICE">DEVICE（整台设备）</a-select-option>
              <a-select-option value="CHANNEL">CHANNEL（指定通道）</a-select-option>
              <a-select-option value="PROTOCOL">PROTOCOL（指定协议）</a-select-option>
              <a-select-option value="BINDING">BINDING（指定上级绑定）</a-select-option>
            </a-select>
          </a-form-item>

          <a-form-item v-if="faultScopeType === 'CHANNEL'" label="目标通道" class="mb-2">
            <a-select v-model:value="faultChannelId" :options="channelOptions" placeholder="选择通道" />
          </a-form-item>
          <a-form-item v-if="faultScopeType === 'PROTOCOL'" label="目标协议" class="mb-2">
            <a-select v-model:value="faultProtocol">
              <a-select-option value="GB28181">GB28181</a-select-option>
              <a-select-option value="ONVIF">ONVIF</a-select-option>
            </a-select>
          </a-form-item>
          <a-form-item v-if="faultScopeType === 'BINDING'" label="目标上级绑定" class="mb-2">
            <a-select
              v-model:value="faultBindingId"
              :options="bindingOptions"
              placeholder="无可用绑定"
              data-testid="apply-template-fault-binding"
            />
          </a-form-item>
        </template>
      </a-form>

      <div v-if="plan" class="rounded-lg bg-[var(--ds-canvas)] p-2.5 text-xs space-y-1" data-testid="apply-template-plan">
        <div class="flex items-center justify-between">
          <span class="ds-mono">计划 ID: {{ plan.planId }}</span>
          <a-tag :color="plan.executable ? 'green' : 'red'" class="m-0">
            {{ plan.executable ? '可执行' : '不可执行' }}
          </a-tag>
        </div>
        <div v-for="(iss, idx) in plan.issues || []" :key="idx" class="text-[var(--ds-danger)]">
          {{ iss.field ? `[${iss.field}] ` : '' }}{{ iss.message || iss.code }}
        </div>
      </div>

      <div class="flex justify-end gap-2 pt-2">
        <a-button @click="emit('update:open', false)">取消</a-button>
        <a-button
          :loading="previewing"
          data-testid="apply-template-preview-btn"
          @click="handlePreview"
        >
          预览变更
        </a-button>
        <a-button
          type="primary"
          :disabled="!plan?.executable"
          :loading="executing"
          data-testid="apply-template-confirm-btn"
          @click="handleExecute"
        >
          确认应用
        </a-button>
      </div>
    </div>

    <RevisionConflictModal
      v-model:open="conflictOpen"
      :current-revision="conflictRev"
      :changes="conflictChanges"
      :diff="conflictDiff"
      @reload="handleConflictReload"
    />
  </a-modal>
</template>
