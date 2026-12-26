<script setup lang="ts">
import { Play, Radio, Square, Volume2 } from 'lucide-vue-next';
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import type { DS2Preview } from '@/api/types';
import { useInstanceStore } from '@/stores/instance';
import type { ClientPresentEvidence } from '@/views/lab/labContract';

const props = withDefaults(
  defineProps<{
    sceneId: string;
    deviceId?: string;
    deviceName?: string;
    channelId?: string;
    channelName?: string;
    mode?: 'LOCAL' | 'RECEIVER' | 'AUDIO';
    sessionId?: string;
    sessionType?: string;
    stream?: string;
    online?: boolean;
    offlineReason?: string;
    receiverState?: 'STREAMING' | 'WAITING' | 'TIMEOUT' | 'UNCONFIRMED' | 'IDLE';
    autoPlay?: boolean;
    compact?: boolean;
    labId?: string;
  }>(),
  {
    mode: 'LOCAL',
    online: true,
    receiverState: 'IDLE',
    autoPlay: false,
    compact: false,
  },
);

const emit = defineEmits<{
  (e: 'present-state', payload: ClientPresentEvidence & { mode: 'LOCAL' | 'RECEIVER' | 'AUDIO'; sessionId?: string }): void;
}>();

const instanceStore = useInstanceStore();
const playing = ref(false);
const opening = ref(false);
const previewObj = ref<DS2Preview | null>(null);
const openError = ref('');
const mediaUrl = ref('');
const mediaRendered = ref(false);
const mediaError = ref('');
const videoSize = ref('');
const renderedBatchCount = ref(0);
const videoRef = ref<HTMLVideoElement | null>(null);
const audioRef = ref<HTMLAudioElement | null>(null);

let leaseTimer: ReturnType<typeof setInterval> | null = null;
let refreshTimer: ReturnType<typeof setTimeout> | null = null;
let fetchAbort: AbortController | null = null;
let runToken = 0;
let previewSceneId = '';

function abortInFlight() {
  if (fetchAbort) {
    fetchAbort.abort();
    fetchAbort = null;
  }
}

function isAbortError(e: unknown): boolean {
  return Boolean(e && typeof e === 'object' && (e as { name?: string }).name === 'AbortError');
}

function emitPresent(
  state: ClientPresentEvidence['state'],
  extra: { width?: number; height?: number; error?: string } = {},
) {
  emit('present-state', {
    mode: props.mode,
    sessionId: props.sessionId,
    state,
    ...extra,
  });
}

function revokeMediaUrl(url: string) {
  if (url && typeof URL !== 'undefined' && typeof URL.revokeObjectURL === 'function') {
    URL.revokeObjectURL(url);
  }
}

function clearRefreshTimer() {
  if (refreshTimer) {
    clearTimeout(refreshTimer);
    refreshTimer = null;
  }
}

const sourceBadge = computed(() => {
  if (props.mode === 'LOCAL') return '设备源画面（本地预览 · 不计点播）';
  if (props.mode === 'AUDIO') {
    const kind = props.sessionType === 'BROADCAST' ? '语音广播' : '语音对讲';
    return `实际接收音频（${kind} · 8kHz PCMA）`;
  }
  const typeLabel =
    props.sessionType === 'REPLAY'
      ? '录像回放'
      : props.sessionType === 'DOWNLOAD'
        ? '录像下载流'
        : '实时点播';
  const streamSuffix = props.stream ? ` · ${props.stream}` : '';
  return `实际接收画面（${typeLabel}${streamSuffix}）`;
});

const overlayTagLabel = computed(() => {
  if (props.mode === 'AUDIO') {
    return props.sessionType === 'BROADCAST' ? 'AUDIO BROADCAST' : 'AUDIO TALK';
  }
  const base = props.sessionType && props.sessionType !== 'LIVE' ? props.sessionType : 'LIVE';
  const streamPart = props.stream ? ` ${props.stream}` : '';
  return videoSize.value ? `${base}${streamPart} ${videoSize.value}` : `${base}${streamPart}`;
});

