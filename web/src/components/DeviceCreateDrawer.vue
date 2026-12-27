<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import { readAll } from '@/views/peers/peerOperations';
import AdvertisedIpField from './AdvertisedIpField.vue';
import { message } from 'ant-design-vue';
import { useRouter } from 'vue-router';
import { ds2Api, ds2Client } from '@/api/ds2';
import { DS2ApiError } from '@/api/client';
import type { DS2ListResponse, DS2Peer, DS2Template } from '@/api/types';
import { useSceneRequirement } from '@/composables/useSceneRequirement';
import {
  buildCreateDeviceRequest,
  isDeviceTemplate,
  ONVIF_PROFILE_OPTIONS,
  pickDefaultDeviceTemplate,
  readPeerId,
  readPeerName,
  readPeerRole,
  readPeerSource,
  readPeerTransport,
  readTemplateDefaults,
  type DS2DeviceKind,
  type DS2GbVersion,
  type DS2NetworkMode,
  type DS2OnvifProfile,
} from './deviceCreateContract';
import { describeCreateDeviceError, describeCreateDeviceOutcome } from './deviceCreateOutcome';

const props = defineProps<{
  open: boolean;
  sceneId: string;
}>();

const emit = defineEmits<{
  (e: 'update:open', val: boolean): void;
  (e: 'created', deviceId?: string): void;
}>();

const templates = ref<DS2Template[]>([]);
const peers = ref<DS2Peer[]>([]);
const metaLoading = ref(false);
const metaError = ref('');
const peerWarning = ref('');
const submitting = ref(false);
const activeCollapse = ref<string[]>([]);
const fieldErrors = ref<Record<string, string>>({});
const submitError = ref('');
const router = useRouter();
// Devices belong to a scene: explain why creation is unavailable instead of ignoring the click.
const sceneBlocker = useSceneRequirement(() => props.sceneId);

function goToScenes() {
  emit('update:open', false);
  router.push('/scenes');
}

const form = reactive({
  templateId: '',
  name: '',
  kind: 'IPC' as DS2DeviceKind,
  enableGb: true,
  enableOnvif: true,
  peerIds: [] as string[],
  channelCount: 16,
  networkMode: 'SHARED_IP' as DS2NetworkMode,
  bindIp: '',
  advertisedIp: '',
  listenerId: '',
  sipPort: undefined as number | undefined,
  soapPort: undefined as number | undefined,
  gbVersion: '2016' as DS2GbVersion,
  onvifProfiles: ['S'] as DS2OnvifProfile[],
  startNow: true,
});

const selectedTemplate = computed(() =>
  templates.value.find((t) => t.templateId === form.templateId),
);

const templateBlocked = computed(() =>
  !sceneBlocker.value && !metaLoading.value && !selectedTemplate.value,
);

const gbUpperPeers = computed(() =>
  peers.value.filter((p) => readPeerRole(p) === 'GB_UPPER' && Boolean(readPeerId(p))),
);

const externalSelectedNames = computed(() =>
  gbUpperPeers.value
    .filter((p) => readPeerSource(p) === 'EXTERNAL' && form.peerIds.includes(readPeerId(p)))
    .map((p) => readPeerName(p)),
);

function formatTemplateMeta(tpl: DS2Template): string {
  const defs = readTemplateDefaults(tpl);
  const parts: string[] = [defs.kind];
  if (defs.channelCount > 1) parts.push(`${defs.channelCount} 路`);
  if (defs.capabilities.includes('POSITION')) parts.push('移动');
  else if (defs.capabilities.includes('PTZ')) parts.push('云台');
  parts.push(tpl.builtIn ? '内置模板' : '自定义');
  return parts.join(' · ');
}

function expandPanelsForFields(fields: Iterable<string>) {
  for (const field of fields) {
    if (field.includes('network') || field.includes('Port') || field.includes('bindIp') || field.includes('listenerId')) {
      if (!activeCollapse.value.includes('network')) activeCollapse.value.push('network');
    }
    if (field.includes('profiles') || field.includes('gbVersion')) {
      if (!activeCollapse.value.includes('protocol')) activeCollapse.value.push('protocol');
    }
  }
}

