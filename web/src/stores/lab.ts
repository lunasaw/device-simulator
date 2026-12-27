import { defineStore } from 'pinia';
import { computed, ref } from 'vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import type { DS2Capture, DS2Lab, DS2ListResponse, DS2Session, DS2TimelineResponse } from '@/api/types';

export type LabDebugMode = 'FREE' | 'SPECIALTY';
export type LabSpecialty =
  | 'REGISTER'
  | 'CATALOG'
  | 'LIVE'
  | 'PTZ'
  | 'PLAYBACK'
  | 'ALARM'
  | 'POSITION'
  | 'AUDIO'
  | 'FAULT';

export interface LabTabState {
  lab: DS2Lab;
  reuseKey: string;
  mode: LabDebugMode;
  specialty: LabSpecialty;
  hideHeartbeat: boolean;
  followLatest: boolean;
  filterKeyword: string;
  expandedEventId: string | null;
  activeCaptureId: string | null;
  /** Faults injected from this tab that are still waiting for recovery. */
  faultIds: string[];
}

export interface LabRefreshOptions {
  /** Only list labs owned by this view (closeLab/startCapture are view-scoped). */
  viewId?: string;
  /** Include heartbeat evidence in the timeline (DS2 timeline excludes it by default). */
  includeHeartbeat?: boolean;
}

export function buildLabReuseKey(pair: {
  sceneId: string;
  protocol: string;
  initiatorId?: string;
  responderId?: string;
  channelId?: string;
}): string {
  return [
    pair.sceneId,
    pair.protocol,
    pair.initiatorId || '',
    pair.responderId || '',
    pair.channelId || '',
  ].join('|');
}

function reuseKeyOf(sceneId: string, pair: DS2Lab['pair']): string {
  const key = buildLabReuseKey({
    sceneId,
    protocol: pair.protocol,
    initiatorId: pair.initiator?.kind + ':' + pair.initiator?.id,
    responderId: pair.responder?.kind + ':' + pair.responder?.id,
    channelId: pair.channelId,
  });
  return [key, pair.leaseId, pair.managedRole, pair.profileToken].join('|');
}