const statusMessage = computed(() => {
  if (mediaError.value) return mediaError.value;
  if (openError.value && !playing.value) return `预览未打开：${openError.value}`;
  if (props.mode === 'LOCAL') {
    if (!props.online) return props.offlineReason || '通道离线或来源不可用（不用旧画面替代）';
    return playing.value ? '正在读取并解码本地视频流…' : '静态预览就绪 · 点击播放';
  }
  if (props.receiverState === 'UNCONFIRMED') return '接收端结果未确认（外部接收端不可观测，禁止用源画面替代）';
  if (props.receiverState === 'TIMEOUT') return '接收首包超时（未收到匹配 RTP 包，禁止用源画面替代）';
  if (props.receiverState === 'WAITING') return '等待接收媒体…';
  if (props.receiverState === 'STREAMING') {
    if (props.mode === 'AUDIO') {
      return playing.value ? '正在拉取并解码 PCMA 音频 WAV…' : '已收到 PCMA 音频并完成解码，点击试听';
    }
    return playing.value ? '正在拉取并解码接收端 H.264 fMP4…' : '已收到媒体并完成后端首帧解码，点击播放呈现';
  }
  return '尚未发起协议点播（进入实验室不自动点播）';
});

async function fetchMediaBlob(targetSceneId: string, previewId: string, signal?: AbortSignal): Promise<Blob | null> {
  if (instanceStore.offlineMock) {
    return null;
  }
  const content = await ds2Api.previewContent<unknown>({
    pathParams: { sceneId: targetSceneId, previewId },
    query: { viewId: instanceStore.viewId },
    signal,
  });
  if (typeof Blob !== 'undefined' && content instanceof Blob && content.size > 0) {
    const expectAudio = props.mode === 'AUDIO';
    if (content.type && (expectAudio ? !content.type.startsWith('audio/') : !content.type.startsWith('video/'))) {
      throw new Error(`返回内容类型不是${expectAudio ? '音频' : '视频'}流（${content.type}）`);
    }
    return content;
  }
  return null;
}

async function loadNextMediaChunk(token: number, targetSceneId: string, previewId: string, isInitial: boolean) {
  if (token !== runToken || !playing.value) return;
  abortInFlight();
  const controller = typeof AbortController !== 'undefined' ? new AbortController() : null;
  fetchAbort = controller;
  try {
    const blob = await fetchMediaBlob(targetSceneId, previewId, controller?.signal);
    if (token !== runToken || !playing.value) return;
    if (!blob) {
      if (isInitial) {
        mediaRendered.value = false;
        videoSize.value = '';
        mediaError.value = instanceStore.offlineMock
          ? '当前为离线契约回放模式，无真实可解码视听流（不渲染模拟画面）'
          : '服务未返回可解码的视听流（禁止用状态卡替代真实画面）';
        emitPresent('UNCONFIRMED', { error: mediaError.value });
      }
      return;
    }
    const nextUrl = URL.createObjectURL(blob);
    const prevUrl = mediaUrl.value;
    mediaError.value = '';
    mediaUrl.value = nextUrl;
    renderedBatchCount.value += 1;
    await nextTick();
    if (prevUrl && prevUrl !== nextUrl) revokeMediaUrl(prevUrl);
    const el = props.mode === 'AUDIO' ? audioRef.value : videoRef.value;
    if (el && typeof el.play === 'function') {
      el.play().catch(() => {
        // Autoplay may require user gesture in strict browser settings; metadata/first-frame events still confirm decode.
      });
    }
  } catch (e) {
    if (token !== runToken || isAbortError(e)) return;
    const msg = e instanceof Error ? e.message : '读取预览流失败';
    mediaRendered.value = false;
    videoSize.value = '';
    mediaError.value = `无法加载真实视听流：${msg}`;
    emitPresent('FAILED', { error: msg });
  } finally {
    if (fetchAbort === controller) fetchAbort = null;
  }
}

