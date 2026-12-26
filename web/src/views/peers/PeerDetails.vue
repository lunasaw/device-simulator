<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
import { message } from 'ant-design-vue';
import { useRouter } from 'vue-router';
import type { DS2Binding as Binding, DS2Peer, DS2Registration as Registration } from '@/api/types';
import { readPeerId, readPeerRole, readPeerSource } from '@/components/deviceCreateContract';
import { useInstanceStore } from '@/stores/instance';
import { type Address, type PeerConfig, type Role, roles } from './peerConfig';
import { entryForRegistration } from './peerEntry';
import { execute, explain, operationFailure, readAll, readPeer, redact, unavailable } from './peerOperations';
import PeerCases from './PeerCases.vue';

const props = defineProps<{ sceneId: string; peer: DS2Peer }>();
const emit = defineEmits<{ close: []; refresh: []; edit: [peer: DS2Peer] }>();
const instanceStore = useInstanceStore();
const row = ref(props.peer);
const status = computed(() => row.value.status);
const bindings = computed(() => (status.value.bindings as Binding[]) || []);
const router = useRouter();
const peerId = readPeerId(props.peer);
const role = readPeerRole(props.peer) as Role;
const local = readPeerSource(props.peer) === 'LOCAL';
const upper = local && role === 'GB_UPPER';
const lower = local && role === 'GB_LOWER';
const pathParams = { peerId, sceneId: props.sceneId };
const tab = ref<'registrations' | 'cases'>('registrations');
const registrations = ref<Registration[]>([]);
const pendingRoles = ref<Record<string, 'GB_DEVICE' | 'GB_LOWER' | undefined>>({});
const busy = ref(false);
const error = ref('');
const block = ref('');
const actions = { REGISTER: '注册', UNREGISTER: '注销', PAUSE_HEARTBEAT: '暂停心跳', RESUME_HEARTBEAT: '恢复心跳' };
const originBadges: Record<string, { label: string; color: string }> = {
  LOCAL_DEVICE: { label: '本地设备', color: 'blue' },
  LOCAL_LOWER: { label: '本地下级', color: 'cyan' },
  EXTERNAL_PEER: { label: '外部引用', color: 'geekblue' },
  DYNAMIC_EXTERNAL: { label: '动态注册', color: 'orange' },
};
let live = true;
onBeforeUnmount(() => { live = false; });

function rowKey(r: Registration) {
  return [r.state.bindingId, r.leaseId || r.state.leaseId || '', r.target.id || ''].join('/');
}

function selectedRole(r: Registration): 'GB_DEVICE' | 'GB_LOWER' | undefined {
  if (r.resolvedRole === 'GB_DEVICE' || r.resolvedRole === 'GB_LOWER') return r.resolvedRole;
  if (r.origin === 'LOCAL_DEVICE' && r.target.kind === 'DEVICE') return 'GB_DEVICE';
  if (r.origin === 'LOCAL_LOWER' && r.target.kind === 'PEER') return 'GB_LOWER';
  if (r.origin === 'DYNAMIC_EXTERNAL') return pendingRoles.value[rowKey(r)];
  return undefined;
}

const revisions = computed(() => [
  { label: '已保存', revision: row.value.revision, config: row.value.saved as unknown as PeerConfig },
  { label: '已生效', revision: row.value.activeRevision, config: row.value.active as unknown as PeerConfig },
]);

function address(a: unknown) {
  const value = a as Address;
  return value?.ip && value.port ? value.ip + ':' + value.port : '未观测';
}

function ready(value?: boolean) {
  return value === undefined ? '未确认' : value ? '已就绪' : '未就绪';
}
function copyConnection() {
  const c = revisions.value[1].config;
  const fields = [
    c.gbId && '国标编码 ' + c.gbId, c.realm && '域 ' + c.realm, '通告 ' + address(status.value.advertisedAddress),
    status.value.transport, c.version,
  ];
  if (!navigator.clipboard) return message.warning('当前环境不支持复制');
  navigator.clipboard.writeText(fields.filter(Boolean).join('\n'))
    .then(() => message.success('已复制连接参数')).catch(() => message.warning('复制失败，请手动复制连接参数'));
}

