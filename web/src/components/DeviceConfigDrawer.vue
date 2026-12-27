<script setup lang="ts">
import { Check, RotateCcw, Save } from 'lucide-vue-next';
import { computed, reactive, ref, watch } from 'vue';
import AdvertisedIpField from './AdvertisedIpField.vue';
import { message } from 'ant-design-vue';
import { ds2Client } from '@/api/ds2';
import { DS2ApiError } from '@/api/client';
import type { DS2Device, DS2Peer, DS2Template } from '@/api/types';
import ApplyTemplateModal from '@/components/ApplyTemplateModal.vue';
import RevisionConflictModal from '@/components/RevisionConflictModal.vue';
import TemplateManagerDrawer from '@/components/TemplateManagerDrawer.vue';
import {
  ONVIF_PROFILE_OPTIONS,
  readPeerId,
  readPeerName,
  readPeerRole,
  readPeerTransport,
} from './deviceCreateContract';
import {
  buildConfigureDeviceRequest,
  deviceSupportsTrack,
  loadDeviceConfigDraft,
  resolveDeviceId,
  type DeviceConfigDraft,
} from './deviceConfigContract';
import { describeTemplateError, requireTemplateSucceeded } from './templateContract';

const props = defineProps<{
  open: boolean;
  sceneId: string;
  device: DS2Device | null;
  peers: DS2Peer[];
}>();

const emit = defineEmits<{
  (e: 'update:open', val: boolean): void;
  (e: 'saved'): void;
}>();

const activeTab = ref('basic');
const applyMode = ref<'NOW' | 'LATER'>('NOW');
const saving = ref(false);
const pendingBusy = ref(false);
const formError = ref('');
const fieldErrors = ref<Record<string, string>>({});
const tplDrawerOpen = ref(false);
const tplDrawerKind = ref<'TRACK' | 'FAULT'>('TRACK');
const applyTplOpen = ref(false);
const applyTplTarget = ref<DS2Template | null>(null);

const conflictOpen = ref(false);
const conflictRev = ref<number | undefined>();
const conflictDiff = ref<Array<{ field: string; before?: unknown; after?: unknown }>>([]);
const conflictNotice = ref('');
const preserveDraftOnce = ref(false);
const lastSyncedDeviceId = ref('');

const draft = reactive<DeviceConfigDraft>({
  name: '',
  enableGb: true,
  enableOnvif: true,
  peerIds: [],
  gbVersion: '2016',
  onvifProfiles: ['S'],
  networkMode: 'SHARED_IP',
  bindIp: '',
  advertisedIp: '',
  listenerId: '',
  sipPort: undefined,
  soapPort: undefined,
  mediaMode: 'ON_DEMAND',
  archiveEnabled: true,
  archiveHealth: 'HEALTHY',
  clockTimeZone: 'UTC',
  clockOffsetMs: 0,
  trackMode: 'ROUTE',
  trackRepeat: 'LOOP',
  trackSpeedMps: 5,
  trackRadiusM: 50,
  trackPoints: [
    { longitude: 120.1551, latitude: 30.2741, altitudeM: 15, dwellSeconds: 2 },
    { longitude: 120.1651, latitude: 30.2841, altitudeM: 15, dwellSeconds: 2 },
  ],
  autoStart: false,
});

const deviceId = computed(() => resolveDeviceId(props.device));
const gbUpperPeers = computed(() =>
  props.peers.filter((p) => readPeerRole(p) === 'GB_UPPER' && Boolean(readPeerId(p))),
);
const supportsTrack = computed(() => deviceSupportsTrack(props.device));
const faultRules = computed(() => props.device?.saved.faultRules || []);

function syncDraft(dev: DS2Device | null) {
  if (!dev) return;
  Object.assign(draft, loadDeviceConfigDraft(dev));
  formError.value = '';
  fieldErrors.value = {};
}

