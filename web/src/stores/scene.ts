import { defineStore } from 'pinia';
import { computed, ref } from 'vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import type { DS2ListResponse, DS2Operation, DS2Scene } from '@/api/types';
import { useInstanceStore } from '@/stores/instance';

const CURRENT_SCENE_KEY = 'ds.v2.currentScene';
const SCENE_ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,95}$/;

interface StoredSceneSelection {
  instanceId: string;
  runId: string;
  sceneId: string;
}

function readStoredSceneSelection(instanceId: string, runId: string): string {
  if (!instanceId || !runId || typeof sessionStorage === 'undefined') return '';
  try {
    const raw = sessionStorage.getItem(CURRENT_SCENE_KEY);
    if (!raw) return '';
    const parsed = JSON.parse(raw) as Partial<StoredSceneSelection> | null;
    if (!parsed || typeof parsed !== 'object') return '';
    if (parsed.instanceId !== instanceId || parsed.runId !== runId) return '';
    if (typeof parsed.sceneId !== 'string' || !SCENE_ID_PATTERN.test(parsed.sceneId)) return '';
    return parsed.sceneId;
  } catch {
    return '';
  }
}

function writeStoredSceneSelection(instanceId: string, runId: string, sceneId: string): void {
  if (!instanceId || !runId || typeof sessionStorage === 'undefined') return;
  try {
    if (!sceneId || !SCENE_ID_PATTERN.test(sceneId)) {
      sessionStorage.removeItem(CURRENT_SCENE_KEY);
      return;
    }
    const payload: StoredSceneSelection = { instanceId, runId, sceneId };
    sessionStorage.setItem(CURRENT_SCENE_KEY, JSON.stringify(payload));
  } catch {
    // Storage unavailable (privacy mode): fall back to in-memory selection.
  }
}

export interface LoadScenesOptions {
  /** Fallback when neither explicit preferredSceneId nor a valid stored selection applies (e.g. defaultSceneId). */
  fallbackSceneId?: string;
}

/** Built-in scene templates accepted by createScene.template (openapi enum). */
export type DS2SceneTemplate =
  | 'EMPTY'
  | 'DEMO'
  | 'GB28181'
  | 'ONVIF'
  | 'DUAL'
  | 'NVR'
  | 'CASCADE'
  | 'MOBILE'
  | 'ALARM'
  | 'FAULT'
  | 'LOAD';

export const BUILTIN_SCENE_TEMPLATES: Array<{ id: DS2SceneTemplate; name: string; desc: string }> = [
  { id: 'EMPTY', name: '空白场景', desc: '零设备起步，不自动创建对象' },
  { id: 'DEMO', name: '快速体验场景', desc: '停止态示例：1 台双协议云台球机 + 本地国标上级 + 本地 ONVIF 客户端' },
  { id: 'GB28181', name: 'GB28181 标准场景', desc: '1 台仅国标协议模拟 IPC + 本地国标上级（初始停止）' },
  { id: 'ONVIF', name: 'ONVIF 标准场景', desc: '1 台仅 ONVIF 协议模拟 IPC + 本地 ONVIF 客户端（初始停止）' },
  { id: 'DUAL', name: '双协议混合场景', desc: '1 台同时启用国标与 ONVIF 的 IPC + 本地国标上级 + 本地 ONVIF 客户端（初始停止）' },
  { id: 'NVR', name: 'NVR 混合通道场景', desc: '1 台 4 路混合 NVR + 1 台关联 IPC（内置/直连/ONVIF_RTSP）+ 本地双协议测试端（初始停止）' },
  { id: 'CASCADE', name: '国标级联场景', desc: '本地国标上级 + 本地模拟下级平台 + 1 台共享下属国标 IPC（初始停止）' },
  { id: 'MOBILE', name: '移动设备轨迹场景', desc: '1 台预置 WGS84 往返巡逻轨迹的双协议移动终端 + 本地双协议测试端（初始停止）' },
  { id: 'ALARM', name: '报警事件场景', desc: '1 台预置手动/场景启动报警规则的双协议 IPC + 本地双协议测试端（初始停止）' },
  { id: 'FAULT', name: '网络异常场景', desc: '1 台预置设备与国标断网故障规则的双协议 IPC + 本地双协议测试端（初始停止）' },
  { id: 'LOAD', name: '大规模压测场景', desc: '零设备、1 个本地国标上级 + 预置生成与压测配方（不启动负载）' },
];

