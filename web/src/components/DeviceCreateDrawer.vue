<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import { message } from 'ant-design-vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import { DS2ApiError } from '@/api/client';
import type { DS2ListResponse, DS2Peer, DS2Template } from '@/api/types';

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
const submitting = ref(false);
const activeCollapse = ref<string[]>([]);
const fieldErrors = ref<Record<string, string>>({});

const form = reactive({
  templateId: 'tpl-ptz',
  name: '',
  kind: 'PTZ_DOME' as 'IPC' | 'PTZ_DOME' | 'MOBILE' | 'NVR',
  enableGb: true,
  enableOnvif: true,
  peerIds: [] as string[],
  channelCount: 16,
  nvrSourceMode: 'BUILTIN' as 'BUILTIN' | 'MIXED',
  networkMode: 'SHARED_IP' as 'SHARED_IP' | 'DEDICATED_IP' | 'SHARED_LISTENER',
  bindIp: '127.0.0.1',
  sipPort: undefined as number | undefined,
  onvifPort: undefined as number | undefined,
  gbVersion: '2016' as '2011' | '2016' | '2022',
  startNow: true,
});

const gbUpperPeers = computed(() =>
  peers.value.filter((p) => (p.saved?.role as string) === 'GB_UPPER'),
);

const externalSelectedNames = computed(() =>
  gbUpperPeers.value
    .filter((p) => p.saved?.source === 'EXTERNAL' && form.peerIds.includes(p.peerId || ''))
    .map((p) => String(p.saved?.name || p.peerId)),
);

async function loadMeta() {
  if (!props.sceneId) return;
  const [tplRes, peerRes] = await Promise.all([
    ds2Api.templates<DS2ListResponse<DS2Template>>({ query: { kind: 'DEVICE' } }).catch(() => ({ items: [] })),
    ds2Api.peers<DS2ListResponse<DS2Peer>>({ pathParams: { sceneId: props.sceneId } }).catch(() => ({ items: [] })),
  ]);
  templates.value = (tplRes.items || []).filter((t) => !t.kind || t.kind === 'DEVICE');
  peers.value = peerRes.items || [];
  const defaultLocal = gbUpperPeers.value.find((p) => p.saved?.source === 'LOCAL');
  if (defaultLocal?.peerId && form.peerIds.length === 0) {
    form.peerIds = [defaultLocal.peerId];
  }
}

watch(
  () => props.open,
  async (v) => {
    if (v) {
      fieldErrors.value = {};
      await loadMeta();
      applyTemplateSelection(form.templateId);
    }
  },
);

function applyTemplateSelection(templateId: string) {
  form.templateId = templateId;
  const tpl = templates.value.find((t) => t.templateId === templateId);
  if (!tpl) return;
  const kind = (tpl.value?.kind as typeof form.kind) || 'PTZ_DOME';
  form.kind = kind;
  const protos = (tpl.value?.protocols as string[]) || ['GB28181', 'ONVIF'];
  form.enableGb = protos.includes('GB28181');
  form.enableOnvif = protos.includes('ONVIF');
  if (!form.name) {
    form.name = `${tpl.name}-${Math.floor(Math.random() * 90 + 10)}`;
  }
  if (kind === 'NVR') {
    form.channelCount = Number(tpl.value?.channelCount || 16);
  }
}