watch(
  () => [props.open, deviceId.value, props.device?.revision],
  ([isOpen, curId, curRev], oldVals) => {
    if (!isOpen) {
      preserveDraftOnce.value = false;
      conflictNotice.value = '';
      return;
    }
    const prevOpen = oldVals?.[0];
    const idChanged = String(curId || '') !== lastSyncedDeviceId.value;
    if (idChanged) {
      activeTab.value = 'basic';
      preserveDraftOnce.value = false;
      conflictNotice.value = '';
    }
    if (preserveDraftOnce.value && !idChanged && prevOpen) {
      preserveDraftOnce.value = false;
      conflictNotice.value = `已同步最新版本 v${String(curRev ?? '')}，你的本地草稿已保留；核对后可重新提交。`;
      return;
    }
    syncDraft(props.device);
    lastSyncedDeviceId.value = String(curId || '');
    conflictNotice.value = '';
  },
);

async function handleSave() {
  if (!props.device || !deviceId.value) return;
  formError.value = '';
  fieldErrors.value = {};
  const built = buildConfigureDeviceRequest(draft, props.device, applyMode.value, false, gbUpperPeers.value);
  if (!built.ok) {
    formError.value = built.message;
    fieldErrors.value = built.fieldErrors;
    message.warning(built.message);
    return;
  }

  saving.value = true;
  try {
    const plan = await ds2Client.preview('configureDevice', {
      pathParams: { sceneId: props.sceneId, deviceId: deviceId.value },
      revision: props.device.revision,
      body: built.body,
    });
    if (!plan.executable) {
      const nextErrs: Record<string, string> = {};
      for (const iss of plan.issues || []) nextErrs[iss.field || 'general'] = iss.message || '预检未通过';
      fieldErrors.value = nextErrs;
      formError.value = (plan.issues || []).map((i) => i.message || i.code).filter(Boolean).join('；') || '配置预检未通过';
      message.error(formError.value);
      return;
    }
    const op = await ds2Client.executeAndWait('configureDevice', {
      pathParams: { sceneId: props.sceneId, deviceId: deviceId.value },
      revision: props.device.revision,
      mode: 'EXECUTE',
      planId: plan.planId,
      body: built.body,
    });
    requireTemplateSucceeded(op, '保存设备配置');
    message.success(
      applyMode.value === 'LATER'
        ? '设备配置已保存为待生效，当前预览与会话保持不中断'
        : '设备配置已保存并应用',
    );
    emit('saved');
    if (applyMode.value === 'NOW') {
      emit('update:open', false);
    }
  } catch (e) {
    if (e instanceof DS2ApiError && e.isRevisionConflict) {
      conflictRev.value = e.currentRevision;
      conflictDiff.value = e.diff || [];
      conflictOpen.value = true;
    } else {
      formError.value = describeTemplateError(e, '保存设备配置失败');
      message.error(formError.value);
    }
  } finally {
    saving.value = false;
  }
}

async function handlePendingAction(action: 'APPLY' | 'DISCARD') {
  if (!props.device || !deviceId.value) return;
  formError.value = '';
  pendingBusy.value = true;
  try {
    const body = { revision: props.device.revision, action };
    const plan = await ds2Client.preview('applyDevice', {
      pathParams: { sceneId: props.sceneId, deviceId: deviceId.value },
      revision: props.device.revision,
      body,
    });
    if (!plan.executable) {
      formError.value = (plan.issues || []).map((i) => i.message || i.code).filter(Boolean).join('；') || '待生效配置预检未通过';
      message.error(formError.value);
      return;
    }
    const op = await ds2Client.executeAndWait('applyDevice', {
      pathParams: { sceneId: props.sceneId, deviceId: deviceId.value },
      revision: props.device.revision,
      mode: 'EXECUTE',
      planId: plan.planId,
      body,
    });
    requireTemplateSucceeded(op, action === 'APPLY' ? '应用待生效配置' : '放弃待生效配置');
    message.success(action === 'APPLY' ? '待生效设备配置已应用' : '已放弃待生效修改');
    emit('saved');
  } catch (e) {
    if (e instanceof DS2ApiError && e.isRevisionConflict) {
      conflictRev.value = e.currentRevision;
      conflictDiff.value = e.diff || [];
      conflictOpen.value = true;
    } else {
      formError.value = describeTemplateError(e, '处理待生效配置失败');
      message.error(formError.value);
    }
  } finally {
    pendingBusy.value = false;
  }
}

function openTemplateDrawer(kind: 'TRACK' | 'FAULT') {
  tplDrawerKind.value = kind;
  tplDrawerOpen.value = true;
}