function reason(r: Registration) {
  if (!['DEVICE', 'PEER'].includes(r.target.kind) || !r.target.id || r.target.sceneId !== props.sceneId ||
    (r.upperPeerId && r.upperPeerId !== peerId) || r.state.peerId !== peerId) return '注册归属无法确认';
  if ([r.upperGeneration, r.state.upperGeneration].some(g => g != null && status.value.generation && g !== status.value.generation)) {
    return '上级已重启，请刷新注册列表';
  }
  if (r.state.state !== 'REGISTERED' || !(r.leaseId || r.state.leaseId)
    || [r.expiresAt, r.state.expiresAt].some(time => time && !(Date.parse(time) > Date.now()))) return '注册未生效或已失效';
  if (r.target.kind === 'DEVICE') {
    if (r.origin !== 'LOCAL_DEVICE' || r.resolvedRole !== 'GB_DEVICE') return '角色待确认';
    return '';
  }
  if (r.origin === 'LOCAL_LOWER') {
    if (r.resolvedRole !== 'GB_LOWER') return '角色待确认';
    return '';
  }
  if (r.origin === 'EXTERNAL_PEER' || r.origin === 'DYNAMIC_EXTERNAL') {
    if (!selectedRole(r)) return '角色待确认，请先明确选择国标设备或国标下级平台';
    return '';
  }
  return '来源未确认';
}

function open(r: Registration, channelId?: string) {
  const chosenRole = selectedRole(r);
  if (reason(r) || !chosenRole) return;
  router.push({ path: '/lab', query: entryForRegistration(props.sceneId, peerId, r, chosenRole, channelId) });
}

async function saveExternalRef(r: Registration) {
  const chosenRole = selectedRole(r);
  if (r.origin !== 'DYNAMIC_EXTERNAL' || reason(r) || !chosenRole || busy.value) return;
  const gbId = r.deviceGbId || r.state.gbId;
  const leaseId = r.leaseId || r.state.leaseId;
  const upperGeneration = r.upperGeneration ?? r.state.upperGeneration ?? Number(status.value.generation || 1);
  const runId = r.runId || instanceStore.instance?.runId;
  if (!gbId || !leaseId || !r.target.id || !runId || !upperGeneration) {
    error.value = '缺少保存外部引用所需的租约或运行标识，请刷新注册列表';
    return;
  }
  busy.value = true;
  error.value = '';
  try {
    const body = {
      name: `${chosenRole === 'GB_LOWER' ? '外部下级' : '外部设备'}-${gbId.slice(-6)}`,
      source: 'EXTERNAL',
      role: chosenRole,
      upperPeerId: peerId,
      gbId,
      registrationRef: {
        target: {
          kind: 'PEER',
          id: r.target.id,
          sceneId: props.sceneId,
          protocol: 'GB28181',
          ...(r.state.bindingId ? { bindingId: r.state.bindingId } : {}),
        },
        runId,
        upperGeneration,
        leaseId,
      },
    };
    const op = await execute('createPeer', { pathParams: { sceneId: props.sceneId }, body });
    if (!live) return;
    const failed = operationFailure(op);
    if (failed) {
      error.value = failed;
      message.error(failed);
      return;
    }
    message.success('已保存为外部引用（历史 Case 保留原动态来源）');
    emit('refresh');
    await load();
  } catch (e) {
    error.value = explain(e);
    message.error(error.value);
  } finally {
    if (live) busy.value = false;
  }
}

async function load(refresh = true) {
  error.value = '';
  busy.value = true;
  try {
    if (refresh) row.value = await readPeer(props.sceneId, peerId);
    if (upper) {
      registrations.value = [];
      registrations.value = (await readAll<Registration>('registrations', { pathParams }))
        .filter(r => r.target.sceneId === props.sceneId && (!r.upperPeerId || r.upperPeerId === peerId) && r.state.peerId === peerId);
    }
    if (lower) block.value = await unavailable('lowerRegistration', pathParams);
  } catch (e) {
    error.value = explain(e);
    if (lower) block.value = '未能核对该下级的注册权限';
  } finally { busy.value = false; }
}
onMounted(() => load(false));

async function control(binding: Binding, action: keyof typeof actions) {
  if (!lower || busy.value || block.value || status.value.state !== 'READY') return;
  busy.value = true;
  try {
    const issue = await unavailable('lowerRegistration', pathParams);
    if (issue || !live) { block.value = issue; return; }
    const op = await execute('lowerRegistration', { pathParams: { ...pathParams, bindingId: binding.bindingId }, body: { action } });
    if (!live) return;
    const failed = operationFailure(op);
    if (failed) message.error(failed);
    else message.success(actions[action] + '操作已执行，请核对绑定状态');
    emit('refresh');
    await load();
  } catch (e) { error.value = explain(e); }
  finally { busy.value = false; }
}
</script>