async function loadMeta() {
  if (!props.sceneId) return;
  metaLoading.value = true;
  metaError.value = '';
  peerWarning.value = '';
  try {
    const [tplResult, peerResult] = await Promise.allSettled([
      ds2Api.templates<DS2ListResponse<DS2Template>>({ query: { type: 'DEVICE' } }),
      readAll<DS2Peer>('peers', { pathParams: { sceneId: props.sceneId } }),
    ]);

    if (tplResult.status === 'fulfilled') {
      templates.value = (tplResult.value.items || []).filter(isDeviceTemplate);
      if (templates.value.length === 0) {
        metaError.value = '未获取到可用的 DEVICE 类型模板，无法创建设备';
      }
    } else {
      templates.value = [];
      metaError.value = `加载设备模板失败：${describeCreateDeviceError(tplResult.reason)}`;
    }

    if (peerResult.status === 'fulfilled') {
      peers.value = peerResult.value;
      const validIds = new Set(gbUpperPeers.value.map(readPeerId));
      form.peerIds = form.peerIds.filter((id) => validIds.has(id));
      const defaultLocal = gbUpperPeers.value.length === 1 && gbUpperPeers.value.find((p) => readPeerSource(p) === 'LOCAL');
      if (defaultLocal && form.peerIds.length === 0) {
        form.peerIds = [readPeerId(defaultLocal)];
      }
    } else {
      peers.value = [];
      peerWarning.value = `国标上级列表加载失败：${describeCreateDeviceError(peerResult.reason)}（可先不选上级创建设备）`;
    }
  } finally {
    metaLoading.value = false;
  }
}

watch(
  () => props.open,
  async (v) => {
    if (v) {
      fieldErrors.value = {};
      submitError.value = '';
      await loadMeta();
      const target =
        templates.value.find((t) => t.templateId === form.templateId) ||
        pickDefaultDeviceTemplate(templates.value);
      if (target) {
        applyTemplateSelection(target.templateId);
      } else {
        form.templateId = '';
      }
    }
  },
);

function applyTemplateSelection(templateId: string) {
  form.templateId = templateId;
  const tpl = templates.value.find((t) => t.templateId === templateId);
  if (!tpl) return;
  const defs = readTemplateDefaults(tpl);
  form.kind = defs.kind;
  form.enableGb = defs.protocols.includes('GB28181');
  form.enableOnvif = defs.protocols.includes('ONVIF');
  form.onvifProfiles = [...defs.profiles];
  if (defs.kind === 'NVR') {
    form.channelCount = defs.channelCount;
  }
}

function resetAfterSuccess() {
  form.name = '';
  form.networkMode = 'SHARED_IP';
  form.bindIp = '';
  form.advertisedIp = '';
  form.peerIds = [];
  form.listenerId = '';
  form.sipPort = undefined;
  form.soapPort = undefined;
}