async function handleSubmit() {
  if (!props.sceneId) return;
  if (!form.enableGb && !form.enableOnvif) {
    message.warning('请至少启用 GB28181 或 ONVIF 之一');
    return;
  }
  submitting.value = true;
  fieldErrors.value = {};
  try {
    const protocols: string[] = [];
    if (form.enableGb) protocols.push('GB28181');
    if (form.enableOnvif) protocols.push('ONVIF');

    const op = await ds2Client.executeAndWait('createDevice', {
      pathParams: { sceneId: props.sceneId },
      body: {
        templateId: form.templateId,
        name: form.name.trim() || undefined,
        kind: form.kind,
        protocols,
        uppers: form.enableGb ? form.peerIds.map((peerId) => ({ peerId })) : [],
        channelCount: form.kind === 'NVR' ? form.channelCount : undefined,
        network: {
          mode: form.networkMode,
          bindIp: form.bindIp || '127.0.0.1',
          sipPort: form.sipPort,
          onvifPort: form.onvifPort,
        },
        profiles: { gb28181: form.gbVersion, onvif: ['S', 'G'] },
        startNow: form.startNow,
      },
    });
    message.success(form.startNow ? '设备已创建并启动' : '设备配置已保存（保持关机）');
    form.name = '';
    form.sipPort = undefined;
    form.onvifPort = undefined;
    emit('update:open', false);
    emit('created', op.deviceId);
  } catch (e) {
    if (e instanceof DS2ApiError) {
      if (e.issues?.length) {
        const nextErrs: Record<string, string> = {};
        for (const iss of e.issues) {
          nextErrs[iss.field || 'general'] = iss.message || e.message;
          if (iss.field?.includes('network') || iss.field?.includes('Port')) {
            if (!activeCollapse.value.includes('network')) activeCollapse.value.push('network');
          }
        }
        fieldErrors.value = nextErrs;
      }
      message.error(e.message);
    } else {
      message.error(e instanceof Error ? e.message : '创建设备失败');
    }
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
    <a-form layout="vertical" class="space-y-2">
      <a-form-item label="设备模板（页面决策 02 · 内置默认值一键创建）">
        <div class="grid grid-cols-2 gap-2">
          <button
            v-for="tpl in templates"
            :key="tpl.templateId"
            type="button"
            class="ds-pressable p-2.5 rounded-lg border text-left cursor-pointer"
            :class="
              form.templateId === tpl.templateId
                ? 'border-[var(--ds-primary)] bg-[var(--ds-primary-soft)]'
                : 'border-[var(--ds-border)] bg-[var(--ds-surface)]'
            "
            @click="applyTemplateSelection(tpl.templateId)"
          >
            <div class="text-sm font-medium">{{ tpl.name }}</div>
            <div class="ds-caption">{{ tpl.value?.kind || 'IPC' }} · {{ tpl.builtIn ? '内置模板' : '自定义' }}</div>
          </button>
        </div>
      </a-form-item>

      <a-form-item label="设备名称">
        <a-input
          v-model:value="form.name"
          placeholder="留空则按模板自动生成"
          data-testid="create-device-name"
        />
      </a-form-item>

      <a-form-item label="启用协议">
        <div class="flex items-center gap-4">
          <a-checkbox v-model:checked="form.enableGb">GB28181</a-checkbox>
          <a-checkbox v-model:checked="form.enableOnvif">ONVIF</a-checkbox>
        </div>
      </a-form-item>

      <a-form-item v-if="form.enableGb" label="国标注册上级（默认本地测试上级）">
        <a-select
          v-model:value="form.peerIds"
          mode="multiple"
          placeholder="选择一个或多个国标上级"
          allow-clear
        >
          <a-select-option v-for="p in gbUpperPeers" :key="p.peerId" :value="p.peerId">
            {{ p.saved?.name || p.peerId }}
            （{{ p.saved?.source === 'EXTERNAL' ? '外部目标' : '本地模拟' }}）
          </a-select-option>
        </a-select>
      </a-form-item>

      <div v-if="form.kind === 'NVR'" class="grid grid-cols-2 gap-3">
        <a-form-item label="NVR 通道数">
          <a-input-number v-model:value="form.channelCount" :min="1" :max="64" class="w-full" />
        </a-form-item>
        <a-form-item label="默认通道来源">
          <a-select v-model:value="form.nvrSourceMode">
            <a-select-option value="BUILTIN">内置虚拟通道</a-select-option>
            <a-select-option value="MIXED">混合（创建后关联模拟 IPC）</a-select-option>
          </a-select>
        </a-form-item>
      </div>

      <a-collapse v-model:active-key="activeCollapse" ghost class="border border-[var(--ds-border)] rounded-lg">
        <a-collapse-panel key="network" header="网络配置（默认共享 IP 自动分配端口）">
          <div class="space-y-3">
            <a-form-item label="网络模式" class="mb-2">
              <a-select v-model:value="form.networkMode">
                <a-select-option value="SHARED_IP">共享 IP · 独立端口（默认）</a-select-option>
                <a-select-option value="DEDICATED_IP">已有独立 IP</a-select-option>
                <a-select-option value="SHARED_LISTENER">共享 IP 与服务端口</a-select-option>
              </a-select>
            </a-form-item>
            <div class="grid grid-cols-2 gap-2">
              <a-form-item label="绑定地址" class="mb-0">
                <a-input v-model:value="form.bindIp" />
              </a-form-item>
              <a-form-item
                label="SIP 端口（可选）"
                class="mb-0"
                :validate-status="fieldErrors['/network/sipPort'] ? 'error' : undefined"
                :help="fieldErrors['/network/sipPort']"
              >
                <a-input-number v-model:value="form.sipPort" :min="1024" :max="65535" class="w-full" placeholder="自动" />
              </a-form-item>
            </div>
          </div>
        </a-collapse-panel>

        <a-collapse-panel key="protocol" header="协议参数与默认素材">
          <div class="space-y-2">
            <a-form-item v-if="form.enableGb" label="GB/T 28181 标准版本" class="mb-2">
              <a-select v-model:value="form.gbVersion">
                <a-select-option value="2016">GB/T 28181-2016（默认）</a-select-option>
                <a-select-option value="2022">GB/T 28181-2022</a-select-option>
                <a-select-option value="2011">GB/T 28181-2011（未独立验证）</a-select-option>
              </a-select>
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
