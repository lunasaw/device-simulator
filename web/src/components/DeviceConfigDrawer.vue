<script setup lang="ts">
import { Check, RotateCcw, Save } from 'lucide-vue-next';
import { reactive, ref, watch } from 'vue';
import { message } from 'ant-design-vue';
import { ds2Client } from '@/api/ds2';
import { DS2ApiError } from '@/api/client';
import type { DS2Device, DS2Peer, DS2Template } from '@/api/types';
import RevisionConflictModal from '@/components/RevisionConflictModal.vue';
import TemplateManagerDrawer from '@/components/TemplateManagerDrawer.vue';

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
const tplDrawerOpen = ref(false);
const tplDrawerKind = ref<'TRACK' | 'FAULT'>('TRACK');

const conflictOpen = ref(false);
const conflictRev = ref<number | undefined>();
const conflictDiff = ref<Array<{ field: string; before?: unknown; after?: unknown }>>([]);

const draft = reactive({
  name: '',
  enableGb: true,
  enableOnvif: true,
  peerIds: [] as string[],
  networkMode: 'SHARED_IP',
  bindIp: '127.0.0.1',
  sipPort: 5060,
  onvifPort: 8060,
  gbVersion: '2016',
  mediaMode: 'ON_DEMAND',
  archiveEnabled: true,
  archiveHours: 24,
  clockOffsetSeconds: 0,
  trackMode: 'ROUTE',
  trackRepeat: 'LOOP',
  trackSpeedMps: 5,
  autoStart: false,
});

function loadFromDevice(dev: DS2Device | null) {
  if (!dev) return;
  const s = dev.saved;
  draft.name = s.name || '';
  draft.enableGb = (s.protocols || []).includes('GB28181');
  draft.enableOnvif = (s.protocols || []).includes('ONVIF');
  draft.peerIds = (s.uppers || []).map((u) => u.peerId);
  draft.networkMode = String(s.network?.mode || 'SHARED_IP');
  draft.bindIp = String(s.network?.bindIp || '127.0.0.1');
  draft.sipPort = Number(s.network?.sipPort || 5060);
  draft.onvifPort = Number(s.network?.onvifPort || 8060);
  draft.gbVersion = String(s.profiles?.gb28181 || '2016');
  draft.mediaMode = String(s.media?.mode || 'ON_DEMAND');
  draft.archiveEnabled = Boolean(s.archive?.enabled ?? true);
  draft.archiveHours = Number(s.archive?.retentionHours || 24);
  draft.clockOffsetSeconds = Number(s.clock?.offsetSeconds || 0);
  draft.trackMode = String(s.track?.mode || 'ROUTE');
  draft.trackRepeat = String(s.track?.repeat || 'LOOP');
  draft.trackSpeedMps = Number(s.track?.speedMps || 5);
  draft.autoStart = Boolean(s.autoStart);
}

watch(
  () => [props.open, props.device?.deviceId, props.device?.revision],
  ([isOpen]) => {
    if (isOpen) loadFromDevice(props.device);
  },
);

async function handleSave() {
  if (!props.device?.deviceId) return;
  saving.value = true;
  try {
    const protocols: string[] = [];
    if (draft.enableGb) protocols.push('GB28181');
    if (draft.enableOnvif) protocols.push('ONVIF');

    await ds2Client.executeAndWait('configureDevice', {
      pathParams: { sceneId: props.sceneId, deviceId: props.device.deviceId },
      revision: props.device.revision,
      body: {
        apply: applyMode.value,
        config: {
          name: draft.name.trim(),
          protocols,
          uppers: draft.enableGb ? draft.peerIds.map((peerId) => ({ peerId })) : [],
          network: {
            mode: draft.networkMode,
            bindIp: draft.bindIp,
            sipPort: draft.sipPort,
            onvifPort: draft.onvifPort,
          },
          profiles: { gb28181: draft.gbVersion, onvif: ['S', 'G'] },
          media: { mode: draft.mediaMode },
          archive: { enabled: draft.archiveEnabled, retentionHours: draft.archiveHours },
          clock: { offsetSeconds: draft.clockOffsetSeconds },
          track:
            props.device.saved.kind === 'MOBILE'
              ? { mode: draft.trackMode, repeat: draft.trackRepeat, speedMps: draft.trackSpeedMps }
              : undefined,
          autoStart: draft.autoStart,
        },
      },
    });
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
      message.error(e instanceof Error ? e.message : '保存设备配置失败');
    }
  } finally {
    saving.value = false;
  }
}

