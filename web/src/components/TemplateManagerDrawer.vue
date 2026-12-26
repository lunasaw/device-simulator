<script setup lang="ts">
import { Copy, Pencil, Plus, Trash2 } from 'lucide-vue-next';
import { computed, ref, watch } from 'vue';
import { message } from 'ant-design-vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import type { DS2ListResponse, DS2Plan, DS2Template } from '@/api/types';
import PlanConfirmModal from '@/components/PlanConfirmModal.vue';
import {
  buildCreateTemplateRequest,
  buildEditTemplateRequest,
  describeTemplateError,
  DEVICE_TEMPLATE_PRESETS,
  extractEditTemplateDraft,
  FAULT_TYPE_OPTIONS,
  requireTemplateSucceeded,
  type DeviceTemplatePresetKey,
  type DS2TemplateKind,
  type EditTemplateDraft,
} from './templateContract';

const props = defineProps<{
  open: boolean;
  kind: DS2TemplateKind;
  applyTargetLabel?: string;
}>();

const emit = defineEmits<{
  (e: 'update:open', val: boolean): void;
  (e: 'select', tpl: DS2Template): void;
}>();

const loading = ref(false);
const creating = ref(false);
const copyingId = ref('');
const actionError = ref('');
const items = ref<DS2Template[]>([]);
const newName = ref('');
const newDevicePreset = ref<DeviceTemplatePresetKey>('IPC_PTZ');

const editOpen = ref(false);
const editSaving = ref(false);
const editError = ref('');
const editTarget = ref<DS2Template | null>(null);
const editDraft = ref<EditTemplateDraft | null>(null);

const deletePlanOpen = ref(false);
const deletePlan = ref<DS2Plan | null>(null);
const deleteTarget = ref<DS2Template | null>(null);
const deleting = ref(false);

const titleMap: Record<DS2TemplateKind, string> = {
  DEVICE: '设备模板管理（全局复用）',
  TRACK: '轨迹模板管理（全局复用）',
  FAULT: '故障模板管理（全局复用）',
};

const filtered = computed(() =>
  items.value.filter((t) => (t.value?.type || t.kind) === props.kind),
);

function describeTemplateMeta(tpl: DS2Template): string {
  const val = (tpl.value || {}) as Record<string, unknown>;
  if (val.type === 'DEVICE') {
    const ch = typeof val.channelCount === 'number' ? val.channelCount : 1;
    const defs = (val.defaults || {}) as Record<string, unknown>;
    const mode = String((defs.media as Record<string, unknown> | undefined)?.mode || '');
    return [String(val.kind || 'IPC'), ch > 1 ? `${ch} 路` : '', mode].filter(Boolean).join(' · ');
  }
  if (val.type === 'TRACK') {
    const tr = (val.track || {}) as Record<string, unknown>;
    return [String(tr.mode || 'TRACK'), tr.speedMps ? `${tr.speedMps}m/s` : ''].filter(Boolean).join(' · ');
  }
  if (val.type === 'FAULT') {
    const ft = (val.fault || {}) as Record<string, unknown>;
    return [String(ft.type || 'FAULT'), ft.durationSeconds ? `${ft.durationSeconds}s` : ''].filter(Boolean).join(' · ');
  }
  return '';
}

async function load() {
  loading.value = true;
  actionError.value = '';
  try {
    const res = await ds2Api.templates<DS2ListResponse<DS2Template>>({
      query: { type: props.kind },
    });
    items.value = res?.items || [];
  } catch (e) {
    items.value = [];
    actionError.value = `加载模板失败：${describeTemplateError(e)}`;
    message.error(actionError.value);
  } finally {
    loading.value = false;
  }
}

watch(
  () => [props.open, props.kind],
  ([isOpen]) => {
    if (isOpen) {
      actionError.value = '';
      load();
    }
  },
);

async function handleCreate() {
  actionError.value = '';
  const built = buildCreateTemplateRequest({
    name: newName.value,
    kind: props.kind,
    devicePreset: newDevicePreset.value,
  });
  if (!built.ok) {
    actionError.value = built.message;
    message.warning(built.message);
    return;
  }
  creating.value = true;
  try {
    const op = await ds2Client.executeAndWait('createTemplate', { body: built.body });
    requireTemplateSucceeded(op, '保存模板');
    newName.value = '';
    message.success('已保存自定义模板（更新或删除不影响已应用设备）');
    await load();
  } catch (e) {
    actionError.value = describeTemplateError(e, '保存模板失败');
    message.error(actionError.value);
  } finally {
    creating.value = false;
  }
}

function openEdit(tpl: DS2Template) {
  editTarget.value = tpl;
  editDraft.value = extractEditTemplateDraft(tpl);
  editError.value = '';
  editOpen.value = true;
}