function handleVideoFrameReady() {
  const el = videoRef.value;
  if (!el || !playing.value) return;
  if (el.readyState >= 2 && el.videoWidth > 0 && el.videoHeight > 0) {
    mediaRendered.value = true;
    mediaError.value = '';
    videoSize.value = `${el.videoWidth}×${el.videoHeight}`;
    emitPresent('PRESENTED', { width: el.videoWidth, height: el.videoHeight });
  }
}

function handleVideoEnded() {
  clearRefreshTimer();
  const pid = previewObj.value?.previewId;
  const sid = previewSceneId;
  if (!playing.value || !pid || !sid || props.mode === 'AUDIO') return;
  const token = runToken;
  refreshTimer = setTimeout(() => {
    void loadNextMediaChunk(token, sid, pid, false);
  }, 120);
}

function handleAudioReady() {
  const el = audioRef.value;
  if (!el || !playing.value) return;
  if (el.readyState >= 2) {
    mediaRendered.value = true;
    mediaError.value = '';
    emitPresent('PRESENTED');
  }
}

function handleMediaError() {
  if (!playing.value || !mediaUrl.value) return;
  const err = (props.mode === 'AUDIO' ? audioRef.value?.error : videoRef.value?.error) || null;
  const reason = err?.message || '浏览器无法解码当前媒体流';
  mediaRendered.value = false;
  videoSize.value = '';
  mediaError.value = `画面呈现失败：${reason}`;
  emitPresent('FAILED', { error: reason });
}

async function startPreview() {
  if (props.mode === 'LOCAL' && !props.online) return;
  if (props.mode !== 'LOCAL' && props.receiverState !== 'STREAMING') return;
  if (props.mode !== 'LOCAL' && !props.sessionId) return;

  const token = ++runToken;
  const targetSceneId = props.sceneId;
  clearRefreshTimer();
  abortInFlight();
  const openController = typeof AbortController !== 'undefined' ? new AbortController() : null;
  fetchAbort = openController;
  opening.value = true;
  mediaError.value = '';
  mediaRendered.value = false;
  videoSize.value = '';
  emitPresent('WAITING');

  try {
    const op = await ds2Client.executeAndWait('openPreview', {
      pathParams: { sceneId: targetSceneId },
      signal: openController?.signal,
      body: {
        viewId: instanceStore.viewId,
        labId: props.labId,
        // DS2PreviewSource discriminates on "source" (LOCAL needs device+channel, RECEIVER/AUDIO need a session).
        source:
          props.mode === 'LOCAL'
            ? { source: 'LOCAL', deviceId: props.deviceId, channelId: props.channelId, stream: 'MAIN' }
            : { source: props.mode, sessionId: props.sessionId },
      },
    });
    if (token !== runToken) return;
    if (op.state && op.state !== 'SUCCEEDED') {
      throw new Error(op.issue?.message || `预览未就绪（${op.state}）`);
    }
    openError.value = '';
    if (!op.previewId) {
      throw new Error('openPreview 未返回 previewId');
    }
    previewSceneId = targetSceneId;
    previewObj.value = {
      previewId: op.previewId,
      viewId: instanceStore.viewId,
      source: { mode: props.mode },
      expiresAt: new Date(Date.now() + 30_000).toISOString(),
      state: 'ACTIVE',
    };
    playing.value = true;
    renderedBatchCount.value = 0;

    if (leaseTimer) clearInterval(leaseTimer);
    leaseTimer = setInterval(async () => {
      if (!previewObj.value || !previewSceneId || token !== runToken) return;
      try {
        await ds2Client.invoke('previewLease', {
          pathParams: { sceneId: previewSceneId, previewId: previewObj.value.previewId },
          body: { viewId: instanceStore.viewId, action: 'RENEW' },
        });
      } catch {
        // Ignore transient renewal errors
      }
    }, 20_000);

    await loadNextMediaChunk(token, targetSceneId, op.previewId, true);
  } catch (e) {
    if (token !== runToken || isAbortError(e)) return;
    playing.value = false;
    mediaRendered.value = false;
    openError.value = e instanceof Error ? e.message : '预览打开失败';
    emitPresent('FAILED', { error: openError.value });
  } finally {
    if (fetchAbort === openController) fetchAbort = null;
    if (token === runToken) opening.value = false;
  }
}