export const useLabStore = defineStore('lab', () => {
  const tabs = ref<LabTabState[]>([]);
  const activeLabId = ref<string>('');
  const sceneId = ref<string>('');
  const sessions = ref<DS2Session[]>([]);
  const events = ref<Array<Record<string, unknown>>>([]);
  const captures = ref<DS2Capture[]>([]);
  const timelineMeta = ref<{ earliestSeq: number; lastSeq: number; nextAfter: number; history?: string }>({
    earliestSeq: 0,
    lastSeq: 0,
    nextAfter: 0,
  });
  const lastOptions = ref<LabRefreshOptions>({});
  let timelineKey = '';
  let timelineReqSeq = 0;
  let timelineAbort: AbortController | null = null;
  let labsReqSeq = 0;
  let labsAbort: AbortController | null = null;
  const MAX_TIMELINE_EVENTS = 500;

  const activeTab = computed(() => tabs.value.find((t) => t.lab.labId === activeLabId.value) || null);

  function upsertTab(lab: DS2Lab): LabTabState {
    const reuseKey = reuseKeyOf(lab.sceneId, lab.pair);
    const existing = tabs.value.find((t) => t.lab.labId === lab.labId && t.lab.viewId === lab.viewId);
    if (existing) {
      existing.lab = lab;
      existing.reuseKey = reuseKey;
      return existing;
    }
    const created: LabTabState = {
      lab,
      reuseKey,
      mode: 'FREE',
      specialty: 'LIVE',
      hideHeartbeat: true,
      followLatest: true,
      filterKeyword: '',
      expandedEventId: null,
      activeCaptureId: null,
      faultIds: [],
    };
    tabs.value.push(created);
    return created;
  }

  async function loadTimeline(scene: string, opts: LabRefreshOptions): Promise<void> {
    const labId = activeLabId.value || undefined;
    const key = [scene, labId || '', opts.includeHeartbeat ? 'hb' : ''].join('|');
    const incremental = key === timelineKey && timelineMeta.value.nextAfter > 0;
    const reqSeq = ++timelineReqSeq;
    timelineAbort?.abort();
    const controller = typeof AbortController !== 'undefined' ? new AbortController() : null;
    timelineAbort = controller;
    const tlRes = await ds2Api
      .timeline<DS2TimelineResponse>({
        pathParams: { sceneId: scene },
        signal: controller?.signal,
        query: {
          labId,
          includeHeartbeat: opts.includeHeartbeat ? true : undefined,
          after: incremental ? timelineMeta.value.nextAfter : undefined,
          limit: 200,
        },
      })
      .catch(() => null);
    if (timelineAbort === controller) timelineAbort = null;
    if (!tlRes || reqSeq !== timelineReqSeq || controller?.signal.aborted) return;
    const items = tlRes.items || [];
    events.value = (incremental ? [...events.value, ...items] : items).slice(-MAX_TIMELINE_EVENTS);
    timelineKey = key;
    timelineMeta.value = {
      earliestSeq: tlRes.earliestSeq ?? 0,
      lastSeq: tlRes.lastSeq ?? 0,
      nextAfter: incremental ? (tlRes.nextAfter ?? timelineMeta.value.nextAfter) : (tlRes.nextAfter ?? 0),
      history: tlRes.history,
    };
  }

  async function loadSceneLabs(scene: string, opts: LabRefreshOptions = lastOptions.value, focus?: string): Promise<void> {
    if (!scene) return;
    const request = ++labsReqSeq;
    labsAbort?.abort();
    const controller = typeof AbortController !== 'undefined' ? new AbortController() : null;
    labsAbort = controller;
    if (scene !== sceneId.value || opts.viewId !== lastOptions.value.viewId) {
      sessions.value = [];
      tabs.value = [];
      activeLabId.value = '';
      sceneId.value = scene;
      events.value = [];
      timelineKey = '';
      timelineReqSeq += 1;
      timelineAbort?.abort();
      timelineAbort = null;
      timelineMeta.value = { earliestSeq: 0, lastSeq: 0, nextAfter: 0 };
    }
    lastOptions.value = opts;
    const [labRes, sessRes] = await Promise.all([
      ds2Api
        .labs<DS2ListResponse<DS2Lab>>({ pathParams: { sceneId: scene }, query: { viewId: opts.viewId, limit: 200 }, signal: controller?.signal })
        .catch(() => ({ items: [] as DS2Lab[] })),
      ds2Api
        .sessions<DS2ListResponse<DS2Session>>({ pathParams: { sceneId: scene }, query: { limit: 200 }, signal: controller?.signal })
        .catch(() => ({ items: [] as DS2Session[] })),
    ]);
    if (labsAbort === controller) labsAbort = null;
    if (request !== labsReqSeq || controller?.signal.aborted) return;
    const openLabs = (labRes.items || []).filter((lab) => !lab.closedAt && lab.sceneId === scene
      && (!opts.viewId || lab.viewId === opts.viewId));
    for (const lab of openLabs) upsertTab(lab);
    // Drop tabs whose lab was closed or belongs to another view.
    const openIds = new Set(openLabs.map((l) => l.labId));
    tabs.value = tabs.value.filter((t) => openIds.has(t.lab.labId));
    const requested = focus ?? activeLabId.value;
    activeLabId.value = openIds.has(requested) ? requested
      : (focus === undefined && !requested && tabs.value.length === 1 ? tabs.value[0].lab.labId : '');
    sessions.value = (sessRes.items || []).filter(s => s.sceneId === scene);
    await loadTimeline(scene, opts);
  }

  async function refresh(): Promise<void> {
    if (sceneId.value) await loadSceneLabs(sceneId.value, lastOptions.value);
  }

  async function selectTab(labId: string): Promise<void> {
    activeLabId.value = labId;
    if (sceneId.value) await loadTimeline(sceneId.value, lastOptions.value);
  }

  async function openOrReuseLab(scene: string, viewId: string, pair: DS2Lab['pair']): Promise<LabTabState | null> {
    const key = reuseKeyOf(scene, pair);
    const existing = tabs.value.find((t) => t.lab.viewId === viewId && t.reuseKey === key);
    if (existing) {
      await selectTab(existing.lab.labId);
      return existing;
    }
    const op = await ds2Client.executeAndWait('openLab', {
      pathParams: { sceneId: scene },
      body: { viewId, pair },
    });
    if (op.state && op.state !== 'SUCCEEDED') {
      throw new Error(op.issue?.message || `打开调试标签失败（${op.state}）`);
    }
    await focusLab(scene, op.labId, viewId);
    if (activeTab.value?.reuseKey !== key) {
      activeLabId.value = '';
      throw new Error('实验室回读的双方或通道与请求不一致，请重新选择');
    }
    return activeTab.value;
  }

  /** Activate a lab opened by another operation (quickPair / demo) once it shows up in the listing. */
  async function focusLab(scene: string, labId: string | undefined, viewId: string): Promise<void> {
    if (!labId) throw new Error('操作未返回实验室标识');
    await loadSceneLabs(scene, { ...lastOptions.value, viewId }, labId);
    if (activeLabId.value !== labId) throw new Error('未找到当前视图的实验室，请重新选择');
  }

  async function closeTab(scene: string, labId: string, viewId: string): Promise<void> {
    await ds2Client.executeAndWait('closeLab', {
      pathParams: { sceneId: scene, labId },
      body: { viewId },
    });
    tabs.value = tabs.value.filter((t) => t.lab.labId !== labId);
    if (activeLabId.value === labId) {
      activeLabId.value = tabs.value[0]?.lab.labId || '';
    }
    await loadTimeline(scene, lastOptions.value);
  }

  return {
    tabs,
    activeLabId,
    activeTab,
    sceneId,
    sessions,
    events,
    captures,
    timelineMeta,
    upsertTab,
    loadSceneLabs,
    refresh,
    selectTab,
    openOrReuseLab,
    focusLab,
    closeTab,
  };
});
