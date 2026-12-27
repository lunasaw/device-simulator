<script setup lang="ts">
import { computed, watch } from 'vue';
import type { DS2Peer } from '@/api/types';
import AdvertisedIpField from '@/components/AdvertisedIpField.vue';
import { readPeerId, readPeerName, readPeerRole, readPeerSource } from '@/components/deviceCreateContract';
import LowerSharing from './LowerSharing.vue';
import { clearExclusiveTargets, draftFor, roles, type PeerDraft, type Credential, type Endpoint, type Role } from './peerConfig';

const props = defineProps<{
  draft: PeerDraft; peer?: DS2Peer; sceneId: string; peers: DS2Peer[];
  credentials: Credential[]; endpoints: Endpoint[]; aliasProblem: string;
}>();
const emit = defineEmits<{ check: []; settings: [] }>();
const d = computed(() => props.draft);
const local = computed(() => d.value.source === 'LOCAL');
const gb = computed(() => d.value.role.startsWith('GB_'));
const upper = computed(() => local.value && d.value.role === 'GB_UPPER');
const passiveSupported = computed(() => !local.value && (d.value.role === 'GB_DEVICE' || d.value.role === 'GB_LOWER'));
const localUppers = computed(() =>
  props.peers.filter(p => readPeerSource(p) === 'LOCAL' && readPeerRole(p) === 'GB_UPPER'),
);
const visibleRoles = computed(() => (Object.keys(roles) as Role[]).filter(r => !local.value || !r.endsWith('_DEVICE')));
const aliasOptions = computed(() => props.credentials.map(c => ({
  value: c.credentialRef, label: c.alias + ' · ' + c.credentialRef + (c.ready ? '' : '（不可用）'), disabled: !c.ready,
})));
watch(() => [d.value.source, d.value.role], () => {
  if (props.peer) return;
  const role = visibleRoles.value.includes(d.value.role) ? d.value.role : 'GB_UPPER';
  Object.assign(d.value, draftFor(undefined, d.value.source, role), { name: d.value.name });
});
watch(() => d.value.targetMode, () => {
  clearExclusiveTargets(d.value);
});
watch(() => d.value.passwordAction, () => { d.value.password = ''; });
</script>