async function stopPreview() {
  runToken += 1;
  clearRefreshTimer();
  abortInFlight();
  opening.value = false;
  if (leaseTimer) {
    clearInterval(leaseTimer);
    leaseTimer = null;
  }
  const el = props.mode === 'AUDIO' ? audioRef.value : videoRef.value;
  if (el && typeof el.pause === 'function') {
    el.pause();
  }
  const oldUrl = mediaUrl.value;
  mediaUrl.value = '';
  if (oldUrl) revokeMediaUrl(oldUrl);
  mediaRendered.value = false;
  mediaError.value = '';
  videoSize.value = '';
  renderedBatchCount.value = 0;

  const pid = previewObj.value?.previewId;
  const ownerSceneId = previewSceneId;
  previewObj.value = null;
  previewSceneId = '';
  playing.value = false;
  emitPresent('IDLE');
  if (pid && ownerSceneId) {
    try {
      await ds2Client.invoke('previewLease', {
        pathParams: { sceneId: ownerSceneId, previewId: pid },
        body: { viewId: instanceStore.viewId, action: 'RELEASE' },
      });
    } catch {
      // Best-effort release
    }
  }
}

watch(
  () => [props.autoPlay, props.sceneId, props.channelId, props.online, props.receiverState, props.sessionId, props.mode],
  async ([auto, curSceneId, , isOnline, rState, sessId, curMode], prev) => {
    const prevSceneId = prev?.[1];
    const prevSessId = prev?.[5];
    const prevMode = prev?.[6];
    if ((prevSceneId && prevSceneId !== curSceneId) || (prevMode && prevMode !== curMode) || (prevSessId && prevSessId !== sessId)) {
      openError.value = '';
      mediaError.value = '';
      if (playing.value || mediaUrl.value || opening.value) {
        await stopPreview();
      }
    }
    if (curMode === 'LOCAL') {
      if (!isOnline) {
        await stopPreview();
      } else if (auto && !playing.value) {
        await startPreview();
      }
    } else if (curMode === 'RECEIVER' || curMode === 'AUDIO') {
      if (rState === 'STREAMING' && sessId) {
        if (auto && !playing.value) {
          await startPreview();
        }
      } else if (rState !== 'STREAMING' && (playing.value || mediaUrl.value || opening.value)) {
        await stopPreview();
      }
    }
  },
  { immediate: true },
);

defineExpose({ abortActive: stopPreview });

onBeforeUnmount(() => {
  void stopPreview();
});
</script>

