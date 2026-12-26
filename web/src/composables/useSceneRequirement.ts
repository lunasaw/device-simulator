import { computed, type ComputedRef } from 'vue';
import { useInstanceStore } from '@/stores/instance';
import { useSceneStore } from '@/stores/scene';

export type SceneBlockReason = 'CONTROL_PLANE_UNAVAILABLE' | 'LOADING' | 'SCENE_LOAD_FAILED' | 'NO_SCENE';

export interface SceneBlocker {
  reason: SceneBlockReason;
  title: string;
  detail: string;
  /** Whether "go to scene management" can resolve the blocker. */
  canManageScenes: boolean;
}

/**
 * Devices always belong to a scene (POST /sim/v2/scenes/{sceneId}/devices).
 * Explains why scene-scoped writes cannot be sent instead of silently ignoring them.
 */
export function resolveSceneBlocker(input: {
  entryMode: string;
  offlineMock: boolean;
  instanceError: string | null;
  sceneLoading: boolean;
  sceneError: string | null;
  sceneId: string;
}): SceneBlocker | null {
  if (input.entryMode === 'console' && !input.offlineMock) {
    return {
      reason: 'CONTROL_PLANE_UNAVAILABLE',
      title: '当前服务未启用 DS2 控制面，无法读取场景或创建设备',
      detail:
        '本页面由统一控制台入口提供，/sim/v2 接口未挂载（启动时未设置 DS_V2_ENABLED=1）。请服务负责人以 DS_V2_ENABLED=1 重启后刷新页面。',
      canManageScenes: false,
    };
  }
  if (input.instanceError) {
    return {
      reason: 'CONTROL_PLANE_UNAVAILABLE',
      title: '控制面连接异常，无法读取场景或创建设备',
      detail: input.instanceError,
      canManageScenes: false,
    };
  }
  if (input.sceneId) return null;
  if (input.sceneLoading) {
    return { reason: 'LOADING', title: '正在加载场景列表…', detail: '场景加载完成后即可创建设备。', canManageScenes: false };
  }
  if (input.sceneError) {
    return {
      reason: 'SCENE_LOAD_FAILED',
      title: '场景列表加载失败，无法创建设备',
      detail: input.sceneError,
      canManageScenes: true,
    };
  }
  return {
    reason: 'NO_SCENE',
    title: '请先创建或选择场景',
    detail: '设备必须归属某个场景。当前实例没有可用场景，请先在「场景管理」创建场景，再回到本页创建设备。',
    canManageScenes: true,
  };
}

export function useSceneRequirement(sceneId?: () => string): ComputedRef<SceneBlocker | null> {
  const instanceStore = useInstanceStore();
  const sceneStore = useSceneStore();
  return computed(() =>
    resolveSceneBlocker({
      entryMode: instanceStore.entryMode,
      offlineMock: instanceStore.offlineMock,
      instanceError: instanceStore.error,
      sceneLoading: sceneStore.loading,
      sceneError: sceneStore.error,
      sceneId: sceneId ? sceneId() : sceneStore.currentSceneId,
    }),
  );
}
