<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { message } from 'ant-design-vue';
import { useRouter } from 'vue-router';
import { ds2Client } from '@/api/ds2';
import { DS2ApiError } from '@/api/client';
import type { DS2Peer, DS2Plan, DS2Relation, DS2Target } from '@/api/types';
import PlanConfirmModal from '@/components/PlanConfirmModal.vue';
import RevisionConflictModal from '@/components/RevisionConflictModal.vue';
import { readPeerId } from '@/components/deviceCreateContract';
import PeerFields from './PeerFields.vue';
import { draftFor, rebaseDraft, writeConfig, type Credential, type Endpoint } from './peerConfig';
import {
  execute, explain, operationFailure, operations, publicPlan, readAll, readPeer, safeChange, unavailable,
  UnknownWrite, type EditorAction,
} from './peerOperations';

const props = defineProps<{ action: EditorAction; sceneId: string; peer?: DS2Peer; peers: DS2Peer[] }>();
const emit = defineEmits<{ close: []; refresh: [] }>();
const router = useRouter();
const creating = props.action === 'CREATE';
const editing = props.action === 'CONFIGURE';
const deleting = props.action === 'DELETE';
const current = ref(props.peer);
const peerId = props.peer && readPeerId(props.peer);
const pathParams = { sceneId: props.sceneId, ...(peerId && { peerId }) };
const operation = operations[props.action];
const draft = ref(draftFor(current.value));
const apply = ref<'NOW' | 'LATER'>('NOW');
const permission = ref('');
const error = ref('');
const checking = ref(false);
const busy = ref(false);
const locked = ref(false);
const stale = ref(false);
const conflict = ref<{ revision?: number; diff: ReturnType<typeof safeChange>[] }>();
const plan = ref<DS2Plan>();
const planTitle = { CREATE: '新建测试端', CONFIGURE: '确认配置影响', APPLY: '应用待生效配置',
  DISCARD: '放弃待生效配置', DELETE: '删除测试端' }[props.action];
const links = ref<string[]>([]);
let pending: { body: unknown; revision: number } | undefined;
let live = true;
const endpoints = ref<Endpoint[]>([]);
const credentials = ref<Credential[]>([]);
const credentialError = ref('');
const protocol = computed(() => draft.value.role.startsWith('GB_') ? 'GB28181' : 'ONVIF');
const availableAliases = computed(() => credentials.value.filter(c =>
  (c.scope === 'ANY' || c.scope === draft.value.source) && (c.protocol === 'ANY' || c.protocol === protocol.value)));
const aliasProblem = computed(() => {
  const key = draft.value.credentialRef;
  if (!key) return credentialError.value;
  const match = availableAliases.value.find(c => c.credentialRef === key);
  return match?.ready ? '' : '别名不可用或与来源、协议不符，请检查设置';
});
const disabled = computed(() => checking.value || locked.value || !!permission.value ||
  ((creating || editing) && !!draft.value.credentialRef && !!aliasProblem.value));
async function checkAliases() {
  try {
    credentials.value = await readAll<Credential>('credentials');
    credentialError.value = '';
  } catch {
    credentials.value = [];
    credentialError.value = '无法读取部署凭据';
  }
}

let sequence = 0;
async function checkPermission() {
  const ticket = ++sequence;
  checking.value = true;
  const reason = await unavailable(operation, { sceneId: props.sceneId, peerId,
    protocol: protocol.value, source: draft.value.source, role: draft.value.role });
  if (ticket === sequence) {
    permission.value = reason;
    checking.value = false;
  }
}
watch(() => [draft.value.role, draft.value.source], checkPermission);
watch([draft, apply], () => { plan.value = undefined; pending = undefined; }, { deep: true, flush: 'sync' });

onMounted(async () => {
  if (creating || editing) {
    void checkAliases();
    void readAll<Endpoint>('endpoints').then(items => endpoints.value = items).catch(() => {});
  }
  await checkPermission();
  if (!creating && !editing && live) {
    if (permission.value) {
      message.warning(permission.value);
      emit('close');
    } else await submit();
  }
});
onBeforeUnmount(() => {
  live = false;
  draft.value.password = '';
  pending = undefined;
});

function close() {
  if (busy.value) return;
  draft.value.password = '';
  emit('close');
}

async function reload(keep: boolean) {
  if (!current.value || !peerId) return;
  const latest = await readPeer(props.sceneId, peerId);
  if (!live) return;
  if (latest.saved.role !== current.value.saved.role || latest.saved.source !== current.value.saved.source)
    throw new Error('测试端角色或来源已变，请重新选择');
  draft.value = keep ? rebaseDraft(draft.value, current.value, latest) : draftFor(latest);
  current.value = latest;
  emit('refresh');
}

async function refreshConflict() {
  conflict.value = undefined;
  if (!editing) {
    emit('refresh');
    return close();
  }
  busy.value = true;
  try {
    await reload(true);
    stale.value = true;
    error.value = '';
  } catch (e) { error.value = explain(e); }
  finally { busy.value = false; }
}

function handleError(e: unknown) {
  if (!live) return;
  if (e instanceof DS2ApiError && e.isRevisionConflict) {
    conflict.value = { revision: e.currentRevision,
      diff: (e.diff || []).map(c => safeChange(c, draft.value.password)) };
    return;
  }
  if (e instanceof UnknownWrite) locked.value = true;
  error.value = explain(e, draft.value.password);
  message.error(error.value);
  if (!editing && !creating) emit('close');
}

