<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import type { DS2Device, DS2Peer } from '@/api/types';
import { readPeerId, readPeerName, readPeerRole } from '@/components/deviceCreateContract';
import { readAll } from './peerOperations';
import type { PeerDraft, Upper } from './peerConfig';

const props = defineProps<{ draft: PeerDraft; sceneId: string; peers: DS2Peer[] }>();
const devices = ref<DS2Device[]>([]);
const error = ref('');
const sources = computed(() => devices.value.map(row => row.status || row));
const controllers = computed(() => props.peers.filter(p => readPeerRole(p) === 'GB_UPPER'));
const selected = computed({
  get: () => props.draft.uppers.map(u => u.peerId),
  set: (ids: string[]) => {
    props.draft.uppers = ids.map(peerId => props.draft.uppers.find(u => u.peerId === peerId) || { peerId });
  },
});
function setGrants(upper: Upper, ids: string[]) {
  upper.grants = ids.map(channelId => upper.grants?.find(g => g.channelId === channelId) || { channelId });
}
onMounted(async () => {
  try {
    devices.value = await readAll<DS2Device>('devices', { pathParams: { sceneId: props.sceneId } });
  } catch { error.value = '读取源设备失败，请检查场景后重试'; }
});
</script>

<template>
  <section class="space-y-3 mb-4">
    <div class="flex items-center justify-between">
      <span class="font-medium">共享源</span>
      <a-button size="small" @click="draft.sharedSources.push({ channelId: '', deviceId: '', sourceChannelId: '' })">添加共享源</a-button>
    </div>
    <div v-if="error" class="text-red-600">{{ error }}</div>
    <div v-for="(s,i) in draft.sharedSources" :key="i" class="grid grid-cols-1 sm:grid-cols-2 gap-2 bg-[var(--ds-canvas)] p-3 rounded-lg">
      <a-select v-model:value="s.deviceId" aria-label="源设备" @change="s.sourceChannelId = ''">
        <a-select-option v-for="d in sources" :key="d.deviceId" :value="d.deviceId">{{ d.name }} · {{ d.deviceId }}</a-select-option>
      </a-select>
      <a-select v-model:value="s.sourceChannelId" aria-label="源通道">
        <a-select-option v-for="ch in sources.find(d => d.deviceId === s.deviceId)?.channels" :key="ch.channelId" :value="ch.channelId">
          {{ ch.channelId }}
        </a-select-option>
      </a-select>
      <a-input v-model:value="s.channelId" placeholder="下级通道 ID" />
      <a-input v-model:value="s.gbId" placeholder="对外编码（选填）" />
      <a-button type="link" danger size="small" @click="draft.sharedSources.splice(i, 1)">移除此源</a-button>
    </div>
    <div>绑定国标上级</div>
    <a-select v-model:value="selected" mode="multiple" class="w-full" placeholder="选择一个或多个上级">
      <a-select-option v-for="p in controllers" :key="readPeerId(p)" :value="readPeerId(p)">{{ readPeerName(p) }} · {{ readPeerId(p) }}</a-select-option>
    </a-select>
    <div v-for="u in draft.uppers" :key="u.peerId" class="p-3 border border-[var(--ds-border)] rounded-lg space-y-2">
      <div class="font-medium">{{ u.peerId }}</div>
      <a-checkbox :checked="u.grants === undefined" @change="u.grants = u.grants === undefined ? [] : undefined">继承全部有效共享源</a-checkbox>
      <template v-if="u.grants">
        <a-select class="w-full" mode="multiple" :value="u.grants.map(g => g.channelId)" placeholder="明确不共享任何通道"
          @change="(ids: string[]) => setGrants(u, ids)">
          <a-select-option v-for="s in draft.sharedSources.filter(s => s.channelId)" :key="s.channelId" :value="s.channelId">{{ s.channelId }}</a-select-option>
        </a-select>
        <a-input v-for="g in u.grants" :key="g.channelId" v-model:value="g.gbId" :addon-before="g.channelId" placeholder="该上级专用编码（选填）" />
      </template>
    </div>
  </section>
</template>