function handleSelectSubTemplate(tpl: DS2Template) {
  tplDrawerOpen.value = false;
  applyTplTarget.value = tpl;
  applyTplOpen.value = true;
}
</script>

<template>
  <a-drawer
    :open="open"
    :title="device ? `设备配置 · ${device.saved.name}` : '设备配置'"
    placement="right"
    :width="560"
    @update:open="(v: boolean) => emit('update:open', v)"
  >
    <template v-if="device">
      <a-alert
        v-if="device.applyState === 'PENDING'"
        type="warning"
        show-icon
        class="mb-3"
        data-testid="device-config-pending-banner"
        :message="`存在待生效配置（saved v${device.revision} ≠ active v${device.activeRevision}）`"
      >
        <template #action>
          <div class="flex gap-1.5">
            <a-button
              size="small"
              type="primary"
              :loading="pendingBusy"
              data-testid="device-pending-apply-btn"
              @click="handlePendingAction('APPLY')"
            >
              <Check class="w-3 h-3 inline mr-0.5" />
              应用
            </a-button>
            <a-button
              size="small"
              :loading="pendingBusy"
              data-testid="device-pending-discard-btn"
              @click="handlePendingAction('DISCARD')"
            >
              <RotateCcw class="w-3 h-3 inline mr-0.5" />
              放弃
            </a-button>
          </div>
        </template>
      </a-alert>

      <a-alert
        v-if="conflictNotice"
        type="info"
        show-icon
        closable
        class="mb-3"
        data-testid="device-config-conflict-retained"
        :message="conflictNotice"
        @close="conflictNotice = ''"
      >
        <template #action>
          <a-button
            size="small"
            type="link"
            data-testid="device-config-discard-draft-btn"
            @click="
              () => {
                syncDraft(props.device);
                conflictNotice = '';
              }
            "
          >
            放弃草稿并载入最新
          </a-button>
        </template>
      </a-alert>

      <a-alert
        v-if="formError"
        type="error"
        show-icon
        closable
        class="mb-3"
        data-testid="device-config-error"
        :message="formError"
        @close="formError = ''"
      />

      <a-tabs v-model:active-key="activeTab" size="small">
        <a-tab-pane key="basic" tab="基本与协议">
          <a-form layout="vertical">
            <a-form-item
              label="设备名称"
              :validate-status="fieldErrors['/patch/name'] ? 'error' : undefined"
              :help="fieldErrors['/patch/name']"
            >
              <a-input v-model:value="draft.name" data-testid="device-config-name" />
            </a-form-item>
            <a-form-item
              label="启用协议"
              :validate-status="fieldErrors['/patch/protocols'] ? 'error' : undefined"
              :help="fieldErrors['/patch/protocols']"
            >
              <div class="flex gap-4">
                <a-checkbox v-model:checked="draft.enableGb">GB28181</a-checkbox>
                <a-checkbox v-model:checked="draft.enableOnvif">ONVIF</a-checkbox>
              </div>
            </a-form-item>
            <a-form-item v-if="draft.enableGb" label="GB28181 版本与多上级绑定">
              <div class="ds-caption mb-1">已绑定的上级保留各自版本和授权。更改版本将同步到所有选中上级。</div>
              <a-select v-model:value="draft.gbVersion" class="mb-2" :disabled="draft.peerIds.length === 0">
                <a-select-option value="2016">GB/T 28181-2016</a-select-option>
                <a-select-option value="2022">GB/T 28181-2022</a-select-option>
                <a-select-option value="2011">GB/T 28181-2011</a-select-option>
              </a-select>
              <a-select v-model:value="draft.peerIds" mode="multiple" allow-clear placeholder="选择国标上级">
                <a-select-option
                  v-for="p in gbUpperPeers"
                  :key="readPeerId(p)"
                  :value="readPeerId(p)"
                >
                  {{ readPeerName(p) }} · {{ readPeerTransport(p) }}
                </a-select-option>
              </a-select>
            </a-form-item>
            <a-form-item
              v-if="draft.enableOnvif"
              label="ONVIF Profile"
              :validate-status="fieldErrors['/patch/profiles'] ? 'error' : undefined"
              :help="fieldErrors['/patch/profiles']"
            >
              <a-checkbox-group
                v-model:value="draft.onvifProfiles"
                :options="ONVIF_PROFILE_OPTIONS.map((p) => ({ label: `Profile ${p}`, value: p }))"
                data-testid="device-config-profiles"
              />
            </a-form-item>
            <a-checkbox v-model:checked="draft.autoStart" data-testid="device-config-autostart">
              服务重启后自动开机
            </a-checkbox>
          </a-form>
        </a-tab-pane>

        <a-tab-pane key="network" tab="网络与媒体">
          <a-form layout="vertical">
            <a-form-item label="网络模式">
              <a-select v-model:value="draft.networkMode">
                <a-select-option value="SHARED_IP">共享 IP · 独立端口</a-select-option>
                <a-select-option value="DEDICATED_IP">已有独立 IP</a-select-option>
                <a-select-option value="SHARED_LISTENER">共享 IP 与服务端口</a-select-option>
              </a-select>
            </a-form-item>
            <a-form-item
              v-if="draft.networkMode === 'SHARED_LISTENER'"
              label="共享监听 ID（listenerId）"
              :validate-status="fieldErrors['/patch/network/listenerId'] ? 'error' : undefined"
              :help="fieldErrors['/patch/network/listenerId']"
            >
              <a-input v-model:value="draft.listenerId" />
            </a-form-item>
            <AdvertisedIpField v-model="draft.advertisedIp" :bind-ip="draft.bindIp" :error="fieldErrors['/patch/network/advertisedIp']" />
            <div class="grid grid-cols-1 sm:grid-cols-3 gap-2">
              <a-form-item
                label="绑定 IP"
                :validate-status="fieldErrors['/patch/network/bindIp'] ? 'error' : undefined"
                :help="fieldErrors['/patch/network/bindIp']"
              >
                <a-input v-model:value="draft.bindIp" placeholder="默认" />
              </a-form-item>
              <a-form-item
                label="SIP 端口"
                :validate-status="fieldErrors['/patch/network/sipPort'] ? 'error' : undefined"
                :help="fieldErrors['/patch/network/sipPort']"
              >
                <a-input-number v-model:value="draft.sipPort" :min="1" :max="65535" class="w-full" placeholder="自动" />
              </a-form-item>
              <a-form-item
                label="ONVIF SOAP 端口"
                :validate-status="fieldErrors['/patch/network/soapPort'] ? 'error' : undefined"
                :help="fieldErrors['/patch/network/soapPort']"
              >
                <a-input-number v-model:value="draft.soapPort" :min="1" :max="65535" class="w-full" placeholder="自动" />
              </a-form-item>
            </div>
            <a-form-item label="媒体模式">
              <a-select v-model:value="draft.mediaMode" data-testid="device-config-media-mode">
                <a-select-option value="ON_DEMAND">按需播放</a-select-option>
                <a-select-option value="CONTINUOUS">连续时间轴</a-select-option>
                <a-select-option value="SIGNAL_ONLY">仅信令</a-select-option>
              </a-select>
            </a-form-item>
            <div class="grid grid-cols-2 gap-2">
              <a-form-item label="模拟录像状态">
                <div class="flex items-center gap-2">
                  <a-checkbox v-model:checked="draft.archiveEnabled">启用</a-checkbox>
                  <a-select v-model:value="draft.archiveHealth" size="small" class="flex-1">
                    <a-select-option value="HEALTHY">HEALTHY</a-select-option>
                    <a-select-option value="FULL">FULL</a-select-option>
                    <a-select-option value="ERROR">ERROR</a-select-option>
                  </a-select>
                </div>
              </a-form-item>
              <a-form-item label="设备时区 / 偏移（ms）">
                <div class="flex gap-1.5">
                  <a-input v-model:value="draft.clockTimeZone" class="w-28" placeholder="UTC" />
                  <a-input-number v-model:value="draft.clockOffsetMs" class="flex-1" data-testid="device-config-clock-offset" />
                </div>
              </a-form-item>
            </div>
          </a-form>
        </a-tab-pane>

        <a-tab-pane key="rules" tab="轨迹与故障规则">
          <div class="space-y-4">
            <div class="ds-card p-3 space-y-2">
              <div class="flex items-center justify-between">
                <span class="text-xs font-semibold">移动轨迹配置（就地管理模板）</span>
                <a-button size="small" type="link" data-testid="config-manage-track-tpl" @click="openTemplateDrawer('TRACK')">
                  管理轨迹模板
                </a-button>
              </div>
              <div v-if="supportsTrack" class="grid grid-cols-3 gap-2">
                <a-select v-model:value="draft.trackMode" size="small">
                  <a-select-option value="FIXED">固定位置</a-select-option>
                  <a-select-option value="MANUAL">手动更新</a-select-option>
                  <a-select-option value="RANDOM">随机移动</a-select-option>
                  <a-select-option value="ROUTE">沿轨迹移动</a-select-option>
                </a-select>
                <a-select v-model:value="draft.trackRepeat" size="small" :disabled="draft.trackMode !== 'ROUTE'">
                  <a-select-option value="ONCE">单次</a-select-option>
                  <a-select-option value="LOOP">循环</a-select-option>
                  <a-select-option value="PING_PONG">往返</a-select-option>
                </a-select>
                <a-input-number
                  v-model:value="draft.trackSpeedMps"
                  size="small"
                  :min="0.1"
                  :max="1000"
                  :disabled="draft.trackMode === 'FIXED' || draft.trackMode === 'MANUAL'"
                  addon-after="m/s"
                />
              </div>
              <div v-else class="ds-caption">
                当前设备未包含位置/轨迹能力；可点击「管理轨迹模板」维护或直接应用轨迹模板。
              </div>
            </div>

            <div class="ds-card p-3 space-y-2">
              <div class="flex items-center justify-between">
                <span class="text-xs font-semibold">持久故障规则（就地管理模板）</span>
                <a-button size="small" type="link" data-testid="config-manage-fault-tpl" @click="openTemplateDrawer('FAULT')">
                  管理故障模板
                </a-button>
              </div>
              <div v-if="faultRules.length === 0" class="ds-caption">
                暂无持久故障规则；受控故障仅作用于模拟器对象，不改宿主机网络。
              </div>
              <div v-else class="space-y-1" data-testid="device-config-fault-rules">
                <div
                  v-for="(fr, idx) in faultRules"
                  :key="idx"
                  class="text-xs ds-mono bg-[var(--ds-canvas)] px-2 py-1 rounded flex justify-between gap-2"
                >
                  <span>{{ String((fr.rule as Record<string, unknown> | undefined)?.type || fr.type || 'FAULT') }}</span>
                  <span class="ds-caption">{{ String((fr.target as Record<string, unknown> | undefined)?.scope || 'DEVICE') }}</span>
                </div>
              </div>
            </div>
          </div>
        </a-tab-pane>
      </a-tabs>
    </template>

    <template #footer>
      <div class="flex flex-wrap items-center justify-between gap-2">
        <a-radio-group v-model:value="applyMode" size="small" data-testid="device-config-apply-mode">
          <a-radio value="NOW">立即生效</a-radio>
          <a-radio value="LATER">仅保存，稍后应用</a-radio>
        </a-radio-group>
        <div class="flex gap-2">
          <a-button @click="emit('update:open', false)">取消</a-button>
          <a-button type="primary" :loading="saving" data-testid="device-config-save-btn" @click="handleSave">
            <Save class="w-4 h-4 inline mr-1" />
            保存配置
          </a-button>
        </div>
      </div>
    </template>

    <TemplateManagerDrawer
      v-model:open="tplDrawerOpen"
      :kind="tplDrawerKind"
      :apply-target-label="device?.saved.name || ''"
      @select="handleSelectSubTemplate"
    />

    <ApplyTemplateModal
      v-model:open="applyTplOpen"
      :scene-id="sceneId"
      :device="device"
      :template="applyTplTarget"
      @applied="emit('saved')"
      @refresh="
        () => {
          preserveDraftOnce = true;
          emit('saved');
        }
      "
    />

    <RevisionConflictModal
      v-model:open="conflictOpen"
      :current-revision="conflictRev"
      :diff="conflictDiff"
      @reload="
        () => {
          conflictOpen = false;
          preserveDraftOnce = true;
          emit('saved');
        }
      "
    />
  </a-drawer>
</template>