async function commit(body: unknown, revision?: number, planId?: string) {
  const op = await execute(operation, { pathParams, body, revision, planId, confirm: deleting ? 'YES' : undefined });
  if (!live) return;
  const failure = operationFailure(op, draft.value.password);
  if (failure) {
    error.value = failure;
    message.error(failure);
    if (editing) {
      try { await reload(true); } catch { error.value += ' · 状态回读失败，请重新读取'; }
    } else if (!creating) {
      if (peerId && !deleting) {
        try { await readPeer(props.sceneId, peerId); }
        catch { message.warning('详情回读失败，请刷新核对当前版本'); }
      }
      emit('refresh');
      emit('close');
    }
    return;
  }
  const target = op.results?.find(r => (r.target as DS2Target)?.kind === 'PEER')?.target as DS2Target | undefined;
  const id = peerId || op.peerId || target?.id;
  let status = '';
  if (!deleting && id) {
    try {
      const row = await readPeer(props.sceneId, id);
      status = ' · ' + row.applyState + ' · 已保存 v' + row.revision + ' / 生效 v' + row.activeRevision;
    } catch { status = ' · 详情回读不可用，请刷新核对'; }
  }
  if (!live) return;
  draft.value.password = '';
  const label = creating ? '已创建' : editing ? (apply.value === 'LATER' ? '已保存待生效配置' : '配置已执行') : planTitle + '完成';
  message.success(draft.value.name + ' · ' + label + status);
  emit('refresh');
  emit('close');
}

async function submit() {
  if (busy.value || disabled.value || !live) return;
  error.value = '';
  let body: unknown;
  try {
    body = creating ? writeConfig(draft.value) :
      editing ? { config: writeConfig(draft.value, current.value), apply: apply.value } :
        deleting ? { confirm: 'DELETE' } : { revision: current.value?.revision, action: props.action };
  } catch (e) {
    error.value = explain(e);
    message.warning(error.value);
    return;
  }
  busy.value = true;
  try {
    if (creating) return await commit(body);
    const revision = current.value!.revision;
    if (deleting) {
      const relations = await readAll<DS2Relation>('relations', { pathParams, query: { peerId } });
      links.value = relations.map(r => r.relationId);
    }
    if (!live) return;
    const result = await ds2Client.preview(operation, { pathParams, body, revision });
    if (!live) return;
    pending = { body, revision };
    plan.value = publicPlan(result, draft.value.password);
  } catch (e) { handleError(e); }
  finally { busy.value = false; }
}

function cancelPlan() {
  if (busy.value) return;
  pending = undefined;
  plan.value = undefined;
  if (!editing) close();
}

async function confirm({ planId }: { planId: string }) {
  if (busy.value || disabled.value || !plan.value?.executable || !pending || plan.value.planId !== planId) return;
  const { body, revision } = pending;
  pending = undefined;
  plan.value = undefined;
  busy.value = true;
  try { await commit(body, revision, planId); }
  catch (e) { handleError(e); }
  finally { busy.value = false; }
}
</script>

<template>
  <component :is="creating ? 'a-modal' : 'a-drawer'" v-if="creating || editing"
    open :width="creating ? 650 : 'min(620px, 100vw)'" :title="creating ? '新建测试端或保存外部目标' : '编辑测试端'"
    ok-text="创建" cancel-text="取消" :confirm-loading="busy" :ok-button-props="{ disabled }"
    :mask-closable="false" @ok="submit" @cancel="close" @close="close">
    <a-alert v-if="stale" class="mb-3" type="info" :message="'已读取 v' + current?.revision + ' 并保留本地修改，请核对后重新预览'">
      <template #action><a-button size="small" @click="draft = draftFor(current); stale = false">放弃草稿</a-button></template>
    </a-alert>
    <a-alert v-if="permission || error" class="mb-3" type="error" show-icon :message="permission || error" />
    <fieldset class="border-0 p-0 m-0 min-w-0" :disabled="busy || locked">
      <PeerFields :draft="draft" :peer="current" :scene-id="sceneId" :peers="peers" :endpoints="endpoints"
        :credentials="availableAliases" :alias-problem="aliasProblem" @check="checkAliases" @settings="router.push('/settings')" />
    </fieldset>
    <template v-if="editing" #footer>
      <div class="flex flex-wrap justify-between gap-3 items-center">
        <a-radio-group v-model:value="apply" :disabled="busy || locked">
          <a-radio value="NOW">立即应用</a-radio><a-radio value="LATER">稍后应用</a-radio>
        </a-radio-group>
        <a-button type="primary" data-testid="peer-preview" :loading="busy" :disabled="disabled" @click="submit">预览变更</a-button>
      </div>
    </template>
  </component>
  <PlanConfirmModal v-if="plan" :plan="plan" :title="planTitle + ' · ' + draft.name" open
    :confirm-word="deleting ? 'DELETE' : ''" :loading="busy" @update:open="cancelPlan" @confirm="confirm">
    <template #details>
      <div v-if="deleting">已检查 {{ links.length }} 条连接关系。{{ draft.source === 'EXTERNAL' ? '仅删除本地档案，外部服务继续运行。' : '删除后无法恢复此配置。' }}</div>
      <div>涉及 {{ plan.targets?.length || 0 }} 个目标、{{ plan.sessions?.length || 0 }} 个会话</div>
    </template>
  </PlanConfirmModal>
  <RevisionConflictModal v-if="conflict" open :current-revision="conflict.revision" :diff="conflict.diff"
    @update:open="conflict = undefined; !editing && close()" @reload="refreshConflict" />
</template>