/** A terminal operation that is not SUCCEEDED must not be reported to the user as success. */
export function requireSucceeded(op: DS2Operation, action: string): DS2Operation {
  if (op?.state === 'SUCCEEDED') return op;
  const reason = op?.issue?.message || op?.issue?.code || `操作状态 ${op?.state ?? 'UNKNOWN'}`;
  throw new Error(`${action}未成功：${reason}`);
}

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
  const instanceStore = useInstanceStore();
  const scenes = ref<DS2Scene[]>([]);
  const currentSceneId = ref<string>('');
  const loading = ref(false);
  const error = ref<string | null>(null);
  // Tracks the instance/run context of the last successful load so stale in-memory selections are dropped on switch.
  let lastLoadedContext: { instanceId: string; runId: string } | null = null;
  // Page Decision 17: remember auto|card|list per scene independently.
  const viewPrefsByScene = ref<Record<string, WorkbenchViewPref>>({});

  const currentScene = computed(() => scenes.value.find((s) => s.sceneId === currentSceneId.value) || null);

  function currentContext(): { instanceId: string; runId: string } {
    return {
      instanceId: instanceStore.instance?.instanceId || '',
      runId: instanceStore.instance?.runId || '',
    };
  }

  function getViewPref(sceneId?: string): WorkbenchViewPref {
    const id = sceneId || currentSceneId.value;
    return viewPrefsByScene.value[id] || 'auto';
  }

  function setViewPref(pref: WorkbenchViewPref, sceneId?: string): void {
    const id = sceneId || currentSceneId.value;
    if (!id) return;
    viewPrefsByScene.value = { ...viewPrefsByScene.value, [id]: pref };
  }

  async function loadScenes(preferredSceneId?: string, options?: LoadScenesOptions): Promise<void> {
    loading.value = true;
    error.value = null;
    try {
      const res = await ds2Api.scenes<DS2ListResponse<DS2Scene>>();
      scenes.value = res?.items || [];
      const ctx = currentContext();
      const contextChanged =
        lastLoadedContext !== null &&
        (lastLoadedContext.instanceId !== ctx.instanceId || lastLoadedContext.runId !== ctx.runId);
      const validIds = new Set(scenes.value.map((s) => s.sceneId));
      const inMemory = contextChanged ? '' : currentSceneId.value;
      const stored = readStoredSceneSelection(ctx.instanceId, ctx.runId);
      const candidates = [preferredSceneId, inMemory, stored, options?.fallbackSceneId];
      const resolved = candidates.find((id): id is string => Boolean(id && validIds.has(id)))
        ?? (scenes.value.length > 0 ? scenes.value[0].sceneId : '');

      currentSceneId.value = resolved;
      lastLoadedContext = ctx;
      writeStoredSceneSelection(ctx.instanceId, ctx.runId, resolved);
    } catch (e) {
      error.value = e instanceof Error ? e.message : '加载场景列表失败';
    } finally {
      loading.value = false;
    }
  }

  function selectScene(sceneId: string): void {
    if (SCENE_ID_PATTERN.test(sceneId) && scenes.value.some((s) => s.sceneId === sceneId)) {
      currentSceneId.value = sceneId;
      const ctx = currentContext();
      writeStoredSceneSelection(ctx.instanceId, ctx.runId, sceneId);
    }
  }

  /**
   * createScene contract (POST /sim/v2/scenes): body is strictly {name, template?}; additionalProperties=false.
   * autoStart is not part of createScene — it is applied afterwards via editScene (PUT + If-Match).
   */
  async function createScene(payload: { name: string; template?: DS2SceneTemplate; autoStart?: boolean }): Promise<string | undefined> {
    const body: { name: string; template?: DS2SceneTemplate } = { name: payload.name };
    if (payload.template) body.template = payload.template;
    const op = requireSucceeded(await ds2Client.executeAndWait('createScene', { body }), '创建场景');
    const sceneId = op.sceneId;
    await loadScenes(sceneId);
    if (payload.autoStart && sceneId) {
      const created = scenes.value.find((s) => s.sceneId === sceneId);
      if (!created) throw new Error(`场景 ${sceneId} 已创建，但回读不到，未能设置自动启动`);
      requireSucceeded(
        await ds2Client.executeAndWait('editScene', {
          pathParams: { sceneId },
          revision: created.revision,
          body: { name: created.name, autoStart: true },
        }),
        '设置自动启动',
      );
      await loadScenes(sceneId);
    }
    return sceneId;
  }

  async function copyScene(
    sourceSceneId: string,
    payload: { name: string; identity: 'REALLOCATE' | 'PRESERVE' },
    revision?: number,
  ): Promise<string | undefined> {
    const src = scenes.value.find((s) => s.sceneId === sourceSceneId);
    const targetRev = revision ?? src?.revision;
    if (targetRev === undefined) {
      throw new Error(`未找到待复制场景 ${sourceSceneId} 的当前版本，请刷新后重试`);
    }
    const plan = await ds2Client.preview('copyScene', {
      pathParams: { sceneId: sourceSceneId },
      revision: targetRev,
      body: payload,
    });
    if (!plan.executable) {
      const reason = plan.issues?.map((i) => i.message || i.code).filter(Boolean).join('；') || '存在冲突或前置条件未满足';
      throw new Error(`复制场景预检未通过：${reason}`);
    }
    const op = requireSucceeded(
      await ds2Client.executeAndWait('copyScene', {
        pathParams: { sceneId: sourceSceneId },
        revision: targetRev,
        planId: plan.planId,
        body: payload,
      }),
      '复制场景',
    );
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