async function handleSaveEdit() {
  const tpl = editTarget.value;
  const draft = editDraft.value;
  if (!tpl || !draft) return;
  editError.value = '';
  const built = buildEditTemplateRequest(draft, tpl);
  if (!built.ok) {
    editError.value = built.message;
    return;
  }
  editSaving.value = true;
  try {
    const op = await ds2Client.executeAndWait('editTemplate', {
      pathParams: { templateId: tpl.templateId },
      revision: tpl.revision,
      body: built.body,
    });
    requireTemplateSucceeded(op, '更新模板');
    editOpen.value = false;
    message.success('已更新自定义模板（仅影响后续创建或重新应用）');
    await load();
  } catch (e) {
    editError.value = describeTemplateError(e, '更新模板失败');
    message.error(editError.value);
  } finally {
    editSaving.value = false;
  }
}

async function handleCopy(tpl: DS2Template) {
  actionError.value = '';
  copyingId.value = tpl.templateId;
  try {
    const op = await ds2Client.executeAndWait('copyTemplate', {
      pathParams: { templateId: tpl.templateId },
      revision: tpl.revision,
      body: { name: `${tpl.name} 副本` },
    });
    requireTemplateSucceeded(op, '复制模板');
    message.success('已复制模板');
    await load();
  } catch (e) {
    actionError.value = describeTemplateError(e, '复制模板失败');
    message.error(actionError.value);
  } finally {
    copyingId.value = '';
  }
}

async function requestDelete(tpl: DS2Template) {
  actionError.value = '';
  try {
    const plan = await ds2Client.preview('deleteTemplate', {
      pathParams: { templateId: tpl.templateId },
      revision: tpl.revision,
      body: { confirm: 'DELETE' },
    });
    deleteTarget.value = tpl;
    deletePlan.value = plan;
    deletePlanOpen.value = true;
  } catch (e) {
    actionError.value = describeTemplateError(e, '删除模板预检失败');
    message.error(actionError.value);
  }
}

async function confirmDelete(payload: { planId: string }) {
  const tpl = deleteTarget.value;
  if (!tpl) return;
  deleting.value = true;
  actionError.value = '';
  try {
    const op = await ds2Client.executeAndWait('deleteTemplate', {
      pathParams: { templateId: tpl.templateId },
      revision: tpl.revision,
      mode: 'EXECUTE',
      planId: payload.planId,
      confirm: 'YES',
      body: { confirm: 'DELETE' },
    });
    requireTemplateSucceeded(op, '删除模板');
    deletePlanOpen.value = false;
    deleteTarget.value = null;
    deletePlan.value = null;
    message.success('已删除自定义模板');
    await load();
  } catch (e) {
    actionError.value = describeTemplateError(e, '删除模板失败');
    message.error(actionError.value);
  } finally {
    deleting.value = false;
  }
}
</script>

