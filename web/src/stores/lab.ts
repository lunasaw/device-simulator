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
  return buildLabReuseKey({
    sceneId,
    protocol: pair.protocol,
    initiatorId: pair.initiator?.id,
    responderId: pair.responder?.id,
    channelId: pair.channelId,
  });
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
  const MAX_TIMELINE_EVENTS = 500;

  const activeTab = computed(() => tabs.value.find((t) => t.lab.labId === activeLabId.value) || null);

  function upsertTab(lab: DS2Lab): LabTabState {
    const reuseKey = reuseKeyOf(lab.sceneId, lab.pair);
    const existing = tabs.value.find((t) => t.lab.labId === lab.labId || t.reuseKey === reuseKey);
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
    const tlRes = await ds2Api
      .timeline<DS2TimelineResponse>({
        pathParams: { sceneId: scene },
        query: {
          labId,
          includeHeartbeat: opts.includeHeartbeat ? true : undefined,
          after: incremental ? timelineMeta.value.nextAfter : undefined,
          limit: 200,
        },
      })
      .catch(() => null);
    if (!tlRes || reqSeq !== timelineReqSeq) return;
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

  async function loadSceneLabs(scene: string, opts: LabRefreshOptions = lastOptions.value): Promise<void> {
    if (!scene) return;
    if (scene !== sceneId.value) {
      tabs.value = [];
      activeLabId.value = '';
      sceneId.value = scene;
      events.value = [];
      timelineKey = '';
      timelineReqSeq += 1;
      timelineMeta.value = { earliestSeq: 0, lastSeq: 0, nextAfter: 0 };
    }
    lastOptions.value = opts;
    const [labRes, sessRes] = await Promise.all([
      ds2Api
        .labs<DS2ListResponse<DS2Lab>>({ pathParams: { sceneId: scene }, query: { viewId: opts.viewId } })
        .catch(() => ({ items: [] as DS2Lab[] })),
      ds2Api
        .sessions<DS2ListResponse<DS2Session>>({ pathParams: { sceneId: scene }, query: { limit: 200 } })
        .catch(() => ({ items: [] as DS2Session[] })),
    ]);
    const openLabs = (labRes.items || []).filter((lab) => !lab.closedAt);
    for (const lab of openLabs) upsertTab(lab);
    // Drop tabs whose lab was closed or belongs to another view.
    const openIds = new Set(openLabs.map((l) => l.labId));
    tabs.value = tabs.value.filter((t) => openIds.has(t.lab.labId));
    if (!tabs.value.some((t) => t.lab.labId === activeLabId.value)) {
      activeLabId.value = tabs.value[0]?.lab.labId || '';
    }
    sessions.value = sessRes.items || [];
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
    const existing = tabs.value.find((t) => t.reuseKey === key);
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
    if (op.labId) activeLabId.value = op.labId;
    await loadSceneLabs(scene, { ...lastOptions.value, viewId });
    return (op.labId && tabs.value.find((t) => t.lab.labId === op.labId)) || activeTab.value;
  }

  /** Activate a lab opened by another operation (quickPair / demo) once it shows up in the listing. */
  async function focusLab(scene: string, labId: string | undefined, viewId: string): Promise<void> {
    if (labId) activeLabId.value = labId;
    await loadSceneLabs(scene, { ...lastOptions.value, viewId });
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
