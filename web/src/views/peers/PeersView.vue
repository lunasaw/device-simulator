<script setup lang="ts">
import { FlaskConical, Network, Play, Plus, Radar, Square, ZoomIn, ZoomOut } from 'lucide-vue-next';
import { computed, onMounted, reactive, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import { message } from 'ant-design-vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import { DS2ApiError } from '@/api/client';
import type { DS2ListResponse, DS2Operation, DS2Peer, DS2Relation } from '@/api/types';
import { useSceneStore } from '@/stores/scene';

const router = useRouter();
const sceneStore = useSceneStore();
const sceneId = computed(() => sceneStore.currentSceneId);

const activeTab = ref<'list' | 'graph'>('list');
const sourceFilter = ref<'ALL' | 'LOCAL' | 'EXTERNAL'>('ALL');
const peers = ref<DS2Peer[]>([]);
const relations = ref<DS2Relation[]>([]);
const ports = ref<Loose[]>([]);
const settingsBindIp = ref('');
const loading = ref(false);
const loadError = ref<string | null>(null);
const busyPeerId = ref<string | null>(null);

// createPeer / relations are scene-scoped (POST /sim/v2/scenes/{sceneId}/peers); without a scene
// no request can be built, so every entry point must say so instead of failing silently.
const SCENE_LOADING_HINT = '场景列表加载中，请稍后再试';
const hasScene = computed(() => !!sceneId.value);
const noSceneHint = computed(() =>
  sceneStore.error
    ? `当前没有可用场景（场景列表加载失败：${sceneStore.error}）。请确认服务已挂载 /sim/v2 并刷新，或到“场景管理”排查`
    : '当前没有场景，测试端必须属于某个场景。请先到“场景管理”创建或选择场景，再新建测试端',
);

const createOpen = ref(false);
const creating = ref(false);
const createForm = reactive({
  name: '',
  source: 'LOCAL' as 'LOCAL' | 'EXTERNAL',
  role: 'GB_UPPER' as 'GB_UPPER' | 'GB_LOWER' | 'GB_DEVICE' | 'ONVIF_CLIENT',
  targetRef: '',
  credentialRef: '',
  port: 15061 as number | null,
  gbId: '',
  ip: '',
  remotePort: 5060 as number | null,
  transport: 'UDP' as 'UDP' | 'TCP',
  realm: '',
  version: '2022' as '' | '2011' | '2016' | '2022',
  password: '',
});

// Relation Graph zoom & pan (read-only view transform; dragging never mutates connections - AC-37)
const graphScale = ref(1);
const graphPan = reactive({ x: 0, y: 0 });
const draggingGraph = ref(false);
let dragStart = { x: 0, y: 0 };
const selectedRelation = ref<DS2Relation | null>(null);

type Loose = Record<string, unknown>;

// OpenAPI DS2PeerState nests identity/state under status and listen port under saved.network.sipPort;
// legacy fallbacks preserve compatibility with existing offline mock fixtures.
function str(v: unknown): string {
  return typeof v === 'string' ? v : v === undefined || v === null ? '' : String(v);
}

function peerIdOf(p: DS2Peer): string {
  return str((p.status as Loose | undefined)?.peerId) || str(p.peerId);
}

function peerSourceOf(p: DS2Peer): string {
  return str((p.saved as Loose | undefined)?.source) || str((p.status as Loose | undefined)?.source);
}

function peerRoleOf(p: DS2Peer): string {
  return str((p.saved as Loose | undefined)?.role) || str((p.status as Loose | undefined)?.role);
}

function peerNameOf(p: DS2Peer): string {
  return str((p.saved as Loose | undefined)?.name) || str((p.status as Loose | undefined)?.name) || peerIdOf(p);
}

function peerStateOf(p: DS2Peer): string {
  return str((p.status as Loose | undefined)?.state);
}

function isPeerRunning(p: DS2Peer): boolean {
  const st = peerStateOf(p);
  return st === 'READY' || st === 'RUNNING';
}

function peerTagColor(p: DS2Peer): string {
  if (peerSourceOf(p) === 'EXTERNAL') return 'geekblue';
  const st = peerStateOf(p);
  if (st === 'READY' || st === 'RUNNING') return 'green';
  if (st === 'FAILED' || st === 'OBSERVED_REJECTED') return 'red';
  return 'default';
}

function peerSipId(p: DS2Peer): string {
  const saved = (p.saved || {}) as Loose;
  return str(saved.gbId) || str(saved.sipId);
}

function peerExternalAddressText(p: DS2Peer): string {
  if (peerSourceOf(p) !== 'EXTERNAL') return '';
  const saved = (p.saved || {}) as Loose;
  const addr = (saved.address || {}) as Loose;
  const ip = str(addr.ip);
  const port = addr.port;
  if (!ip || port === undefined || port === null || port === '') return '';
  const transport = str(addr.transport);
  return `${ip}:${String(port)}${transport ? ` (${transport})` : ''}`;
}

function peerBoundPortEntry(p: DS2Peer): Loose | undefined {
  const pid = peerIdOf(p);
  const sid = str((p.status as Loose | undefined)?.sceneId) || sceneId.value;
  if (!pid || !sid) return undefined;
  return ports.value.find((entry) => {
    const purpose = str(entry.purpose);
    if (purpose && purpose !== 'SIP_PEER') return false;
    const owners = Array.isArray(entry.owners) ? (entry.owners as Loose[]) : [];
    return owners.some((o) => str(o.kind) === 'PEER' && str(o.id) === pid && str(o.sceneId) === sid);
  });
}

function peerListenText(p: DS2Peer): string {
  if (peerSourceOf(p) === 'EXTERNAL') return '';
  const running = isPeerRunning(p);
  if (running) {
    const bound = peerBoundPortEntry(p);
    const boundIp = str(bound?.ip);
    const boundPort = bound?.port;
    if (boundIp && boundPort !== undefined && boundPort !== null && boundPort !== '') {
      return `${boundIp}:${String(boundPort)}`;
    }
  }
  const cfg = ((running ? p.active || p.saved : p.saved || p.active) || {}) as Loose;
  const network = (cfg.network || {}) as Loose;
  const port = network.sipPort ?? cfg.port;
  if (port === undefined || port === null || port === '') return '';
  const bindIp = str(network.bindIp) || str(cfg.bindIp) || settingsBindIp.value || '127.0.0.1';
  return `${bindIp}:${String(port)}`;
}

function peerLastResultText(p: DS2Peer): string {
  const lr = (p.status as Loose | undefined)?.lastResult;
  if (!lr) return '';
  if (typeof lr === 'string') return lr;
  if (typeof lr === 'object') {
    const obj = lr as Loose;
    const issue = (obj.issue || {}) as Loose;
    return [str(obj.state), str(obj.effect), str(issue.message) || str(obj.after)].filter(Boolean).join(' · ');
  }
  return str(lr);
}

const filteredPeers = computed(() =>
  peers.value.filter((p) => {
    if (sourceFilter.value === 'ALL') return true;
    return peerSourceOf(p) === sourceFilter.value;
  }),
);

function describeError(e: unknown): string {
  if (e instanceof DS2ApiError) {
    const field = e.issues?.find((i) => i.field)?.field;
    return `${e.message}（${e.code}${field ? ` · ${field}` : ''}）`;
  }
  return e instanceof Error ? e.message : String(e);
}

async function loadAll() {
  const sid = sceneId.value;
  if (!sid) {
    peers.value = [];
    relations.value = [];
    ports.value = [];
    settingsBindIp.value = '';
    loadError.value = null;
    return;
  }
  loading.value = true;
  loadError.value = null;
  try {
    const [pRes, rRes, portRes, stRes] = await Promise.allSettled([
      ds2Api.peers<DS2ListResponse<DS2Peer>>({ pathParams: { sceneId: sid } }),
      ds2Api.relations<DS2ListResponse<DS2Relation>>({ pathParams: { sceneId: sid } }),
      ds2Api.ports<DS2ListResponse<Loose>>({ query: { sceneId: sid } }),
      ds2Api.settings<Loose>(),
    ]);
    if (sid !== sceneId.value) return; // scene switched while loading; a newer load owns the view
    peers.value = pRes.status === 'fulfilled' ? pRes.value?.items || [] : [];
    relations.value = rRes.status === 'fulfilled' ? rRes.value?.items || [] : [];
    ports.value = portRes.status === 'fulfilled' ? portRes.value?.items || [] : [];
    const activeNet = stRes.status === 'fulfilled' ? ((stRes.value?.active as Loose | undefined)?.network as Loose | undefined) : undefined;
    settingsBindIp.value = str(activeNet?.bindIp);
    const failed = [
      pRes.status === 'rejected' ? `测试端列表：${describeError(pRes.reason)}` : '',
      rRes.status === 'rejected' ? `连接关系：${describeError(rRes.reason)}` : '',
    ].filter(Boolean);
    loadError.value = failed.length ? `加载失败 — ${failed.join('；')}` : null;
  } finally {
    loading.value = false;
  }
}

onMounted(loadAll);
watch(sceneId, () => {
  selectedRelation.value = null;
  loadAll();
});

function openCreate() {
  if (!hasScene.value) {
    message.warning(sceneStore.loading ? SCENE_LOADING_HINT : noSceneHint.value);
    return;
  }
  createOpen.value = true;
}

const TERMINAL_FAILURES = new Set(['FAILED', 'PARTIAL', 'CANCELLED', 'UNCONFIRMED']);

function buildCreatePeerBody(name: string): Record<string, unknown> | null {
  const body: Record<string, unknown> = {
    name,
    source: createForm.source,
    role: createForm.role,
  };
  const cred = createForm.credentialRef.trim();
  if (cred) body.credentialRef = cred;
  if (createForm.source === 'LOCAL') {
    // OpenAPI createPeer forbids top-level `port` (additionalProperties=false);
    // local GB_UPPER reads network.sipPort, while GB_LOWER/ONVIF_CLIENT allocate ports automatically.
    if (createForm.role === 'GB_UPPER' && createForm.port !== null && createForm.port !== undefined) {
      const port = Number(createForm.port);
      if (!Number.isInteger(port) || port < 1 || port > 65535) {
        message.warning('本地监听端口必须为 1–65535 的整数');
        return null;
      }
      body.network = { mode: 'SHARED_IP', sipPort: port };
    }
  } else if (createForm.role === 'GB_UPPER' || createForm.role === 'GB_LOWER' || createForm.role === 'GB_DEVICE') {
    const gbId = createForm.gbId.trim();
    if (!/^[0-9]{20}$/.test(gbId)) {
      message.warning('请输入 20 位数字国标编码（gbId）');
      return null;
    }
    const ip = createForm.ip.trim();
    const ipv4 = /^((25[0-5]|2[0-4][0-9]|[01]?[0-9]?[0-9])\.){3}(25[0-5]|2[0-4][0-9]|[01]?[0-9]?[0-9])$/;
    if (!ipv4.test(ip)) {
      message.warning('请输入合法 IPv4 地址（支持 0.0.0.0）');
      return null;
    }
    const port = Number(createForm.remotePort);
    if (!Number.isInteger(port) || port < 1 || port > 65535) {
      message.warning('对端 SIP 端口必须为 1–65535 的整数');
      return null;
    }
    body.gbId = gbId;
    body.address = { ip, port, transport: createForm.transport || 'UDP' };
    const realm = createForm.realm.trim();
    if (realm) body.realm = realm;
    if (createForm.version) body.version = createForm.version;
    if (createForm.password !== '') body.password = createForm.password;
  } else {
    const targetRef = createForm.targetRef.trim();
    if (!targetRef) {
      message.warning('请输入已批准的目标别名（targetRef）');
      return null;
    }
    body.targetRef = targetRef;
  }
  return body;
}

function handleOperationOutcome(op: DS2Operation | undefined, actionLabel: string, successText: string): boolean {
  const state = op?.state;
  if (state === 'SUCCEEDED') {
    message.success(successText);
    return true;
  }
  if (state && TERMINAL_FAILURES.has(state)) {
    message.error(`${actionLabel}失败：${op?.issue?.message || state}${op?.issue?.code ? `（${op.issue.code}）` : ''}`);
    return false;
  }
  message.warning(
    `${actionLabel}请求已受理，仍在处理中（操作 ${op?.operationId || '未知'}，状态 ${state || '未知'}），请稍后刷新列表核对`,
  );
  return true;
}

async function handleCreatePeer() {
  if (creating.value) return;
  const sid = sceneId.value;
  if (!sid) {
    message.warning(sceneStore.loading ? SCENE_LOADING_HINT : noSceneHint.value);
    return;
  }
  const name = createForm.name.trim();
  if (!name) {
    message.warning('请输入测试端名称');
    return;
  }
  const body = buildCreatePeerBody(name);
  if (!body) return;
  creating.value = true;
  try {
    const op = await ds2Client.executeAndWait('createPeer', {
      pathParams: { sceneId: sid },
      body,
    });
    const state = (op as DS2Operation | undefined)?.state;
    const okToClose = handleOperationOutcome(
      op,
      '创建测试端',
      `测试端“${name}”已创建${op?.peerId ? `（${op.peerId}）` : ''}`,
    );
    if (!okToClose) return;
    createOpen.value = false;
    createForm.name = '';
    if (state === 'SUCCEEDED') {
      createForm.targetRef = '';
      createForm.gbId = '';
      createForm.ip = '';
      createForm.realm = '';
      createForm.password = '';
    }
    await loadAll();
  } catch (e) {
    message.error(`创建测试端失败：${describeError(e)}`);
  } finally {
    creating.value = false;
  }
}

async function toggleLocalPeer(peer: DS2Peer) {
  const sid = sceneId.value;
  const pid = peerIdOf(peer);
  if (!sid || !pid || peerSourceOf(peer) === 'EXTERNAL' || busyPeerId.value) return;
  const action = isPeerRunning(peer) ? 'STOP' : 'START';
  const label = action === 'START' ? '启动测试端' : '停止测试端';
  busyPeerId.value = pid;
  try {
    const op = await ds2Client.executeAndWait('peerPower', {
      pathParams: { sceneId: sid, peerId: pid },
      body: { action },
    });
    if (handleOperationOutcome(op, label, `本地测试端已${action === 'START' ? '启动' : '停止'}`)) {
      await loadAll();
    }
  } catch (e) {
    message.error(`${label}失败：${describeError(e)}`);
  } finally {
    busyPeerId.value = null;
  }
}

async function triggerOnvifDiscovery(peer: DS2Peer) {
  const sid = sceneId.value;
  const pid = peerIdOf(peer);
  if (!sid || !pid || busyPeerId.value) return;
  if (!isPeerRunning(peer)) {
    message.warning('请先启动本地 ONVIF 客户端，再发起发现');
    return;
  }
  busyPeerId.value = pid;
  try {
    // OpenAPI discover strictly requires { targetRef, timeoutMs } approved by deployment policy.
    const epRes = await ds2Api.endpoints<DS2ListResponse<Loose>>();
    const endpoints = epRes?.items || [];
    const target = endpoints.find((e) => str(e.role) === 'ONVIF_DEVICE' && str(e.targetRef)) ||
      endpoints.find((e) => str(e.targetRef));
    const targetRef = target ? str(target.targetRef) : '';
    if (!targetRef) {
      message.warning('当前部署未配置获准的发现目标（targetRef），请在部署配置中声明后重试');
      return;
    }
    const op = await ds2Client.executeAndWait('discover', {
      pathParams: { sceneId: sid, peerId: pid },
      body: { targetRef, timeoutMs: 2000 },
    });
    if (
      handleOperationOutcome(
        op,
        'ONVIF 发现',
        `已向 ${targetRef} 发起 ONVIF 发现（发现结果仅展示，不会自动扩大外联白名单）`,
      )
    ) {
      await loadAll();
    }
  } catch (e) {
    message.error(`ONVIF 发现失败：${describeError(e)}`);
  } finally {
    busyPeerId.value = null;
  }
}

function enterLabFromRelation(rel: DS2Relation) {
  router.push({
    path: '/lab',
    query: {
      relationId: rel.relationId,
      protocol: rel.pair.protocol,
      deviceId: rel.pair.initiator?.kind === 'DEVICE' ? rel.pair.initiator.id : rel.pair.responder?.id,
      peerId: rel.pair.initiator?.kind === 'PEER' ? rel.pair.initiator.id : rel.pair.responder?.id,
      channelId: rel.pair.channelId,
    },
  });
}

const peerNameById = computed(() => {
  const m = new Map<string, string>();
  for (const p of peers.value) {
    const id = peerIdOf(p);
    const name = peerNameOf(p);
    if (id && name) m.set(id, name);
  }
  return m;
});

function nodeLabel(t: { id?: string; kind: string; name?: string }): string {
  const id = t.id || '';
  return t.name || (t.kind === 'PEER' && id ? peerNameById.value.get(id) : undefined) || id;
}

// Relations are derived server-side from device bindings, so a scene with peers but no bound devices
// legitimately has an empty graph; tell the user why instead of showing a blank canvas.
const graphEmptyHint = computed(() => {
  if (!hasScene.value) return noSceneHint.value;
  if (loading.value) return '';
  if (relations.value.length > 0) return '';
  if (peers.value.length === 0) return '当前场景暂无测试端与连接关系。新建测试端并在设备配置中绑定后，这里会显示连线';
  return `当前场景有 ${peers.value.length} 个测试端，但还没有设备与其建立关系。在设备配置中绑定测试上级后，这里会显示连线`;
});

// Compute simple deterministic left-to-right auto-layout for SVG graph
const graphLayout = computed(() => {
  const leftNodes = new Map<string, { id: string; label: string; kind: string; y: number }>();
  const rightNodes = new Map<string, { id: string; label: string; kind: string; y: number }>();
  for (const r of relations.value) {
    const a = r.pair.initiator;
    const b = r.pair.responder;
    if (a?.id && !leftNodes.has(a.id)) {
      leftNodes.set(a.id, { id: a.id, label: nodeLabel(a), kind: a.kind, y: 60 + leftNodes.size * 76 });
    }
    if (b?.id && !rightNodes.has(b.id)) {
      rightNodes.set(b.id, { id: b.id, label: nodeLabel(b), kind: b.kind, y: 60 + rightNodes.size * 76 });
    }
  }
  return {
    left: [...leftNodes.values()],
    right: [...rightNodes.values()],
    edges: relations.value.map((r) => ({
      rel: r,
      y1: leftNodes.get(r.pair.initiator?.id || '')?.y ?? 60,
      y2: rightNodes.get(r.pair.responder?.id || '')?.y ?? 60,
    })),
    height: Math.max(260, Math.max(leftNodes.size, rightNodes.size) * 80 + 80),
  };
});

function onGraphPointerDown(e: PointerEvent) {
  draggingGraph.value = true;
  dragStart = { x: e.clientX - graphPan.x, y: e.clientY - graphPan.y };
}
function onGraphPointerMove(e: PointerEvent) {
  if (!draggingGraph.value) return;
  graphPan.x = e.clientX - dragStart.x;
  graphPan.y = e.clientY - dragStart.y;
}
function onGraphPointerUp() {
  draggingGraph.value = false;
}
</script>

<template>
  <div class="space-y-4">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="ds-page-title">测试端</h1>
        <p class="ds-caption m-0 mt-0.5">
          统一维护本地测试上级、模拟下级、ONVIF 客户端与外部协议目标（外部目标禁用本地启停与故障控制）
        </p>
      </div>
      <div class="flex items-center gap-2">
        <a-segmented
          v-model:value="activeTab"
          :options="[
            { label: '统一列表', value: 'list' },
            { label: '连接关系图', value: 'graph' },
          ]"
        />
        <a-button type="primary" data-testid="create-peer-btn" @click="openCreate">
          <Plus class="w-4 h-4 inline mr-1" />
          新建测试端
        </a-button>
      </div>
    </div>

    <a-alert
      v-if="!hasScene && !sceneStore.loading"
      type="warning"
      show-icon
      data-testid="peer-no-scene"
      :message="noSceneHint"
    >
      <template #action>
        <a-button size="small" type="primary" @click="router.push('/scenes')">前往场景管理</a-button>
      </template>
    </a-alert>
    <a-alert v-if="loadError" type="error" show-icon data-testid="peer-load-error" :message="loadError" />

    <!-- Unified List View -->
    <template v-if="activeTab === 'list'">
      <div class="flex items-center gap-2">
        <a-segmented
          v-model:value="sourceFilter"
          data-testid="peer-source-filter"
          :options="[
            { label: '全部', value: 'ALL' },
            { label: '本地模拟', value: 'LOCAL' },
            { label: '外部目标', value: 'EXTERNAL' },
          ]"
        />
      </div>

      <div class="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-3 gap-4">
        <div
          v-for="p in filteredPeers"
          :key="peerIdOf(p)"
          class="ds-card p-4 flex flex-col justify-between gap-3"
          :data-peer-source="peerSourceOf(p)"
        >
          <div class="space-y-2">
            <div class="flex items-start justify-between gap-2">
              <div class="min-w-0">
                <div class="font-semibold truncate">{{ peerNameOf(p) }}</div>
                <div class="ds-caption">
                  {{ peerSourceOf(p) === 'EXTERNAL' ? '外部目标' : '本地模拟' }} · {{ peerRoleOf(p) }}
                </div>
              </div>
              <a-tag :color="peerTagColor(p)" class="m-0">
                {{ peerStateOf(p) || '就绪' }}
              </a-tag>
            </div>
            <div class="text-xs text-[var(--ds-text-secondary)] ds-mono bg-[var(--ds-canvas)] p-2 rounded-lg">
              <div v-if="peerSipId(p)">SIP ID: {{ peerSipId(p) }}</div>
              <div v-if="peerListenText(p)">监听: {{ peerListenText(p) }}</div>
              <div v-if="peerExternalAddressText(p)">目标地址: {{ peerExternalAddressText(p) }}</div>
              <div v-if="p.saved?.realm">域: {{ p.saved.realm }}</div>
              <div v-if="p.saved?.version">协议版本: {{ p.saved.version }}</div>
              <div v-if="p.saved?.targetRef">获准目标别名: {{ p.saved.targetRef }}</div>
              <div v-if="peerLastResultText(p)">最近观测: {{ peerLastResultText(p) }}</div>
            </div>
          </div>

          <div class="flex flex-wrap items-center justify-between gap-2 pt-2 border-t border-[var(--ds-border)]">
            <div class="flex items-center gap-1.5">
              <!-- External peers MUST NOT have local start/stop controls (AC-35) -->
              <a-button
                v-if="peerSourceOf(p) === 'LOCAL'"
                size="small"
                :loading="busyPeerId === peerIdOf(p)"
                @click="toggleLocalPeer(p)"
              >
                <Square v-if="isPeerRunning(p)" class="w-3 h-3 inline mr-1" />
                <Play v-else class="w-3 h-3 inline mr-1" />
                {{ isPeerRunning(p) ? '停止' : '启动' }}
              </a-button>
              <a-button
                v-if="peerSourceOf(p) === 'LOCAL' && peerRoleOf(p) === 'ONVIF_CLIENT'"
                size="small"
                :loading="busyPeerId === peerIdOf(p)"
                @click="triggerOnvifDiscovery(p)"
              >
                <Radar class="w-3.5 h-3.5 inline mr-1" />
                发现设备
              </a-button>
              <span v-if="peerSourceOf(p) === 'EXTERNAL'" class="ds-caption">仅可查看观测结果</span>
            </div>
            <a-button
              size="small"
              type="primary"
              ghost
              @click="router.push({ path: '/lab', query: { peerId: peerIdOf(p) } })"
            >
              <FlaskConical class="w-3.5 h-3.5 inline mr-1" />
              协议调试
            </a-button>
          </div>
        </div>
      </div>
      <div
        v-if="hasScene && !loading && !loadError && filteredPeers.length === 0"
        class="ds-card p-6 text-center ds-caption"
        data-testid="peer-list-empty"
      >
        {{ peers.length === 0 ? '当前场景暂无测试端，点击右上角“新建测试端”创建' : '当前筛选条件下没有测试端' }}
      </div>
    </template>

    <!-- Relation Graph View (Auto-layout, zoom & pan, read-only topology - AC-36/37) -->
    <div v-else class="ds-card p-4 space-y-3" data-testid="peer-relation-graph">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div class="flex items-center gap-2 text-xs text-[var(--ds-text-secondary)]">
          <Network class="w-4 h-4 text-[var(--ds-primary)]" />
          <span>连接关系图（平移与缩放仅改变视野，拖动不会修改注册目标或通道授权）</span>
        </div>
        <div class="flex items-center gap-1.5">
          <a-button size="small" @click="graphScale = Math.max(0.6, +(graphScale - 0.15).toFixed(2))">
            <ZoomOut class="w-3.5 h-3.5" />
          </a-button>
          <span class="text-xs ds-mono w-12 text-center">{{ Math.round(graphScale * 100) }}%</span>
          <a-button size="small" @click="graphScale = Math.min(1.6, +(graphScale + 0.15).toFixed(2))">
            <ZoomIn class="w-3.5 h-3.5" />
          </a-button>
        </div>
      </div>

      <div
        v-if="graphEmptyHint"
        class="rounded-xl border border-dashed border-[var(--ds-border)] bg-[var(--ds-canvas)] min-h-[280px] flex items-center justify-center p-6 text-center ds-caption"
        data-testid="peer-graph-empty"
      >
        {{ graphEmptyHint }}
      </div>
      <div
        v-else
        class="rounded-xl border border-[var(--ds-border)] bg-[var(--ds-canvas)] overflow-hidden select-none cursor-grab"
        @pointerdown="onGraphPointerDown"
        @pointermove="onGraphPointerMove"
        @pointerup="onGraphPointerUp"
        @pointerleave="onGraphPointerUp"
      >
        <svg :viewBox="`0 0 820 ${graphLayout.height}`" class="w-full min-h-[280px]">
          <g :transform="`translate(${graphPan.x}, ${graphPan.y}) scale(${graphScale})`">
            <g v-for="e in graphLayout.edges" :key="e.rel.relationId" class="cursor-pointer" @click="selectedRelation = e.rel">
              <line
                x1="230"
                :y1="e.y1"
                x2="590"
                :y2="e.y2"
                :stroke="e.rel.state === 'FAILED' || e.rel.state === 'REJECTED' || e.rel.issue ? '#dc2626' : '#1677ff'"
                stroke-width="2"
              />
              <rect
                x="325"
                :y="(e.y1 + e.y2) / 2 - 13"
                width="170"
                height="24"
                rx="12"
                fill="var(--ds-surface)"
                stroke="var(--ds-border-strong)"
              />
              <text
                x="410"
                :y="(e.y1 + e.y2) / 2 + 3"
                text-anchor="middle"
                font-size="11"
                :fill="e.rel.state === 'FAILED' || e.rel.state === 'REJECTED' ? '#dc2626' : 'var(--ds-text)'"
              >
                {{ e.rel.pair.protocol }} → {{ e.rel.state }}
              </text>
            </g>

            <g v-for="n in graphLayout.left" :key="`L-${n.id}`">
              <rect x="30" :y="n.y - 20" width="200" height="40" rx="10" fill="var(--ds-surface)" stroke="var(--ds-primary)" />
              <text x="130" :y="n.y + 4" text-anchor="middle" font-size="12" fill="var(--ds-text)">{{ n.label }}</text>
            </g>

            <g v-for="n in graphLayout.right" :key="`R-${n.id}`">
              <rect x="590" :y="n.y - 20" width="200" height="40" rx="10" fill="var(--ds-surface)" stroke="var(--ds-border-strong)" />
              <text x="690" :y="n.y + 4" text-anchor="middle" font-size="12" fill="var(--ds-text)">{{ n.label }}</text>
            </g>
          </g>
        </svg>
      </div>

      <div
        v-if="selectedRelation"
        class="p-3 rounded-lg bg-[var(--ds-canvas)] flex flex-wrap items-center justify-between gap-2 text-xs"
      >
        <div>
          <span class="font-semibold">{{ selectedRelation.pair.initiator ? nodeLabel(selectedRelation.pair.initiator) : '' }}</span>
          →
          <span class="font-semibold">{{ selectedRelation.pair.responder ? nodeLabel(selectedRelation.pair.responder) : '' }}</span>
          （{{ selectedRelation.pair.protocol }} · {{ selectedRelation.state }}）
          <span v-if="selectedRelation.issue?.message" class="text-red-600 ml-2">
            {{ selectedRelation.issue.message }}
          </span>
        </div>
        <a-button size="small" type="primary" @click="enterLabFromRelation(selectedRelation)">
          沿此关系进入实验室
        </a-button>
      </div>
    </div>

    <a-modal
      v-model:open="createOpen"
      title="新建测试端或保存外部目标"
      ok-text="创建"
      cancel-text="取消"
      :confirm-loading="creating"
      @ok="handleCreatePeer"
    >
      <a-form layout="vertical">
        <a-form-item label="来源">
          <a-radio-group v-model:value="createForm.source">
            <a-radio value="LOCAL">本地模拟测试端</a-radio>
            <a-radio value="EXTERNAL">外部协议目标（仅保存本地引用）</a-radio>
          </a-radio-group>
        </a-form-item>
        <a-form-item label="协议角色">
          <a-select v-model:value="createForm.role">
            <a-select-option value="GB_UPPER">国标测试上级（GB_UPPER）</a-select-option>
            <a-select-option value="GB_LOWER">国标模拟下级平台（GB_LOWER）</a-select-option>
            <a-select-option v-if="createForm.source === 'EXTERNAL'" value="GB_DEVICE">国标外部设备（GB_DEVICE）</a-select-option>
            <a-select-option value="ONVIF_CLIENT">ONVIF 客户端（ONVIF_CLIENT）</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="名称" required>
          <a-input v-model:value="createForm.name" placeholder="例如：本地测试上级乙" />
        </a-form-item>
        <a-form-item v-if="createForm.source === 'LOCAL' && createForm.role === 'GB_UPPER'" label="本地监听端口">
          <a-input-number v-model:value="createForm.port" :min="1024" :max="65535" class="w-full" />
          <div class="ds-caption mt-1">留空时由本地回环服务自动分配空闲端口（对应 network.sipPort）。</div>
        </a-form-item>
        <div v-else-if="createForm.source === 'LOCAL'" class="ds-caption mb-4">
          本地模拟下级与 ONVIF 客户端启动时由后端自动分配本地端口。
        </div>
        <template v-else-if="createForm.role === 'GB_UPPER' || createForm.role === 'GB_LOWER' || createForm.role === 'GB_DEVICE'">
          <a-form-item label="国标编码（gbId，20位数字）" required>
            <a-input v-model:value="createForm.gbId" placeholder="例如：34020000002000000001" />
          </a-form-item>
          <div class="grid grid-cols-3 gap-3">
            <a-form-item label="IP 地址" required class="col-span-2">
              <a-input v-model:value="createForm.ip" placeholder="任意合法 IPv4（含 0.0.0.0）" />
            </a-form-item>
            <a-form-item label="端口" required>
              <a-input-number v-model:value="createForm.remotePort" :min="1" :max="65535" class="w-full" />
            </a-form-item>
          </div>
          <div class="grid grid-cols-3 gap-3">
            <a-form-item label="传输协议">
              <a-select v-model:value="createForm.transport">
                <a-select-option value="UDP">UDP</a-select-option>
                <a-select-option value="TCP">TCP</a-select-option>
              </a-select>
            </a-form-item>
            <a-form-item label="协议版本">
              <a-select v-model:value="createForm.version" allow-clear placeholder="可选">
                <a-select-option value="2022">GB28181-2022</a-select-option>
                <a-select-option value="2016">GB28181-2016</a-select-option>
                <a-select-option value="2011">GB28181-2011</a-select-option>
              </a-select>
            </a-form-item>
            <a-form-item label="域（realm）">
              <a-input v-model:value="createForm.realm" placeholder="可选" />
            </a-form-item>
          </div>
          <a-form-item label="认证密码（明文保存）">
            <a-input v-model:value="createForm.password" placeholder="可选；不填则回退默认凭据" />
          </a-form-item>
        </template>
        <a-form-item v-else label="已批准的目标别名（targetRef）" required>
          <a-input v-model:value="createForm.targetRef" placeholder="例如：voglander-dev-sip" />
        </a-form-item>
      </a-form>
    </a-modal>
  </div>
</template>