async function handlePendingAction(action: 'APPLY' | 'DISCARD') {
  if (!props.device?.deviceId) return;
  try {
    await ds2Client.executeAndWait('applyDevice', {
      pathParams: { sceneId: props.sceneId, deviceId: props.device.deviceId },
      revision: props.device.revision,
      body: { revision: props.device.revision, action },
    });
    message.success(action === 'APPLY' ? '待生效设备配置已应用' : '已放弃待生效修改');
    emit('saved');
  } catch (e) {
    message.error(e instanceof Error ? e.message : '处理待生效配置失败');
  }
}

function openTemplateDrawer(kind: 'TRACK' | 'FAULT') {
  tplDrawerKind.value = kind;
  tplDrawerOpen.value = true;
}

function handleApplySubTemplate(tpl: DS2Template) {
  if (tplDrawerKind.value === 'TRACK') {
    draft.trackMode = String(tpl.value?.mode || 'ROUTE');
    draft.trackRepeat = String(tpl.value?.repeat || 'LOOP');
    draft.trackSpeedMps = Number(tpl.value?.speedMps || 5);
    message.success(`已带入轨迹模板「${tpl.name}」`);
  } else {
    message.success(`已选中故障模板「${tpl.name}」`);
  }
  tplDrawerOpen.value = false;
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
        :message="`存在待生效配置（saved v${device.revision} ≠ active v${device.activeRevision}）`"
      >
        <template #action>
          <div class="flex gap-1.5">
            <a-button size="small" type="primary" @click="handlePendingAction('APPLY')">
              <Check class="w-3 h-3 inline mr-0.5" />
              应用
            </a-button>
            <a-button size="small" @click="handlePendingAction('DISCARD')">
              <RotateCcw class="w-3 h-3 inline mr-0.5" />
              放弃
            </a-button>
          </div>
        </template>
      </a-alert>

      <a-tabs v-model:active-key="activeTab" size="small">
        <a-tab-pane key="basic" tab="基本与协议">
          <a-form layout="vertical">
            <a-form-item label="设备名称">
              <a-input v-model:value="draft.name" />
            </a-form-item>
            <a-form-item label="启用协议">
              <div class="flex gap-4">
                <a-checkbox v-model:checked="draft.enableGb">GB28181</a-checkbox>
                <a-checkbox v-model:checked="draft.enableOnvif">ONVIF</a-checkbox>
              </div>
            </a-form-item>
            <a-form-item v-if="draft.enableGb" label="GB28181 版本与多上级绑定">
              <a-select v-model:value="draft.gbVersion" class="mb-2">
                <a-select-option value="2016">GB/T 28181-2016</a-select-option>
                <a-select-option value="2022">GB/T 28181-2022</a-select-option>
                <a-select-option value="2011">GB/T 28181-2011</a-select-option>
              </a-select>
              <a-select v-model:value="draft.peerIds" mode="multiple" placeholder="选择国标上级">
                <a-select-option
                  v-for="p in peers.filter((x) => x.saved?.role === 'GB_UPPER')"
                  :key="p.peerId"
                  :value="p.peerId"
                >
                  {{ p.saved?.name || p.peerId }}
                </a-select-option>
              </a-select>
            </a-form-item>
            <a-checkbox v-model:checked="draft.autoStart">服务重启后自动开机</a-checkbox>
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
            <div class="grid grid-cols-3 gap-2">
              <a-form-item label="绑定 IP">
                <a-input v-model:value="draft.bindIp" />
              </a-form-item>
              <a-form-item label="SIP 端口">
                <a-input-number v-model:value="draft.sipPort" :min="1024" :max="65535" class="w-full" />
              </a-form-item>
              <a-form-item label="ONVIF 端口">
                <a-input-number v-model:value="draft.onvifPort" :min="1024" :max="65535" class="w-full" />
              </a-form-item>
            </div>
            <a-form-item label="媒体模式">
              <a-select v-model:value="draft.mediaMode">
                <a-select-option value="ON_DEMAND">按需播放</a-select-option>
                <a-select-option value="CONTINUOUS">连续时间轴</a-select-option>
                <a-select-option value="SIGNAL_ONLY">仅信令</a-select-option>
              </a-select>
            </a-form-item>
            <div class="grid grid-cols-2 gap-2">
              <a-form-item label="模拟录像留存（小时）">
                <a-input-number v-model:value="draft.archiveHours" :min="1" :max="720" class="w-full" />
              </a-form-item>
              <a-form-item label="设备时钟偏移（秒）">
                <a-input-number v-model:value="draft.clockOffsetSeconds" class="w-full" />
              </a-form-item>
            </div>
          </a-form>
        </a-tab-pane>

        <a-tab-pane key="rules" tab="轨迹与故障规则">
          <div class="space-y-4">
            <div class="ds-card p-3 space-y-2">
              <div class="flex items-center justify-between">
                <span class="text-xs font-semibold">移动轨迹配置（页面决策 14 · 就地管理模板）</span>
                <a-button size="small" type="link" @click="openTemplateDrawer('TRACK')">管理轨迹模板</a-button>
              </div>
              <div class="grid grid-cols-3 gap-2">
                <a-select v-model:value="draft.trackMode" size="small">
                  <a-select-option value="FIXED">固定位置</a-select-option>
                  <a-select-option value="MANUAL">手动更新</a-select-option>
                  <a-select-option value="RANDOM">随机移动</a-select-option>
                  <a-select-option value="ROUTE">沿轨迹移动</a-select-option>
                </a-select>
                <a-select v-model:value="draft.trackRepeat" size="small">
                  <a-select-option value="ONCE">单次</a-select-option>
                  <a-select-option value="LOOP">循环</a-select-option>
                  <a-select-option value="PING_PONG">往返</a-select-option>
                </a-select>
                <a-input-number v-model:value="draft.trackSpeedMps" size="small" :min="0.5" :max="60" addon-after="m/s" />
              </div>
            </div>

            <div class="ds-card p-3 space-y-2">
              <div class="flex items-center justify-between">
                <span class="text-xs font-semibold">故障模拟规则（页面决策 14 · 就地管理模板）</span>
                <a-button size="small" type="link" @click="openTemplateDrawer('FAULT')">管理故障模板</a-button>
              </div>
              <div class="ds-caption">
                受控故障仅作用于模拟器对象，不改宿主机网络；临时故障不随实例重启恢复。
              </div>
            </div>
          </div>
        </a-tab-pane>
      </a-tabs>
    </template>

    <template #footer>
      <div class="flex flex-wrap items-center justify-between gap-2">
        <a-radio-group v-model:value="applyMode" size="small">
          <a-radio value="NOW">立即生效</a-radio>
          <a-radio value="LATER">仅保存，稍后应用</a-radio>
        </a-radio-group>
        <div class="flex gap-2">
          <a-button @click="emit('update:open', false)">取消</a-button>
          <a-button type="primary" :loading="saving" @click="handleSave">
            <Save class="w-4 h-4 inline mr-1" />
            保存配置
          </a-button>
        </div>
      </div>
    </template>

    <TemplateManagerDrawer
      v-model:open="tplDrawerOpen"
      :kind="tplDrawerKind"
      @select="handleApplySubTemplate"
    />

    <RevisionConflictModal
      v-model:open="conflictOpen"
      :current-revision="conflictRev"
      :diff="conflictDiff"
      @reload="
        () => {
          conflictOpen = false;
          emit('saved');
        }
      "
    />
  </a-drawer>
</template>
