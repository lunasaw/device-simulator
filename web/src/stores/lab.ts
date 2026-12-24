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

export const useLabStore = defineStore('lab', () => {
  const tabs = ref<LabTabState[]>([]);
  const activeLabId = ref<string>('');
  const sessions = ref<DS2Session[]>([]);
  const events = ref<Array<Record<string, unknown>>>([]);
  const captures = ref<DS2Capture[]>([]);
  const timelineMeta = ref<{ earliestSeq: number; lastSeq: number; nextAfter: number; history?: string }>({
    earliestSeq: 0,
    lastSeq: 0,
    nextAfter: 0,
  });

  const activeTab = computed(() => tabs.value.find((t) => t.lab.labId === activeLabId.value) || null);

  function upsertTab(lab: DS2Lab): LabTabState {
    const reuseKey = buildLabReuseKey({
      sceneId: lab.sceneId,
      protocol: lab.pair.protocol,
      initiatorId: lab.pair.initiator?.id,
      responderId: lab.pair.responder?.id,
      channelId: lab.pair.channelId,
    });
    const existing = tabs.value.find((t) => t.lab.labId === lab.labId || t.reuseKey === reuseKey);
    if (existing) {
      existing.lab = lab;
      activeLabId.value = existing.lab.labId;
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
    };
    tabs.value.push(created);
    activeLabId.value = lab.labId;
    return created;
  }

  async function loadSceneLabs(sceneId: string): Promise<void> {
    if (!sceneId) return;
    const [labRes, sessRes, tlRes] = await Promise.all([
      ds2Api.labs<DS2ListResponse<DS2Lab>>({ pathParams: { sceneId } }).catch(() => ({ items: [] })),
      ds2Api.sessions<DS2ListResponse<DS2Session>>({ pathParams: { sceneId } }).catch(() => ({ items: [] })),
      ds2Api.timeline<DS2TimelineResponse>({ pathParams: { sceneId } }).catch(() => ({
        items: [],
        earliestSeq: 0,
        lastSeq: 0,
        nextAfter: 0,
        history: undefined as string | undefined,
      })),
    ]);
    for (const lab of labRes.items || []) {
      if (!lab.closedAt) {
        upsertTab(lab);
      }
    }
    sessions.value = sessRes.items || [];
    events.value = tlRes.items || [];
    timelineMeta.value = {
      earliestSeq: tlRes.earliestSeq || 0,
      lastSeq: tlRes.lastSeq || 0,
      nextAfter: tlRes.nextAfter || 0,
      history: tlRes.history,
    };
  }

  async function openOrReuseLab(
    sceneId: string,
    viewId: string,
    pair: DS2Lab['pair'],
  ): Promise<LabTabState | null> {
    const key = buildLabReuseKey({
      sceneId,
      protocol: pair.protocol,
      initiatorId: pair.initiator?.id,
      responderId: pair.responder?.id,
      channelId: pair.channelId,
    });
    const existing = tabs.value.find((t) => t.reuseKey === key);
    if (existing) {
      activeLabId.value = existing.lab.labId;
      return existing;
    }
    const op = await ds2Client.executeAndWait('openLab', {
      pathParams: { sceneId },
      body: { viewId, pair },
    });
    await loadSceneLabs(sceneId);
    if (op.labId) {
      activeLabId.value = op.labId;
      return tabs.value.find((t) => t.lab.labId === op.labId) || null;
    }
    return activeTab.value;
  }

  async function closeTab(sceneId: string, labId: string, viewId: string): Promise<void> {
    try {
      await ds2Client.executeAndWait('closeLab', {
        pathParams: { sceneId, labId },
        body: { viewId },
      });
    } catch {
      // Best-effort close; keep UI responsive
    }
    tabs.value = tabs.value.filter((t) => t.lab.labId !== labId);
    if (activeLabId.value === labId) {
      activeLabId.value = tabs.value[0]?.lab.labId || '';
    }
  }

  return {
    tabs,
    activeLabId,
    activeTab,
    sessions,
    events,
    captures,
    timelineMeta,
    upsertTab,
    loadSceneLabs,
    openOrReuseLab,
    closeTab,
  };
});
