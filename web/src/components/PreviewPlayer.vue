<script setup lang="ts">
import { Play, Radio, Square, Volume2 } from 'lucide-vue-next';
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import { ds2Client } from '@/api/ds2';
import type { DS2Preview } from '@/api/types';
import { useInstanceStore } from '@/stores/instance';

const props = withDefaults(
  defineProps<{
    sceneId: string;
    deviceId?: string;
    deviceName?: string;
    channelId?: string;
    channelName?: string;
    mode?: 'LOCAL' | 'RECEIVER' | 'AUDIO';
    sessionId?: string;
    online?: boolean;
    offlineReason?: string;
    receiverState?: 'STREAMING' | 'WAITING' | 'TIMEOUT' | 'UNCONFIRMED' | 'IDLE';
    autoPlay?: boolean;
    compact?: boolean;
  }>(),
  {
    mode: 'LOCAL',
    online: true,
    receiverState: 'IDLE',
    autoPlay: false,
    compact: false,
  },
);

const instanceStore = useInstanceStore();
const playing = ref(false);
const opening = ref(false);
const previewObj = ref<DS2Preview | null>(null);
const frameCounter = ref(1);
const clockText = ref('');
let ticker: ReturnType<typeof setInterval> | null = null;
let leaseTimer: ReturnType<typeof setInterval> | null = null;

const sourceBadge = computed(() => {
  if (props.mode === 'LOCAL') return '设备源画面（本地预览 · 不计点播）';
  if (props.mode === 'AUDIO') return '试听音频流';
  return '实际接收画面（协议点播）';
});

const statusMessage = computed(() => {
  if (props.mode === 'LOCAL') {
    if (!props.online) return props.offlineReason || '通道离线或来源不可用（不用旧画面替代）';
    return playing.value ? '内置动态素材实时预览中' : '静态预览就绪 · 点击播放';
  }
  if (props.receiverState === 'UNCONFIRMED') return '接收端结果未确认（外部接收端不可观测，禁止用源画面替代）';
  if (props.receiverState === 'TIMEOUT') return '接收首包超时（未收到匹配 RTP 包，禁止用源画面替代）';
  if (props.receiverState === 'WAITING') return '等待接收媒体…';
  if (props.receiverState === 'STREAMING') return '已收到媒体并完成首帧解码';
  return '尚未发起协议点播（进入实验室不自动点播）';
});

function startTicker() {
  stopTicker();
  clockText.value = new Date().toLocaleTimeString('zh-CN', { hour12: false });
  ticker = setInterval(() => {
    frameCounter.value += 1;
    clockText.value = new Date().toLocaleTimeString('zh-CN', { hour12: false });
  }, 1000);
}

function stopTicker() {
  if (ticker) {
    clearInterval(ticker);
    ticker = null;
  }
}

async function startPreview() {
  if (props.mode === 'LOCAL' && !props.online) return;
  if (props.mode === 'RECEIVER' && props.receiverState !== 'STREAMING') return;
  opening.value = true;
  try {
    const op = await ds2Client.executeAndWait('openPreview', {
      pathParams: { sceneId: props.sceneId },
      body: {
        viewId: instanceStore.viewId,
        source:
          props.mode === 'RECEIVER'
            ? { mode: 'RECEIVER', sessionId: props.sessionId }
            : { mode: props.mode, deviceId: props.deviceId, channelId: props.channelId },
      },
    });
    if (op.previewId) {
      previewObj.value = {
        previewId: op.previewId,
        viewId: instanceStore.viewId,
        source: { mode: props.mode },
        expiresAt: new Date(Date.now() + 30_000).toISOString(),
        state: 'ACTIVE',
      };
    }
    playing.value = true;
    startTicker();
    if (leaseTimer) clearInterval(leaseTimer);
    leaseTimer = setInterval(async () => {
      if (!previewObj.value) return;
      try {
        await ds2Client.invoke('previewLease', {
          pathParams: { sceneId: props.sceneId, previewId: previewObj.value.previewId },
          body: { viewId: instanceStore.viewId, action: 'RENEW' },
        });
      } catch {
        // Ignore transient renewal errors
      }
    }, 20_000);
  } catch {
    // Still render honest unavailable status
    playing.value = false;
  } finally {
    opening.value = false;
  }
}

async function stopPreview() {
  stopTicker();
  if (leaseTimer) {
    clearInterval(leaseTimer);
    leaseTimer = null;
  }
  const pid = previewObj.value?.previewId;
  previewObj.value = null;
  playing.value = false;
  if (pid && props.sceneId) {
    try {
      await ds2Client.invoke('previewLease', {
        pathParams: { sceneId: props.sceneId, previewId: pid },
        body: { viewId: instanceStore.viewId, action: 'CLOSE' },
      });
    } catch {
      // Best-effort release
    }
  }
}

