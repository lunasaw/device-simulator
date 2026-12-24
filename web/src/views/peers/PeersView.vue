<script setup lang="ts">
import { FlaskConical, Network, Play, Plus, Radar, Square, ZoomIn, ZoomOut } from 'lucide-vue-next';
import { computed, onMounted, reactive, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import { message } from 'ant-design-vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import type { DS2ListResponse, DS2Peer, DS2Relation } from '@/api/types';
import { useSceneStore } from '@/stores/scene';

const router = useRouter();
const sceneStore = useSceneStore();
const sceneId = computed(() => sceneStore.currentSceneId);

const activeTab = ref<'list' | 'graph'>('list');
const sourceFilter = ref<'ALL' | 'LOCAL' | 'EXTERNAL'>('ALL');
const peers = ref<DS2Peer[]>([]);
const relations = ref<DS2Relation[]>([]);
const loading = ref(false);

const createOpen = ref(false);
const createForm = reactive({
  name: '',
  source: 'LOCAL' as 'LOCAL' | 'EXTERNAL',
  role: 'GB_UPPER' as 'GB_UPPER' | 'GB_LOWER' | 'ONVIF_CLIENT',
  targetRef: '',
  credentialRef: '',
  port: 15061,
});

// Relation Graph zoom & pan (read-only view transform; dragging never mutates connections - AC-37)
const graphScale = ref(1);
const graphPan = reactive({ x: 0, y: 0 });
const draggingGraph = ref(false);
let dragStart = { x: 0, y: 0 };
const selectedRelation = ref<DS2Relation | null>(null);

const filteredPeers = computed(() =>
  peers.value.filter((p) => {
    if (sourceFilter.value === 'ALL') return true;
    return p.saved?.source === sourceFilter.value;
  }),
);

async function loadAll() {
  if (!sceneId.value) return;
  loading.value = true;
  try {
    const [pRes, rRes] = await Promise.all([
      ds2Api.peers<DS2ListResponse<DS2Peer>>({ pathParams: { sceneId: sceneId.value } }).catch(() => ({ items: [] })),
      ds2Api.relations<DS2ListResponse<DS2Relation>>({ pathParams: { sceneId: sceneId.value } }).catch(() => ({ items: [] })),
    ]);
    peers.value = pRes.items || [];
    relations.value = rRes.items || [];
  } finally {
    loading.value = false;
  }
}

onMounted(loadAll);
watch(sceneId, loadAll);

async function handleCreatePeer() {
  if (!createForm.name.trim()) {
    message.warning('请输入测试端名称');
    return;
  }
  await ds2Client.executeAndWait('createPeer', {
    pathParams: { sceneId: sceneId.value },
    body: {
      name: createForm.name.trim(),
      source: createForm.source,
      role: createForm.role,
      port: createForm.source === 'LOCAL' ? createForm.port : undefined,
      targetRef: createForm.source === 'EXTERNAL' ? createForm.targetRef || 'approved-target' : undefined,
      credentialRef: createForm.credentialRef || undefined,
    },
  });
  createOpen.value = false;
  createForm.name = '';
  message.success('测试端已创建');
  await loadAll();
}

async function toggleLocalPeer(peer: DS2Peer) {
  if (peer.saved?.source === 'EXTERNAL' || !peer.peerId) return;
  const action = peer.status?.state === 'RUNNING' ? 'STOP' : 'START';
  await ds2Client.executeAndWait('peerPower', {
    pathParams: { sceneId: sceneId.value, peerId: peer.peerId },
    body: { action },
  });
  message.success(`本地测试端已${action === 'START' ? '启动' : '停止'}`);
  await loadAll();
}

async function triggerOnvifDiscovery(peer: DS2Peer) {
  if (!peer.peerId) return;
  await ds2Client.executeAndWait('discover', {
    pathParams: { sceneId: sceneId.value, peerId: peer.peerId },
    body: { mode: 'UNICAST' },
  });
  message.success('已发起 ONVIF 单播发现（发现结果仅展示，不会自动扩大外联白名单）');
  await loadAll();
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

// Compute simple deterministic left-to-right auto-layout for SVG graph
const graphLayout = computed(() => {
  const leftNodes = new Map<string, { id: string; label: string; kind: string; y: number }>();
  const rightNodes = new Map<string, { id: string; label: string; kind: string; y: number }>();
  for (const r of relations.value) {
    const a = r.pair.initiator;
    const b = r.pair.responder;
    if (a?.id && !leftNodes.has(a.id)) {
      leftNodes.set(a.id, { id: a.id, label: a.name || a.id, kind: a.kind, y: 60 + leftNodes.size * 76 });
    }
    if (b?.id && !rightNodes.has(b.id)) {
      rightNodes.set(b.id, { id: b.id, label: b.name || b.id, kind: b.kind, y: 60 + rightNodes.size * 76 });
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
        <a-button type="primary" data-testid="create-peer-btn" @click="createOpen = true">
          <Plus class="w-4 h-4 inline mr-1" />
          新建测试端
        </a-button>
      </div>
    </div>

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
          :key="p.peerId"
          class="ds-card p-4 flex flex-col justify-between gap-3"
          :data-peer-source="p.saved?.source"
        >
          <div class="space-y-2">
            <div class="flex items-start justify-between gap-2">
              <div class="min-w-0">
                <div class="font-semibold truncate">{{ p.saved?.name || p.peerId }}</div>
                <div class="ds-caption">
                  {{ p.saved?.source === 'EXTERNAL' ? '外部目标' : '本地模拟' }} · {{ p.saved?.role }}
                </div>
              </div>
              <a-tag :color="p.saved?.source === 'EXTERNAL' ? 'geekblue' : p.status?.state === 'RUNNING' ? 'green' : 'default'" class="m-0">
                {{ p.status?.state || '就绪' }}
              </a-tag>
            </div>
            <div class="text-xs text-[var(--ds-text-secondary)] ds-mono bg-[var(--ds-canvas)] p-2 rounded-lg">
              <div v-if="p.saved?.sipId">SIP ID: {{ p.saved.sipId }}</div>
              <div v-if="p.saved?.port">监听: {{ p.saved.bindIp || '127.0.0.1' }}:{{ p.saved.port }}</div>
              <div v-if="p.saved?.targetRef">获准目标别名: {{ p.saved.targetRef }}</div>
              <div v-if="p.status?.lastResult">最近观测: {{ p.status.lastResult }}</div>
            </div>
          </div>

          <div class="flex flex-wrap items-center justify-between gap-2 pt-2 border-t border-[var(--ds-border)]">
            <div class="flex items-center gap-1.5">
              <!-- External peers MUST NOT have local start/stop controls (AC-35) -->
              <a-button
                v-if="p.saved?.source === 'LOCAL'"
                size="small"
                @click="toggleLocalPeer(p)"
              >
                <Square v-if="p.status?.state === 'RUNNING'" class="w-3 h-3 inline mr-1" />
                <Play v-else class="w-3 h-3 inline mr-1" />
                {{ p.status?.state === 'RUNNING' ? '停止' : '启动' }}
              </a-button>
              <a-button
                v-if="p.saved?.source === 'LOCAL' && p.saved?.role === 'ONVIF_CLIENT'"
                size="small"
                @click="triggerOnvifDiscovery(p)"
              >
                <Radar class="w-3.5 h-3.5 inline mr-1" />
                发现设备
              </a-button>
              <span v-if="p.saved?.source === 'EXTERNAL'" class="ds-caption">仅可查看观测结果</span>
            </div>
            <a-button
              size="small"
              type="primary"
              ghost
              @click="router.push({ path: '/lab', query: { peerId: p.peerId } })"
            >
              <FlaskConical class="w-3.5 h-3.5 inline mr-1" />
              协议调试
            </a-button>
          </div>
        </div>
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
                :stroke="e.rel.state === 'REJECTED' || e.rel.issue ? '#dc2626' : '#1677ff'"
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
                :fill="e.rel.state === 'REJECTED' ? '#dc2626' : 'var(--ds-text)'"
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
          <span class="font-semibold">{{ selectedRelation.pair.initiator?.name }}</span>
          →
          <span class="font-semibold">{{ selectedRelation.pair.responder?.name }}</span>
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
            <a-select-option value="ONVIF_CLIENT">ONVIF 客户端（ONVIF_CLIENT）</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="名称" required>
          <a-input v-model:value="createForm.name" placeholder="例如：本地测试上级乙" />
        </a-form-item>
        <a-form-item v-if="createForm.source === 'LOCAL'" label="本地监听端口">
          <a-input-number v-model:value="createForm.port" :min="1024" :max="65535" class="w-full" />
        </a-form-item>
        <a-form-item v-else label="已批准的目标别名（targetRef）">
          <a-input v-model:value="createForm.targetRef" placeholder="例如：voglander-dev-sip" />
        </a-form-item>
      </a-form>
    </a-modal>
  </div>
</template>
