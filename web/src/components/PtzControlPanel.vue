<script setup lang="ts">
import { ArrowDown, ArrowLeft, ArrowRight, ArrowUp, Circle, ZoomIn, ZoomOut } from 'lucide-vue-next';
import { ref } from 'vue';
import { message } from 'ant-design-vue';
import { ds2Client } from '@/api/ds2';

const props = defineProps<{
  sceneId: string;
  deviceId: string;
  channelId: string;
  ptzState?: Record<string, unknown>;
  disabled?: boolean;
}>();

const emit = defineEmits<{
  (e: 'updated'): void;
}>();

const speed = ref(0.5);
const presetName = ref('预置位 1');
const presetId = ref('1');
const busy = ref(false);

async function sendPtz(payload: Record<string, unknown>, label: string) {
  if (props.disabled) return;
  busy.value = true;
  try {
    await ds2Client.executeAndWait('ptz', {
      pathParams: {
        sceneId: props.sceneId,
        deviceId: props.deviceId,
        channelId: props.channelId,
      },
      body: payload,
    });
    message.success(`云台命令已执行：${label}`);
    emit('updated');
  } catch (e) {
    message.error(e instanceof Error ? e.message : '云台控制失败');
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <div class="ds-card p-3 space-y-3" data-testid="ptz-control-panel">
    <div class="flex items-center justify-between">
      <span class="text-xs font-semibold">云台状态与控制（GB28181 / ONVIF 共用同一姿态）</span>
      <span class="ds-caption">画面不随云台裁切</span>
    </div>

    <div class="grid grid-cols-3 gap-2 text-center bg-[var(--ds-canvas)] rounded-lg p-2 text-xs ds-mono">
      <div>Pan: {{ ptzState?.pan ?? 0 }}°</div>
      <div>Tilt: {{ ptzState?.tilt ?? 0 }}°</div>
      <div>Zoom: {{ ptzState?.zoom ?? 1 }}x</div>
    </div>

    <div class="flex items-center justify-between gap-4">
      <div class="grid grid-cols-3 gap-1 w-28">
        <div />
        <a-button size="small" :disabled="disabled || busy" aria-label="上移" @click="sendPtz({ action: 'MOVE', tilt: speed, timeoutMs: 800 }, '上移')">
          <ArrowUp class="w-3.5 h-3.5" />
        </a-button>
        <div />
        <a-button size="small" :disabled="disabled || busy" aria-label="左移" @click="sendPtz({ action: 'MOVE', pan: -speed, timeoutMs: 800 }, '左移')">
          <ArrowLeft class="w-3.5 h-3.5" />
        </a-button>
        <a-button size="small" :disabled="disabled || busy" aria-label="停止" @click="sendPtz({ action: 'STOP' }, '停止')">
          <Circle class="w-3 h-3" />
        </a-button>
        <a-button size="small" :disabled="disabled || busy" aria-label="右移" @click="sendPtz({ action: 'MOVE', pan: speed, timeoutMs: 800 }, '右移')">
          <ArrowRight class="w-3.5 h-3.5" />
        </a-button>
        <div />
        <a-button size="small" :disabled="disabled || busy" aria-label="下移" @click="sendPtz({ action: 'MOVE', tilt: -speed, timeoutMs: 800 }, '下移')">
          <ArrowDown class="w-3.5 h-3.5" />
        </a-button>
        <div />
      </div>

      <div class="flex-1 space-y-2">
        <div class="flex items-center gap-2">
          <a-button size="small" :disabled="disabled || busy" @click="sendPtz({ action: 'MOVE', zoom: speed, timeoutMs: 600 }, '放大')">
            <ZoomIn class="w-3.5 h-3.5 inline mr-1" />
            变倍 +
          </a-button>
          <a-button size="small" :disabled="disabled || busy" @click="sendPtz({ action: 'MOVE', zoom: -speed, timeoutMs: 600 }, '缩小')">
            <ZoomOut class="w-3.5 h-3.5 inline mr-1" />
            变倍 -
          </a-button>
        </div>
        <div class="flex items-center gap-2 text-xs">
          <span>速度</span>
          <a-slider v-model:value="speed" :min="0.1" :max="1" :step="0.1" class="flex-1" />
        </div>
      </div>
    </div>

    <div class="flex flex-wrap items-center gap-2 pt-2 border-t border-[var(--ds-border)]">
      <a-input v-model:value="presetId" size="small" class="w-14" placeholder="ID" />
      <a-input v-model:value="presetName" size="small" class="flex-1 min-w-[100px]" placeholder="预置位名称" />
      <a-button size="small" :disabled="disabled || busy" @click="sendPtz({ action: 'SAVE_PRESET', presetId, name: presetName }, '保存预置位')">
        保存
      </a-button>
      <a-button size="small" type="primary" ghost :disabled="disabled || busy" @click="sendPtz({ action: 'CALL_PRESET', presetId }, '调用预置位')">
        调用
      </a-button>
    </div>
  </div>
</template>
