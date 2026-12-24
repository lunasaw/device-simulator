import { defineStore } from 'pinia';
import { computed, ref } from 'vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import type { DS2ListResponse, DS2Scene } from '@/api/types';

export type WorkbenchViewPref = 'auto' | 'card' | 'list';
export type ResolvedWorkbenchLayout = 'empty' | 'single' | 'card' | 'list';

/**
 * Page Decision 01 & 17:
 * Auto layout depends strictly on configured device count in current scene
 * (each NVR counts as 1 device; channel count is never added):
 *   0 -> empty, 1 -> single, 2..8 -> card, >=9 -> list.
 */
export function resolveWorkbenchLayout(
  pref: WorkbenchViewPref,
  configuredDeviceCount: number,
): ResolvedWorkbenchLayout {
  if (pref === 'card') return 'card';
  if (pref === 'list') return 'list';
  if (configuredDeviceCount <= 0) return 'empty';
  if (configuredDeviceCount === 1) return 'single';
  if (configuredDeviceCount <= 8) return 'card';
  return 'list';
}

export const useSceneStore = defineStore('scene', () => {
  const scenes = ref<DS2Scene[]>([]);
  const currentSceneId = ref<string>('');
  const loading = ref(false);
  const error = ref<string | null>(null);
  // Page Decision 17: remember auto|card|list per scene independently.
  const viewPrefsByScene = ref<Record<string, WorkbenchViewPref>>({});

  const currentScene = computed(() => scenes.value.find((s) => s.sceneId === currentSceneId.value) || null);

  function getViewPref(sceneId?: string): WorkbenchViewPref {
    const id = sceneId || currentSceneId.value;
    return viewPrefsByScene.value[id] || 'auto';
  }

  function setViewPref(pref: WorkbenchViewPref, sceneId?: string): void {
    const id = sceneId || currentSceneId.value;
    if (!id) return;
    viewPrefsByScene.value = { ...viewPrefsByScene.value, [id]: pref };
  }

  async function loadScenes(preferredSceneId?: string): Promise<void> {
    loading.value = true;
    error.value = null;
    try {
      const res = await ds2Api.scenes<DS2ListResponse<DS2Scene>>();
      scenes.value = res?.items || [];
      const wanted = preferredSceneId || currentSceneId.value;
      if (wanted && scenes.value.some((s) => s.sceneId === wanted)) {
        currentSceneId.value = wanted;
      } else if (scenes.value.length > 0) {
        currentSceneId.value = scenes.value[0].sceneId;
      }
    } catch (e) {
      error.value = e instanceof Error ? e.message : '加载场景列表失败';
    } finally {
      loading.value = false;
    }
  }

  function selectScene(sceneId: string): void {
    if (scenes.value.some((s) => s.sceneId === sceneId)) {
      currentSceneId.value = sceneId;
    }
  }

  async function createScene(payload: { name: string; templateId?: string; autoStart?: boolean }): Promise<string | undefined> {
    const op = await ds2Client.executeAndWait('createScene', { body: payload });
    await loadScenes(op.sceneId);
    return op.sceneId;
  }

  async function copyScene(
    sourceSceneId: string,
    payload: { name: string; identity: 'REALLOCATE' | 'PRESERVE' },
  ): Promise<string | undefined> {
    const op = await ds2Client.executeAndWait('copyScene', {
      pathParams: { sceneId: sourceSceneId },
      body: payload,
    });
    await loadScenes(op.sceneId);
    return op.sceneId;
  }

  async function startDemo(protocol: 'GB28181' | 'ONVIF', viewId: string): Promise<{ sceneId?: string; labId?: string }> {
    const op = await ds2Client.executeAndWait('demo', { body: { protocol, viewId } });
    await loadScenes(op.sceneId);
    return { sceneId: op.sceneId, labId: op.labId };
  }

  return {
    scenes,
    currentSceneId,
    currentScene,
    loading,
    error,
    viewPrefsByScene,
    getViewPref,
    setViewPref,
    loadScenes,
    selectScene,
    createScene,
    copyScene,
    startDemo,
  };
});