async function handleSubmit() {
  submitError.value = '';
  fieldErrors.value = {};
  if (sceneBlocker.value || !props.sceneId) {
    const reason = sceneBlocker.value?.title || '请先创建或选择场景';
    submitError.value = reason;
    message.warning(reason);
    return;
  }

  const built = buildCreateDeviceRequest(form, selectedTemplate.value, gbUpperPeers.value);
  if (!built.ok) {
    fieldErrors.value = built.fieldErrors;
    submitError.value = built.message;
    expandPanelsForFields(Object.keys(built.fieldErrors));
    message.warning(built.message);
    return;
  }

  submitting.value = true;
  try {
    let planId: string | undefined;
    if (built.needsPlan) {
      const plan = await ds2Client.preview('createDevice', {
        pathParams: { sceneId: props.sceneId },
        body: built.body,
      });
      if (!plan.executable) {
        const nextErrs: Record<string, string> = {};
        for (const iss of plan.issues || []) {
          nextErrs[iss.field || 'general'] = iss.message || '创建预检未通过';
        }
        fieldErrors.value = nextErrs;
        expandPanelsForFields(Object.keys(nextErrs));
        const detail = (plan.issues || [])
          .map((i) => i.message || i.code)
          .filter(Boolean)
          .join('；');
        submitError.value = detail ? `创建预检未通过：${detail}` : '创建预检未通过，请检查配置后重试';
        message.error(submitError.value);
        return;
      }
      planId = plan.planId;
    }

    const op = await ds2Client.executeAndWait('createDevice', {
      pathParams: { sceneId: props.sceneId },
      body: built.body,
      mode: 'EXECUTE',
      planId,
    });
    const outcome = describeCreateDeviceOutcome(op, form.startNow);
    if (outcome.level === 'error') {
      // Keep the draft so the user can adjust and retry; refresh only if a device record exists.
      submitError.value = outcome.message;
      message.error(outcome.message);
      if (outcome.created) emit('created', op.deviceId);
      return;
    }
    if (outcome.level === 'warning') message.warning(outcome.message);
    else message.success(outcome.message);
    resetAfterSuccess();
    emit('update:open', false);
    emit('created', op.deviceId);
  } catch (e) {
    submitError.value = describeCreateDeviceError(e);
    if (e instanceof DS2ApiError && e.issues?.length) {
      const nextErrs: Record<string, string> = {};
      for (const iss of e.issues) {
        nextErrs[iss.field || 'general'] = iss.message || e.message;
      }
      fieldErrors.value = nextErrs;
      expandPanelsForFields(Object.keys(nextErrs));
    }
    message.error(submitError.value);
  } finally {
    submitting.value = false;
  }
}
</script>