<template>
  <div
    class="rounded-xl overflow-hidden border border-[var(--ds-border)] bg-slate-950 text-slate-100 flex flex-col"
    :class="compact ? 'min-h-[168px]' : 'min-h-[220px]'"
    :data-preview-mode="mode"
    :data-media-rendered="mediaRendered ? 'true' : 'false'"
  >
    <!-- Top overlay bar -->
    <div class="px-2.5 py-1.5 bg-slate-900/90 border-b border-white/10 flex items-center justify-between gap-2 text-xs">
      <span class="truncate font-medium">{{ sourceBadge }}</span>
      <div class="flex items-center gap-1.5 shrink-0">
        <a-tag
          v-if="playing && mediaRendered"
          color="green"
          class="m-0 text-[11px]"
        >
          <Radio class="w-3 h-3 inline mr-0.5" />
          {{ overlayTagLabel }}
        </a-tag>
        <a-tag
          v-else-if="playing && mediaError"
          color="red"
          class="m-0 text-[11px]"
        >
          呈现异常
        </a-tag>
        <a-tag
          v-else-if="playing"
          color="gold"
          class="m-0 text-[11px]"
        >
          等待首帧
        </a-tag>
        <a-button
          v-if="!playing"
          type="primary"
          size="small"
          :loading="opening"
          :disabled="(mode === 'LOCAL' && !online) || (mode !== 'LOCAL' && receiverState !== 'STREAMING')"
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

    <!-- Real Video / Audio Element or Honest Standby/Error State -->
    <div class="flex-1 p-2.5 flex flex-col items-center justify-center relative select-none min-h-[132px]">
      <template v-if="playing && mode === 'AUDIO' && mediaUrl">
        <div class="w-full flex flex-col items-center justify-center gap-2 py-3 px-2">
          <Volume2 class="w-7 h-7 text-emerald-400" />
          <audio
            ref="audioRef"
            :src="mediaUrl"
            controls
            autoplay
            class="w-full max-w-sm"
            data-testid="preview-audio-el"
            @loadeddata="handleAudioReady"
            @playing="handleAudioReady"
            @error="handleMediaError"
          />
          <div class="text-[11px] text-slate-400 ds-mono">
            {{ mediaRendered ? `已加载音轨 · SESSION ${sessionId || '-'}` : statusMessage }}
          </div>
        </div>
      </template>

      <template v-else-if="playing && mode !== 'AUDIO' && mediaUrl && !mediaError">
        <div class="w-full relative rounded-lg overflow-hidden bg-black border border-white/10">
          <video
            ref="videoRef"
            :src="mediaUrl"
            autoplay
            muted
            playsinline
            class="w-full block object-contain bg-black"
            :class="compact ? 'h-[144px]' : 'h-[200px]'"
            data-testid="preview-video-el"
            @loadeddata="handleVideoFrameReady"
            @playing="handleVideoFrameReady"
            @canplay="handleVideoFrameReady"
            @ended="handleVideoEnded"
            @error="handleMediaError"
          />
          <div
            v-if="!mediaRendered"
            class="absolute inset-0 flex items-center justify-center bg-slate-950/80 text-xs text-amber-200 px-3 text-center"
          >
            {{ statusMessage }}
          </div>
          <div
            v-else
            class="absolute bottom-1.5 left-1.5 right-1.5 flex items-center justify-between text-[10px] text-white/90 bg-black/55 px-2 py-0.5 rounded ds-mono pointer-events-none"
          >
            <span class="truncate">{{ mode === 'LOCAL' ? 'LOCAL' : `SESSION ${sessionId || '-'} · ${sessionType || 'LIVE'}${stream ? `/${stream}` : ''}` }} · H.264 fMP4</span>
            <span>{{ videoSize }} · 段#{{ renderedBatchCount }}</span>
          </div>
        </div>
      </template>

      <template v-else>
        <div class="text-center space-y-1.5 max-w-xs py-2">
          <div
            class="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium"
            :class="
              (!online && mode === 'LOCAL') || receiverState === 'TIMEOUT' || mediaError
                ? 'bg-red-500/20 text-red-300'
                : receiverState === 'UNCONFIRMED'
                  ? 'bg-amber-500/20 text-amber-300'
                  : 'bg-slate-800 text-slate-300'
            "
          >
            {{
              mediaError
                ? '未呈现'
                : !online && mode === 'LOCAL'
                  ? '不可用'
                  : receiverState === 'UNCONFIRMED'
                    ? '未确认'
                    : receiverState === 'TIMEOUT'
                      ? '首包超时'
                      : playing
                        ? '等待流'
                        : '待机'
            }}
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