<template>
  <a-drawer open :title="row.saved.name + ' · 测试端详情'" width="min(760px, 100vw)" @close="emit('close')">
    <div class="space-y-4">
      <div class="flex flex-wrap items-center gap-2">
        <a-tag>{{ local ? '本地模拟' : '外部连接' }}</a-tag>
        <span>{{ roles[role] }} · {{ peerId }} · {{ status.state }} · {{ row.applyState }}</span>
        <a-button size="small" :loading="busy" @click="load()">刷新</a-button>
        <a-button size="small" :disabled="busy" @click="emit('edit', row)">编辑</a-button>
      </div>
      <a-alert v-if="error" type="error" :message="error" />
      <div v-if="upper" class="ds-card p-3 space-y-1 text-sm">
        <div>实际监听 {{ address(status.listenAddress) }} · 通告 {{ address(status.advertisedAddress) }} · {{ status.transport || '未确认传输' }}</div>
        <div>已注册 {{ status.registeredCount ?? '未确认' }} · 通道 {{ status.channelCount ?? '未确认' }} · 报警 {{ status.alarmCount ?? '未确认' }}</div>
        <div>最近心跳 {{ status.lastHeartbeatAt || '暂无' }} · 最近交互 {{ status.lastInteractionAt || '暂无' }}</div>
        <a-button size="small" :disabled="!status.advertisedAddress" @click="copyConnection">复制连接参数</a-button>
      </div>
      <div v-if="!local" class="ds-caption">
        仅维护引用。最近可见 {{ status.lastInteractionAt || status.lastSeenAt || '暂无访问记录' }}，外部运行状态以实际观测为准。
      </div>
      <div v-if="role.startsWith('ONVIF')" class="ds-caption">
        已发现 {{ status.discoveredCount ?? '未确认' }} · 服务访问 {{ status.visitedCount ?? '未确认' }} · Profile 和流结果请按实验室会话核对。
      </div>
      <div class="grid grid-cols-1 sm:grid-cols-2 gap-3">
        <div v-for="{ label, revision, config: c } in revisions" :key="label" class="ds-card p-3 text-sm break-words space-y-1">
          <div class="font-semibold">{{ label }} v{{ revision }} · {{ c.name }}</div>
          <div v-if="c.targetRef">目标别名 {{ c.targetRef }}</div>
          <div v-if="c.address">目标 {{ c.address.scheme ? c.address.scheme + ' ' : '' }}{{ address(c.address) }}{{ c.address.path || '' }}</div>
          <div v-if="c.upperPeerId">所属上级 {{ c.upperPeerId }}</div>
          <div v-if="c.network">监听 {{ c.network.bindIp || '继承' }} · 通告 {{ c.network.advertisedIp || '继承' }}</div>
          <template v-if="role.startsWith('GB_')">
            <div>编码 {{ c.gbId || '未指定' }} · 域 {{ c.realm || (upper ? c.gbId?.slice(0, 10) : '') || '默认' }}</div>
            <div>{{ c.version || '默认版本' }} · {{ c.network?.transport || c.transport || 'UDP' }}
              <span v-if="local"> · 端口 {{ c.network?.sipPort || '自动' }} · {{ c.responsePolicy || 'STANDARD' }}</span>
            </div>
            <div v-if="upper">{{ c.registrationPolicy || 'OPEN' }} {{ c.allowlistRef }} · {{ c.authMode || 'DIGEST' }}</div>
            <div>密码 {{ c.passwordConfigured == null ? '未确认' : c.passwordConfigured ? '已设置' : '未设置' }} · 凭据 {{ ready(c.credentialReady) }}</div>
          </template>
          <div v-else>Profile {{ c.profiles?.join(' / ') || '未指定' }}</div>
          <div v-if="c.credentialRef">凭据别名 {{ c.credentialRef }}</div>
          <div v-if="local" class="ds-caption">{{ c.autoStart ? '自动启动' : '手动启动' }}</div>
        </div>
      </div>
      <a-alert v-if="status.credentialReady === false || row.saved.credentialReady === false" type="warning" message="凭据未就绪，请核对部署别名或更新密码。">
        <template #action><a-button size="small" @click="router.push('/settings')">检查设置</a-button></template>
      </a-alert>
      <div v-if="upper">
        <a-radio-group v-model:value="tab" class="mb-3">
          <a-radio-button value="registrations">注册客户端</a-radio-button>
          <a-radio-button value="cases" data-testid="peer-case-tab">入站 Case</a-radio-button>
        </a-radio-group>
        <PeerCases v-if="tab === 'cases'" :scene-id="sceneId" :peer-id="peerId" />
        <div v-else class="space-y-3">
          <div v-if="!registrations.length && !busy && !error" class="ds-caption">没有当前上级的注册记录</div>
          <div v-for="r in registrations" :key="rowKey(r)"
            class="ds-card p-3 space-y-1.5 text-sm break-words">
            <div class="flex flex-wrap items-center gap-1.5 font-semibold">
              <a-tag :color="originBadges[r.origin || '']?.color || 'default'" class="m-0">
                {{ originBadges[r.origin || '']?.label || '来源未确认' }}
              </a-tag>
              <span>{{ r.deviceGbId || r.state.gbId }} · {{ r.state.state }} · {{ r.authenticated ? '已认证' : '未认证' }}</span>
            </div>
            <div class="flex flex-wrap items-center gap-1.5">
              <span>{{ r.origin || '来源未确认' }}</span>
              <span>·</span>
              <span v-if="r.resolvedRole">{{ roles[r.resolvedRole] }}（{{ r.resolvedRole }}）</span>
              <span v-else-if="r.target.kind === 'DEVICE' && r.origin === 'LOCAL_DEVICE'">{{ roles.GB_DEVICE }}（GB_DEVICE）</span>
              <span v-else-if="r.origin === 'LOCAL_LOWER'">{{ roles.GB_LOWER }}（GB_LOWER）</span>
              <a-tag v-else color="warning" class="m-0">角色待确认</a-tag>
              <span>· {{ r.target.id }}</span>
            </div>
            <div v-if="r.origin === 'DYNAMIC_EXTERNAL' && !r.resolvedRole" class="flex flex-wrap items-center gap-2 pt-1">
              <span class="ds-caption">确认角色（不按编码猜测）：</span>
              <a-radio-group
                v-model:value="pendingRoles[rowKey(r)]"
                size="small"
                :data-testid="'registration-role-' + r.state.bindingId"
              >
                <a-radio value="GB_DEVICE">国标设备（GB_DEVICE）</a-radio>
                <a-radio value="GB_LOWER">国标下级平台（GB_LOWER）</a-radio>
              </a-radio-group>
            </div>
            <div>远端 {{ address(r.remoteAddress) }} · {{ r.transport || r.state.transport || '传输未确认' }}</div>
            <div>租约 {{ r.leaseId || r.state.leaseId || '未提供' }} · 到期 {{ r.expiresAt || r.state.expiresAt || '未确认' }}</div>
            <div>心跳 {{ r.state.heartbeat }} · {{ r.lastHeartbeatAt || r.state.lastHeartbeatAt || '暂无' }} · 报警 {{ r.alarmCount ?? '未确认' }}</div>
            <div>
              目录 {{ r.catalogComplete == null ? '未查询' : r.catalogComplete ? '完整' : '不完整' }}
              · 目录通道 {{ r.catalogChannels?.length ?? 0 }} · 通道 {{ r.channelCount }}
            </div>
            <div v-if="reason(r)" class="ds-caption">{{ reason(r) }}</div>
            <div class="flex flex-wrap gap-2">
              <a-button size="small" :data-testid="'registration-lab-' + r.state.bindingId" :disabled="!!reason(r) || busy"
                @click="open(r)">进入实验室查目录</a-button>
              <a-button
                v-if="r.origin === 'DYNAMIC_EXTERNAL'"
                size="small"
                type="primary"
                ghost
                :data-testid="'registration-save-' + r.state.bindingId"
                :disabled="!!reason(r) || busy"
                :loading="busy"
                @click="saveExternalRef(r)"
              >
                保存为外部引用
              </a-button>
              <a-button v-for="c in r.catalogChannels" :key="c.target.id" size="small"
                :disabled="!!reason(r) || !c.target.channelId || c.target.sceneId !== sceneId || (c.target.deviceId || c.target.peerId) !== r.target.id"
                @click="open(r, c.target.channelId)">{{ redact(c.name) || c.target.channelId }} {{ c.sharedCode }}</a-button>
            </div>
          </div>
        </div>
      </div>
      <div v-if="lower" class="space-y-2">
        <div class="font-semibold">上级绑定</div>
        <div v-if="block || !bindings.length" class="ds-caption">{{ block || '暂无上级绑定' }}</div>
        <div v-for="b in bindings" :key="b.bindingId" class="ds-card p-3 space-y-2 text-sm">
          <div>{{ b.peerId }} · {{ b.bindingId }} · 第 {{ b.generation }} 代 · {{ b.state }} · {{ b.heartbeat }}</div>
          <div>最近确认 {{ b.lastAckAt || '暂无' }} · 已共享 {{ b.sharedChannels?.length ?? '未确认' }} 个通道</div>
          <div class="flex flex-wrap gap-2">
            <a-button v-for="(label, action) in actions" :key="action" size="small"
              :data-testid="'binding-' + b.bindingId + '-' + action" :disabled="!!block || busy || status.state !== 'READY'"
              @click="control(b, action)">{{ label }}</a-button>
          </div>
        </div>
      </div>
    </div>
  </a-drawer>
</template>
