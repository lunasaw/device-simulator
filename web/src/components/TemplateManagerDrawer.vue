<script setup lang="ts">
import { Copy, Plus, Trash2 } from 'lucide-vue-next';
import { computed, ref, watch } from 'vue';
import { message } from 'ant-design-vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import type { DS2ListResponse, DS2Template } from '@/api/types';

const props = defineProps<{
  open: boolean;
  kind: 'DEVICE' | 'TRACK' | 'FAULT';
}>();

const emit = defineEmits<{
  (e: 'update:open', val: boolean): void;
  (e: 'select', tpl: DS2Template): void;
}>();

const loading = ref(false);
const items = ref<DS2Template[]>([]);
const newName = ref('');
const newDeviceKind = ref<'IPC' | 'PTZ_DOME' | 'MOBILE' | 'NVR'>('IPC');

const titleMap = {
  DEVICE: '设备模板管理（全局复用）',
  TRACK: '轨迹模板管理（全局复用）',
  FAULT: '故障模板管理（全局复用）',
};

const filtered = computed(() =>
  items.value.filter((t) => !t.kind || t.kind === props.kind),
);

async function load() {
  loading.value = true;
  try {
    const res = await ds2Api.templates<DS2ListResponse<DS2Template>>({
      query: { kind: props.kind },
    });
    items.value = res?.items || [];
  } finally {
    loading.value = false;
  }
}

watch(
  () => [props.open, props.kind],
  ([isOpen]) => {
    if (isOpen) load();
  },
);

async function handleCreate() {
  if (!newName.value.trim()) {
    message.warning('请输入模板名称');
    return;
  }
  await ds2Client.executeAndWait('createTemplate', {
    body: {
      name: newName.value.trim(),
      kind: props.kind,
      value:
        props.kind === 'DEVICE'
          ? { kind: newDeviceKind.value, protocols: ['GB28181', 'ONVIF'] }
          : props.kind === 'TRACK'
            ? { mode: 'ROUTE', repeat: 'LOOP', speedMps: 5 }
            : { scope: 'BINDING', type: 'HEARTBEAT_PAUSE', durationSeconds: 60 },
    },
  });
  newName.value = '';
  message.success('已保存自定义模板（更新或删除不影响已应用设备）');
  await load();
}

async function handleCopy(tpl: DS2Template) {
  await ds2Client.executeAndWait('copyTemplate', {
    pathParams: { templateId: tpl.templateId },
    body: { name: `${tpl.name} 副本` },
  });
  message.success('已复制模板');
  await load();
}

async function handleDelete(tpl: DS2Template) {
  const plan = await ds2Client.preview('deleteTemplate', {
    pathParams: { templateId: tpl.templateId },
    revision: tpl.revision,
  });
  await ds2Client.executeAndWait('deleteTemplate', {
    pathParams: { templateId: tpl.templateId },
    revision: tpl.revision,
    planId: plan.planId,
    confirm: 'DELETE',
  });
  message.success('已删除自定义模板');
  await load();
}
</script>

<template>
  <a-drawer
    :open="open"
    :title="titleMap[kind]"
    :width="520"
    @update:open="(v: boolean) => emit('update:open', v)"
  >
    <p class="ds-caption mb-3">
      规则 36：模板全局跨场景复用，但更新或删除模板不会自动改写已有设备、轨迹或故障配置。
    </p>

    <div class="ds-card p-3 mb-4 space-y-2">
      <div class="text-xs font-medium">新建自定义模板</div>
      <div class="flex flex-wrap gap-2">
        <a-input v-model:value="newName" placeholder="模板名称" class="flex-1 min-w-[160px]" />
        <a-select v-if="kind === 'DEVICE'" v-model:value="newDeviceKind" class="w-32">
          <a-select-option value="IPC">普通枪机</a-select-option>
          <a-select-option value="PTZ_DOME">云台球机</a-select-option>
          <a-select-option value="MOBILE">移动设备</a-select-option>
          <a-select-option value="NVR">NVR</a-select-option>
        </a-select>
        <a-button type="primary" @click="handleCreate">
          <Plus class="w-3.5 h-3.5 inline mr-1" />
          保存模板
        </a-button>
      </div>
    </div>

    <a-list :loading="loading" :data-source="filtered" item-layout="horizontal">
      <template #renderItem="{ item }">
        <a-list-item>
          <template #actions>
            <a-button size="small" type="link" @click="emit('select', item)">选用</a-button>
            <a-button size="small" type="text" title="复制模板" @click="handleCopy(item)">
              <Copy class="w-3.5 h-3.5" />
            </a-button>
            <a-button
              v-if="!item.builtIn"
              size="small"
              type="text"
              danger
              title="删除模板"
              @click="handleDelete(item)"
            >
              <Trash2 class="w-3.5 h-3.5" />
            </a-button>
          </template>
          <a-list-item-meta :title="item.name">
            <template #description>
              <div class="flex items-center gap-2 text-xs">
                <a-tag :color="item.builtIn ? 'blue' : 'green'" class="m-0">
                  {{ item.builtIn ? '内置' : '自定义' }}
                </a-tag>
                <span class="ds-mono">v{{ item.revision }}</span>
              </div>
            </template>
          </a-list-item-meta>
        </a-list-item>
      </template>
    </a-list>
  </a-drawer>
</template>
