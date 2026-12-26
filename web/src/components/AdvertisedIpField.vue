<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { ds2Api } from '@/api/ds2';
import type { DS2ListResponse } from '@/api/types';
import { validAdvertisedIp } from './deviceCreateContract';

const props = defineProps<{ bindIp?: string; error?: string; systemDefault?: boolean }>();
const value = defineModel<string>();
const addresses = ref<string[]>([]);
const suggestions = computed(() => [...new Set([props.bindIp || '', ...addresses.value, '127.0.0.1'])]
  .filter(validAdvertisedIp).map(ip => ({ value: ip })));

// rc.4 exposes configured and observed addresses, not an interface enumeration.
onMounted(async () => {
  const [settings, ports] = await Promise.all([
    props.systemDefault ? null : ds2Api.settings<{ active?: { network?: { bindIp?: string } } }>().catch(() => null),
    ds2Api.ports<DS2ListResponse<{ ip: string; state: string }>>().catch(() => null),
  ]);
  addresses.value = [
    settings?.active?.network?.bindIp || '',
    ...(ports?.items || []).filter(p => p.state !== 'EXTERNAL').map(p => p.ip),
  ];
});
</script>

<template>
  <a-form-item label="通告地址（advertisedIp）" :validate-status="error ? 'error' : undefined" :help="error">
    <a-auto-complete v-model:value="value" :options="suggestions"
      :placeholder="systemDefault ? '留空时按监听地址确定' : '留空沿用系统配置'" />
    <div class="ds-caption mt-1">可参考本机已配置的监听地址。请选择对端可达的 IPv4，0.0.0.0 仅用于监听。</div>
  </a-form-item>
</template>