<template>
  <a-form layout="vertical" autocomplete="off">
    <div v-if="peer" class="mb-4 flex flex-wrap items-center gap-2">
      <a-tag>{{ local ? '本地模拟' : '外部连接' }}</a-tag>
      <strong>{{ roles[d.role] }}</strong> · {{ d.role }} · v{{ peer.revision }}
    </div>
    <template v-else>
      <a-form-item label="来源">
        <a-radio-group v-model:value="d.source">
          <a-radio value="LOCAL">本地模拟</a-radio>
          <a-radio value="EXTERNAL">外部连接（仅保存引用）</a-radio>
        </a-radio-group>
      </a-form-item>
      <a-form-item label="协议角色">
        <a-select v-model:value="d.role" data-testid="peer-role">
          <a-select-option v-for="role in visibleRoles" :key="role" :value="role">{{ roles[role] }}（{{ role }}）</a-select-option>
        </a-select>
        <div v-if="local" class="ds-caption mt-1">本地 IPC 和 NVR 请在模拟设备页面创建。</div>
      </a-form-item>
    </template>
    <a-form-item label="名称" required>
      <a-input v-model:value="d.name" data-testid="peer-name" :maxlength="96" placeholder="例如：本地测试上级乙" />
    </a-form-item>
    <template v-if="!local">
      <a-form-item label="外部目标">
        <a-radio-group v-model:value="d.targetMode" data-testid="peer-target-mode">
          <a-radio value="ALIAS">获准别名</a-radio>
          <a-radio v-if="gb || d.role === 'ONVIF_DEVICE'" value="ADDRESS">获准直连地址</a-radio>
          <a-radio v-if="passiveSupported" value="PASSIVE">被动注册引用</a-radio>
        </a-radio-group>
        <div v-if="gb" class="ds-caption mt-1">
          获准别名、获准直连地址、被动注册（仅外部设备/下级）三者互斥；切换模式自动清理互斥字段，仅维护本地档案。
        </div>
      </a-form-item>
      <a-form-item v-if="d.targetMode === 'ALIAS'" label="目标别名（targetRef）" required>
        <a-auto-complete v-model:value="d.targetRef" data-testid="peer-target-ref"
          :options="endpoints.filter(e => e.role === d.role).map(e => ({ value: e.targetRef, label: e.alias || e.targetRef }))" />
      </a-form-item>
      <template v-else-if="d.targetMode === 'ADDRESS' && gb">
        <div class="grid grid-cols-1 sm:grid-cols-2 gap-x-3">
          <a-form-item label="目标 IPv4" required>
            <a-input v-model:value="d.address.ip" data-testid="peer-address-ip" placeholder="例如：127.0.0.1（禁止 0.0.0.0）" />
          </a-form-item>
          <a-form-item label="端口" required>
            <a-input-number v-model:value="d.address.port" data-testid="peer-address-port" :min="1" :max="65535" class="w-full" placeholder="例如：5060" />
          </a-form-item>
        </div>
        <div class="ds-caption -mt-2 mb-3">仅接受获准可达的 IPv4 与端口，禁止 0.0.0.0。</div>
      </template>
      <template v-else-if="d.targetMode === 'ADDRESS' && !gb && d.role === 'ONVIF_DEVICE'">
        <div class="grid grid-cols-1 sm:grid-cols-3 gap-x-3">
          <a-form-item label="传输">
            <a-select v-model:value="d.address.scheme" :options="['HTTP','HTTPS'].map(value => ({value}))" />
          </a-form-item>
          <a-form-item label="设备 IPv4" required><a-input v-model:value="d.address.ip" data-testid="peer-address-ip" /></a-form-item>
          <a-form-item label="端口" required><a-input-number v-model:value="d.address.port" data-testid="peer-address-port" :min="1" :max="65535" class="w-full" /></a-form-item>
        </div>
        <a-form-item label="服务路径"><a-input v-model:value="d.address.path" placeholder="/onvif/device_service" /></a-form-item>
      </template>
      <template v-else-if="d.targetMode === 'PASSIVE' && passiveSupported">
        <a-form-item label="所属本地国标上级（upperPeerId）" required>
          <a-select v-model:value="d.upperPeerId" data-testid="peer-upper-peer-id" placeholder="选择接收该外部注册的本地上级">
            <a-select-option v-for="up in localUppers" :key="readPeerId(up)" :value="readPeerId(up)">
              {{ readPeerName(up) }} · {{ readPeerId(up) }}
            </a-select-option>
          </a-select>
          <div class="ds-caption mt-1">被动注册引用不填目标别名或直连地址，须在下方填写 20 位国标编码。</div>
        </a-form-item>
      </template>
    </template>
    <div v-if="gb" class="grid grid-cols-1 sm:grid-cols-2 gap-x-3">
      <a-form-item label="国标编码（20 位）" :required="!local && d.targetMode === 'PASSIVE'">
        <a-input v-model:value="d.gbId" :placeholder="!local && d.targetMode === 'PASSIVE' ? '被动注册必填 20 位国标编码' : local ? '留空自动分配' : '选填'" data-testid="peer-gb-id" />
      </a-form-item>
      <a-form-item label="域（realm）">
        <a-input v-model:value="d.realm" :maxlength="64" :placeholder="upper ? '默认取国标编码前 10 位' : '选填'" data-testid="peer-realm" />
      </a-form-item>
      <a-form-item label="国标版本">
        <a-select v-model:value="d.version" allow-clear placeholder="沿用部署设置">
          <a-select-option value="2016">2016</a-select-option>
          <a-select-option value="2022">2022</a-select-option>
          <a-select-option value="2011">2011（未验证）</a-select-option>
        </a-select>
      </a-form-item>
      <a-form-item v-if="local" label="应答策略">
        <a-select v-model:value="d.responsePolicy">
          <a-select-option value="STANDARD">标准应答</a-select-option>
          <a-select-option value="REJECT_AUTH">拒绝认证 · 403</a-select-option>
          <a-select-option value="REJECT_BUSY">忙 · 486</a-select-option>
        </a-select>
      </a-form-item>
      <a-form-item label="SIP 传输">
        <a-select :value="(local ? d.network.transport : d.transport) || 'UDP'"
          @change="(v: string) => local ? d.network.transport = v : d.transport = v">
          <a-select-option value="UDP">UDP</a-select-option>
          <a-select-option value="TCP">TCP</a-select-option>
        </a-select>
      </a-form-item>
      <a-form-item v-if="local" label="SIP 监听端口">
        <a-input-number v-model:value="d.network.sipPort" data-testid="peer-sip-port" class="w-full" :min="1" :max="65535" placeholder="自动分配" />
      </a-form-item>
    </div>
    <a-form-item v-else label="ONVIF Profile">
      <a-checkbox-group v-model:value="d.profiles" :options="['S','T','G','M'].map(value => ({ value, label: value === 'M' ? 'M（未验证）' : value }))" />
      <div v-if="local" class="ds-caption mt-1">启动后可在卡片中选择获准的发现目标。</div>
    </a-form-item>
    <div v-if="local" class="grid grid-cols-1 sm:grid-cols-2 gap-x-3">
      <a-form-item label="监听地址">
        <a-input v-model:value="d.network.bindIp" placeholder="沿用系统设置" data-testid="peer-bind-ip" />
        <div class="ds-caption mt-1">默认回环，跨机地址须经部署授权。</div>
      </a-form-item>
      <AdvertisedIpField v-model="d.network.advertisedIp" :bind-ip="d.network.bindIp" />
    </div>
    <template v-if="upper">
      <a-form-item label="注册准入">
        <a-radio-group v-model:value="d.registrationPolicy">
          <a-radio value="OPEN">部署范围内开放</a-radio>
          <a-radio value="ALLOWLIST">按清单准入</a-radio>
        </a-radio-group>
      </a-form-item>
      <a-form-item v-if="d.registrationPolicy === 'ALLOWLIST'" label="准入清单别名" required>
        <a-input v-model:value="d.allowlistRef" data-testid="peer-allowlist" />
      </a-form-item>
      <a-form-item label="鉴权方式">
        <a-radio-group v-model:value="d.authMode">
          <a-radio value="DIGEST">Digest</a-radio>
          <a-radio value="NONE">免鉴权（需部署许可）</a-radio>
        </a-radio-group>
        <div class="ds-caption mt-1">开放注册仍需单独鉴权。免鉴权须清除密码和凭据别名。</div>
      </a-form-item>
    </template>
    <a-form-item label="凭据别名（credentialRef）">
      <a-select v-model:value="d.credentialRef" :options="aliasOptions" allow-clear show-search
        option-filter-prop="label" placeholder="选择已登记的别名" data-testid="peer-credential" />
      <div class="flex flex-wrap items-center gap-2">
        <span v-if="aliasProblem" class="text-red-600">{{ aliasProblem }}</span>
        <a-button size="small" type="link" @click="emit('check')">重新检查</a-button>
        <a-button size="small" type="link" @click="emit('settings')">检查设置</a-button>
      </div>
    </a-form-item>
    <a-form-item v-if="gb" label="密码（只写）">
      <div v-if="peer" class="mb-2">
        <span class="ds-caption">{{ peer.saved.passwordConfigured ? '已设置密码' : '未记录密码' }}</span>
        <a-radio-group v-model:value="d.passwordAction" class="ml-2">
          <a-radio value="KEEP">保留</a-radio><a-radio value="REPLACE">替换</a-radio><a-radio value="CLEAR">清除</a-radio>
        </a-radio-group>
      </div>
      <input v-if="d.passwordAction === 'REPLACE'" v-model="d.password" type="password" autocomplete="new-password"
        aria-label="密码" data-testid="peer-password" class="ant-input w-full rounded-md border border-[var(--ds-border)] bg-transparent p-2"
        :placeholder="peer ? '留空沿用，输入新密码可替换' : '可选，优先于凭据别名'" />
      <div v-if="d.passwordAction === 'CLEAR'" class="text-amber-700">清除后将重新检查别名和鉴权设置。</div>
    </a-form-item>
    <LowerSharing v-if="local && d.role === 'GB_LOWER'" :draft="d" :peers="peers" :scene-id="sceneId" />
    <a-checkbox v-if="local" v-model:checked="d.autoStart">随场景自动启动</a-checkbox>
  </a-form>
</template>