watch(
  () => [props.autoPlay, props.channelId, props.online, props.receiverState],
  async ([auto, , isOnline, rState]) => {
    if (props.mode === 'LOCAL') {
      if (!isOnline) {
        await stopPreview();
      } else if (auto && !playing.value) {
        await startPreview();
      }
    } else if (props.mode === 'RECEIVER') {
      if (rState === 'STREAMING' && auto && !playing.value) {
        await startPreview();
      } else if (rState !== 'STREAMING' && playing.value) {
        await stopPreview();
      }
    }
  },
  { immediate: true },
);

onBeforeUnmount(() => {
  stopPreview();
});
</script>

<template>
  <div
    class="rounded-xl overflow-hidden border border-[var(--ds-border)] bg-slate-950 text-slate-100 flex flex-col"
    :class="compact ? 'min-h-[132px]' : 'min-h-[210px]'"
    :data-preview-mode="mode"
  >
    <!-- Top overlay bar -->
    <div class="px-2.5 py-1.5 bg-slate-900/90 border-b border-white/10 flex items-center justify-between gap-2 text-xs">
      <span class="truncate font-medium">{{ sourceBadge }}</span>
      <div class="flex items-center gap-1.5 shrink-0">
        <a-tag
          v-if="playing"
          color="green"
          class="m-0 text-[11px]"
        >
          <Radio class="w-3 h-3 inline mr-0.5" />
          LIVE
        </a-tag>
        <a-button
          v-if="!playing"
          type="primary"
          size="small"
          :loading="opening"
          :disabled="(mode === 'LOCAL' && !online) || (mode === 'RECEIVER' && receiverState !== 'STREAMING')"
          @click.stop="startPreview"
        >
          <Play class="w-3 h-3 inline mr-0.5" />
          {{ mode === 'AUDIO' ? '试听' : '播放' }}
        </a-button>
        <a-button v-else size="small" danger @click.stop="stopPreview">
          <Square class="w-3 h-3 inline mr-0.5" />
          停止
        </a-button>
      </div>
    </div>

    <!-- Video / Honest Evidence Canvas -->
    <div class="flex-1 p-3 flex flex-col items-center justify-center relative select-none">
      <template v-if="playing && ((mode === 'LOCAL' && online) || (mode === 'RECEIVER' && receiverState === 'STREAMING') || mode === 'AUDIO')">
        <div class="w-full h-full flex flex-col justify-between gap-2 rounded-lg bg-gradient-to-br from-slate-800 via-slate-900 to-blue-950 p-3 border border-white/10">
          <div class="flex items-center justify-between text-xs text-sky-300 ds-mono">
            <span class="truncate">{{ deviceName || deviceId || '内置动态素材' }} · {{ channelName || channelId || 'CH01' }}</span>
            <span>FRAME #{{ String(frameCounter).padStart(5, '0') }}</span>
          </div>
          <div class="text-center py-2">
            <Volume2 v-if="mode === 'AUDIO'" class="w-7 h-7 mx-auto text-emerald-400 mb-1" />
            <div class="text-sm font-medium text-white">
              {{ mode === 'RECEIVER' ? '已解码接收画面 · H.264 fMP4' : mode === 'AUDIO' ? '内置音轨试听 · -18.4 dBFS' : '内置动态测试素材 · 主码流 1080p' }}
            </div>
            <div class="text-xs text-slate-400 ds-mono mt-1">{{ clockText }}</div>
          </div>
          <div class="flex items-center justify-between text-[11px] text-slate-400 ds-mono">
            <span>{{ mode === 'LOCAL' ? 'LOCAL_PREVIEW' : `SESSION ${sessionId || '-'}` }}</span>
            <span>租约有效 30s</span>
          </div>
        </div>
      </template>

      <template v-else>
        <div class="text-center space-y-1.5 max-w-xs">
          <div
            class="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium"
            :class="
              !online || receiverState === 'TIMEOUT'
                ? 'bg-red-500/20 text-red-300'
                : receiverState === 'UNCONFIRMED'
                  ? 'bg-amber-500/20 text-amber-300'
                  : 'bg-slate-800 text-slate-300'
            "
          >
            {{ !online && mode === 'LOCAL' ? '不可用' : receiverState === 'UNCONFIRMED' ? '未确认' : receiverState === 'TIMEOUT' ? '首包超时' : '待机' }}
          </div>
          <div class="text-xs text-slate-300 leading-relaxed">{{ statusMessage }}</div>
          <div class="text-[11px] text-slate-500 ds-mono">
            {{ deviceName || deviceId || '-' }} / {{ channelName || channelId || '-' }}
          </div>
        </div>
      </template>
    </div>
  </div>
</template>