<template>
  <a-drawer
    :open="open"
    title="创建模拟设备"
    placement="right"
    :width="520"
    :mask-closable="true"
    @update:open="(v: boolean) => emit('update:open', v)"
  >
    <a-alert
      v-if="sceneBlocker"
      :type="sceneBlocker.reason === 'LOADING' ? 'info' : 'warning'"
      show-icon
      class="mb-3"
      data-testid="create-device-blocker"
      :message="sceneBlocker.title"
      :description="sceneBlocker.detail"
    >
      <template v-if="sceneBlocker.canManageScenes" #action>
        <a-button size="small" type="primary" data-testid="create-device-go-scenes" @click="goToScenes">
          前往场景管理
        </a-button>
      </template>
    </a-alert>
    <a-alert
      v-if="metaError && !sceneBlocker"
      type="error"
      show-icon
      class="mb-3"
      data-testid="create-device-meta-error"
      :message="metaError"
    />
    <a-alert
      v-if="submitError && !sceneBlocker"
      type="error"
      show-icon
      closable
      class="mb-3"
      data-testid="create-device-error"
      :message="submitError"
      @close="submitError = ''"
    />
    <a-form layout="vertical" class="space-y-2">
      <a-form-item
        label="设备模板（内置默认值一键创建）"
        :validate-status="fieldErrors['/templateId'] ? 'error' : undefined"
        :help="fieldErrors['/templateId']"
      >
        <div v-if="metaLoading" class="ds-caption py-2">正在加载设备模板…</div>
        <div v-else-if="templates.length === 0" class="ds-caption py-2">暂无可用设备模板</div>
        <div v-else class="grid grid-cols-2 gap-2">
          <button
            v-for="tpl in templates"
            :key="tpl.templateId"
            type="button"
            class="ds-pressable p-2.5 rounded-lg border text-left cursor-pointer"
            :data-testid="`create-device-tpl-${tpl.templateId}`"
            :class="
              form.templateId === tpl.templateId
                ? 'border-[var(--ds-primary)] bg-[var(--ds-primary-soft)]'
                : 'border-[var(--ds-border)] bg-[var(--ds-surface)]'
            "
            @click="applyTemplateSelection(tpl.templateId)"
          >
            <div class="text-sm font-medium">{{ tpl.name }}</div>
            <div class="ds-caption">{{ formatTemplateMeta(tpl) }}</div>
          </button>
        </div>
      </a-form-item>

      <a-form-item
        label="设备名称"
        :validate-status="fieldErrors['/overrides/name'] ? 'error' : undefined"
        :help="fieldErrors['/overrides/name']"
      >
        <a-input
          v-model:value="form.name"
          placeholder="留空则按模板自动生成"
          data-testid="create-device-name"
        />
      </a-form-item>

      <a-form-item
        label="启用协议"
        :validate-status="fieldErrors['/overrides/protocols'] ? 'error' : undefined"
        :help="fieldErrors['/overrides/protocols']"
      >
        <div class="flex items-center gap-4">
          <a-checkbox v-model:checked="form.enableGb">GB28181</a-checkbox>
          <a-checkbox v-model:checked="form.enableOnvif">ONVIF</a-checkbox>
        </div>
      </a-form-item>

      <a-form-item
        v-if="form.enableGb"
        label="国标注册上级（可选；默认选中本地测试上级）"
        :help="peerWarning || fieldErrors['/overrides/uppers'] || undefined"
        :validate-status="fieldErrors['/overrides/uppers'] ? 'error' : peerWarning ? 'warning' : undefined"
      >
        <a-select
          v-model:value="form.peerIds"
          mode="multiple"
          placeholder="选择一个或多个国标上级（可留空）"
          allow-clear
          data-testid="create-device-peers"
        >
          <a-select-option
            v-for="p in gbUpperPeers"
            :key="readPeerId(p)"
            :value="readPeerId(p)"
          >
            {{ readPeerName(p) }}
            （{{ readPeerSource(p) === 'EXTERNAL' ? '外部目标' : '本地模拟' }} · {{ readPeerTransport(p) }}）
          </a-select-option>
        </a-select>
      </a-form-item>

      <div v-if="form.kind === 'NVR'" class="space-y-2">
        <a-form-item
          label="NVR 通道数"
          class="mb-0"
          :validate-status="fieldErrors['/channelCount'] ? 'error' : undefined"
          :help="fieldErrors['/channelCount']"
        >
          <a-input-number v-model:value="form.channelCount" :min="1" :max="64" class="w-full" />
        </a-form-item>
        <div class="ds-caption">
          默认创建内置虚拟通道；如需混合接入同场景模拟 IPC，请在创建后进入设备配置关联。
        </div>
      </div>

      <a-collapse v-model:active-key="activeCollapse" ghost class="border border-[var(--ds-border)] rounded-lg">
        <a-collapse-panel key="network" header="网络配置（默认共享 IP 自动分配端口）">
          <div class="space-y-3">
            <a-form-item label="网络模式" class="mb-2">
              <a-select v-model:value="form.networkMode" data-testid="create-device-network-mode">
                <a-select-option value="SHARED_IP">共享 IP · 独立端口（默认）</a-select-option>
                <a-select-option value="DEDICATED_IP">已有独立 IP</a-select-option>
                <a-select-option value="SHARED_LISTENER">共享 IP 与服务端口</a-select-option>
              </a-select>
            </a-form-item>
            <a-form-item
              v-if="form.networkMode === 'SHARED_LISTENER'"
              label="共享监听 ID（listenerId）"
              class="mb-2"
              :validate-status="fieldErrors['/overrides/network/listenerId'] ? 'error' : undefined"
              :help="fieldErrors['/overrides/network/listenerId']"
            >
              <a-input
                v-model:value="form.listenerId"
                placeholder="例如 listener-sip-1"
                data-testid="create-device-listener-id"
              />
            </a-form-item>
            <div class="grid grid-cols-2 gap-2">
              <a-form-item
                :label="form.networkMode === 'DEDICATED_IP' ? '绑定地址（必填）' : '绑定地址（可选）'"
                class="mb-0"
                :validate-status="fieldErrors['/overrides/network/bindIp'] ? 'error' : undefined"
                :help="fieldErrors['/overrides/network/bindIp']"
              >
                <a-input
                  v-model:value="form.bindIp"
                  placeholder="默认系统设置"
                  data-testid="create-device-bind-ip"
                />
              </a-form-item>
              <a-form-item
                label="SIP 端口（可选）"
                class="mb-0"
                :validate-status="fieldErrors['/overrides/network/sipPort'] ? 'error' : undefined"
                :help="fieldErrors['/overrides/network/sipPort']"
              >
                <a-input-number
                  v-model:value="form.sipPort"
                  :min="1"
                  :max="65535"
                  class="w-full"
                  placeholder="自动"
                  data-testid="create-device-sip-port"
                />
              </a-form-item>
            </div>
            <AdvertisedIpField v-model="form.advertisedIp" :bind-ip="form.bindIp" :error="fieldErrors['/overrides/network/advertisedIp']" />
            <a-form-item
              v-if="form.enableOnvif"
              label="ONVIF SOAP 端口（可选）"
              class="mb-0"
              :validate-status="fieldErrors['/overrides/network/soapPort'] ? 'error' : undefined"
              :help="fieldErrors['/overrides/network/soapPort']"
            >
              <a-input-number
                v-model:value="form.soapPort"
                :min="1"
                :max="65535"
                class="w-full"
                placeholder="自动"
                data-testid="create-device-soap-port"
              />
            </a-form-item>
          </div>
        </a-collapse-panel>

        <a-collapse-panel key="protocol" header="协议参数与默认素材">
          <div class="space-y-2">
            <a-form-item
              v-if="form.enableGb"
              label="GB/T 28181 标准版本（随所选上级绑定生效）"
              class="mb-2"
            >
              <a-select
                v-model:value="form.gbVersion"
                :disabled="form.peerIds.length === 0"
                data-testid="create-device-gb-version"
              >
                <a-select-option value="2016">GB/T 28181-2016（默认）</a-select-option>
                <a-select-option value="2022">GB/T 28181-2022</a-select-option>
                <a-select-option value="2011">GB/T 28181-2011（未独立验证）</a-select-option>
              </a-select>
              <div v-if="form.peerIds.length === 0" class="ds-caption mt-1">
                未选择国标上级时无需指定绑定版本；后续添加上级时再选择。
              </div>
            </a-form-item>
            <a-form-item
              v-if="form.enableOnvif"
              label="ONVIF Profile"
              class="mb-2"
              :validate-status="fieldErrors['/overrides/profiles'] ? 'error' : undefined"
              :help="fieldErrors['/overrides/profiles']"
            >
              <a-checkbox-group
                v-model:value="form.onvifProfiles"
                :options="ONVIF_PROFILE_OPTIONS.map((p) => ({ label: `Profile ${p}`, value: p }))"
                data-testid="create-device-onvif-profiles"
              />
            </a-form-item>
            <div class="ds-caption">
              内置测试素材：统一使用内置动态测试素材（叠加设备名、通道、时间与帧号），无需选择或上传文件。
            </div>
          </div>
        </a-collapse-panel>
      </a-collapse>

      <a-alert
        v-if="form.startNow && externalSelectedNames.length > 0"
        type="info"
        show-icon
        :message="`开机后将向外部上级发起注册：${externalSelectedNames.join('、')}`"
      />
    </a-form>

    <template #footer>
      <div class="flex items-center justify-between gap-2">
        <a-checkbox v-model:checked="form.startNow" data-testid="create-device-autostart">
          创建后自动开机
        </a-checkbox>
        <div class="flex items-center gap-2">
          <a-button @click="emit('update:open', false)">取消</a-button>
          <a-button
            type="primary"
            :loading="submitting"
            :disabled="Boolean(sceneBlocker) || templateBlocked || metaLoading"
            :title="sceneBlocker?.title || (templateBlocked ? '无可用设备模板' : undefined)"
            data-testid="create-device-submit"
            @click="handleSubmit"
          >
            创建设备
          </a-button>
        </div>
      </div>
    </template>
  </a-drawer>
</template>