<template>
  <a-drawer
    :open="open"
    :title="titleMap[kind]"
    :width="560"
    @update:open="(v: boolean) => emit('update:open', v)"
  >
    <p class="ds-caption mb-3">
      规则 36：模板全局跨场景复用，但更新或删除模板不会自动改写已有设备、轨迹或故障配置。
      <span v-if="applyTargetLabel">当前「选用」将预检并应用到设备：{{ applyTargetLabel }}。</span>
    </p>

    <a-alert
      v-if="actionError"
      type="error"
      show-icon
      closable
      class="mb-3"
      data-testid="template-manager-error"
      :message="actionError"
      @close="actionError = ''"
    />

    <div class="ds-card p-3 mb-4 space-y-2">
      <div class="text-xs font-medium">新建自定义模板</div>
      <div class="flex flex-wrap gap-2">
        <a-input
          v-model:value="newName"
          placeholder="模板名称"
          class="flex-1 min-w-[160px]"
          data-testid="template-create-name"
        />
        <a-select
          v-if="kind === 'DEVICE'"
          v-model:value="newDevicePreset"
          class="w-44"
          data-testid="template-create-preset"
        >
          <a-select-option v-for="p in DEVICE_TEMPLATE_PRESETS" :key="p.key" :value="p.key">
            {{ p.label }}
          </a-select-option>
        </a-select>
        <a-button
          type="primary"
          :loading="creating"
          data-testid="template-create-submit"
          @click="handleCreate"
        >
          <Plus class="w-3.5 h-3.5 inline mr-1" />
          保存模板
        </a-button>
      </div>
    </div>

    <a-list :loading="loading" :data-source="filtered" item-layout="horizontal">
      <template #renderItem="{ item }">
        <a-list-item :data-testid="`template-item-${item.templateId}`">
          <template #actions>
            <a-button
              size="small"
              type="link"
              :data-testid="`template-select-${item.templateId}`"
              @click="emit('select', item)"
            >
              选用
            </a-button>
            <a-button
              v-if="!item.builtIn"
              size="small"
              type="text"
              title="编辑模板"
              :data-testid="`template-edit-${item.templateId}`"
              @click="openEdit(item)"
            >
              <Pencil class="w-3.5 h-3.5" />
            </a-button>
            <a-button
              size="small"
              type="text"
              title="复制模板"
              :loading="copyingId === item.templateId"
              :data-testid="`template-copy-${item.templateId}`"
              @click="handleCopy(item)"
            >
              <Copy class="w-3.5 h-3.5" />
            </a-button>
            <a-button
              v-if="!item.builtIn"
              size="small"
              type="text"
              danger
              title="删除模板"
              :data-testid="`template-delete-${item.templateId}`"
              @click="requestDelete(item)"
            >
              <Trash2 class="w-3.5 h-3.5" />
            </a-button>
          </template>
          <a-list-item-meta :title="item.name">
            <template #description>
              <div class="flex items-center gap-2 text-xs">
                <a-tag :color="item.builtIn ? 'blue' : 'green'" class="m-0">
                  {{ item.builtIn ? '内置' : '自定义' }}
                </a-tag>
                <span class="ds-mono">{{ item.templateId }}</span>
                <span class="ds-mono">v{{ item.revision }}</span>
                <span v-if="describeTemplateMeta(item)" class="ds-caption">
                  {{ describeTemplateMeta(item) }}
                </span>
              </div>
            </template>
          </a-list-item-meta>
        </a-list-item>
      </template>
    </a-list>

    <a-modal
      v-model:open="editOpen"
      :title="editTarget ? `编辑模板「${editTarget.name}」` : '编辑模板'"
      ok-text="保存修改"
      cancel-text="取消"
      :confirm-loading="editSaving"
      @ok="handleSaveEdit"
    >
      <div v-if="editDraft" class="space-y-3" data-testid="template-edit-modal">
        <a-alert
          v-if="editError"
          type="error"
          show-icon
          data-testid="template-edit-error"
          :message="editError"
        />
        <a-form layout="vertical" class="space-y-2">
          <a-form-item label="模板名称" class="mb-2">
            <a-input v-model:value="editDraft.name" data-testid="template-edit-name" />
          </a-form-item>

          <template v-if="editDraft.kind === 'DEVICE'">
            <a-form-item label="设备预设" class="mb-2">
              <a-select v-model:value="editDraft.devicePreset">
                <a-select-option v-for="p in DEVICE_TEMPLATE_PRESETS" :key="p.key" :value="p.key">
                  {{ p.label }}
                </a-select-option>
              </a-select>
            </a-form-item>
            <div class="grid grid-cols-2 gap-2">
              <a-form-item label="默认媒体模式" class="mb-0">
                <a-select v-model:value="editDraft.mediaMode" data-testid="template-edit-media-mode">
                  <a-select-option value="ON_DEMAND">按需播放</a-select-option>
                  <a-select-option value="CONTINUOUS">连续时间轴</a-select-option>
                  <a-select-option value="SIGNAL_ONLY">仅信令</a-select-option>
                </a-select>
              </a-form-item>
              <a-form-item label="时钟偏移（ms）" class="mb-0">
                <a-input-number v-model:value="editDraft.clockOffsetMs" class="w-full" data-testid="template-edit-clock-offset" />
              </a-form-item>
            </div>
          </template>

          <template v-else-if="editDraft.kind === 'TRACK'">
            <div class="grid grid-cols-3 gap-2">
              <a-form-item label="模式" class="mb-0">
                <a-select v-model:value="editDraft.trackMode">
                  <a-select-option value="FIXED">FIXED</a-select-option>
                  <a-select-option value="MANUAL">MANUAL</a-select-option>
                  <a-select-option value="RANDOM">RANDOM</a-select-option>
                  <a-select-option value="ROUTE">ROUTE</a-select-option>
                </a-select>
              </a-form-item>
              <a-form-item label="重复" class="mb-0">
                <a-select v-model:value="editDraft.trackRepeat" :disabled="editDraft.trackMode !== 'ROUTE'">
                  <a-select-option value="ONCE">ONCE</a-select-option>
                  <a-select-option value="LOOP">LOOP</a-select-option>
                  <a-select-option value="PING_PONG">PING_PONG</a-select-option>
                </a-select>
              </a-form-item>
              <a-form-item label="速度 (m/s)" class="mb-0">
                <a-input-number v-model:value="editDraft.trackSpeedMps" :min="0.1" :max="1000" class="w-full" />
              </a-form-item>
            </div>
          </template>

          <template v-else>
            <div class="grid grid-cols-2 gap-2">
              <a-form-item label="故障类型" class="mb-0">
                <a-select v-model:value="editDraft.faultType">
                  <a-select-option v-for="ft in FAULT_TYPE_OPTIONS" :key="ft.value" :value="ft.value">
                    {{ ft.label }}（{{ ft.value }}）
                  </a-select-option>
                </a-select>
              </a-form-item>
              <a-form-item label="持续时长（秒）" class="mb-0">
                <a-input-number v-model:value="editDraft.faultDurationSeconds" :min="1" class="w-full" />
              </a-form-item>
            </div>
          </template>
        </a-form>
        <div class="ds-caption">仅更新模板本身（If-Match v{{ editTarget?.revision }}），不修改已应用设备。</div>
      </div>
    </a-modal>

    <PlanConfirmModal
      v-model:open="deletePlanOpen"
      :title="deleteTarget ? `删除自定义模板「${deleteTarget.name}」` : '删除自定义模板'"
      :plan="deletePlan"
      confirm-word="DELETE"
      :loading="deleting"
      @confirm="confirmDelete"
    />
  </a-drawer>
</template>
