import { defineStore } from 'pinia';
import { ref } from 'vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import { createOfflineMockTransport } from '@/api/mock-transport';
import type { DS2Instance, EntryMode } from '@/api/types';

export function readMetaContent(name: string): string {
  if (typeof document === 'undefined') return '';
  const el = document.querySelector(`meta[name="${name}"]`);
  return el?.getAttribute('content')?.trim() || '';
}

const VIEW_ID_KEY = 'ds.v2.viewId';
const VIEW_ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,95}$/;

/** Per-browser-tab view identity (sessionStorage survives reloads, not shared across tabs). Not a credential. */
export function resolveViewId(): string {
  const fresh = `view-${Math.random().toString(36).slice(2, 10)}`;
  try {
    const stored = typeof sessionStorage !== 'undefined' ? sessionStorage.getItem(VIEW_ID_KEY) : null;
    if (stored && VIEW_ID_PATTERN.test(stored)) return stored;
    sessionStorage?.setItem(VIEW_ID_KEY, fresh);
  } catch {
    // Storage unavailable (privacy mode): fall back to an in-memory view id.
  }
  return fresh;
}

export const useInstanceStore = defineStore('instance', () => {
  // pageToken MUST stay in memory only — never written to localStorage or cookies.
  const pageToken = ref('');
  const entryMode = ref<EntryMode>('v2');
  const instance = ref<DS2Instance | null>(null);
  const capabilities = ref<Array<Record<string, unknown>>>([]);
  const offlineMock = ref(false);
  const loading = ref(false);
  const bootstrapped = ref(false);
  const error = ref<string | null>(null);
  const mismatchRunId = ref<string | null>(null);
  // Lab tabs, captures and previews are owned by viewId; keep it stable across reloads of the same browser tab.
  const viewId = ref(resolveViewId());
  let bootstrapPromise: Promise<void> | null = null;

  function detectBootstrap(): { token: string; mode: EntryMode; forceMock: boolean } {
    const rawToken = readMetaContent('ds-page-token');
    const token = rawToken && rawToken !== 'PAGE_ACCESS' ? rawToken : '';
    const rawMode = readMetaContent('ds-entry-mode');
    const mode: EntryMode =
      rawMode === 'console' || rawMode === 'manual' || rawMode === 'v2' ? rawMode : 'v2';
    const params = typeof window !== 'undefined' ? new URLSearchParams(window.location.search) : null;
    const forceMock = params?.get('mock') === '1';
    return { token, mode, forceMock };
  }

  async function bootstrap(): Promise<void> {
    if (bootstrapPromise) return bootstrapPromise;
    bootstrapPromise = (async () => {
      loading.value = true;
      error.value = null;
      mismatchRunId.value = null;

      const { token, mode, forceMock } = detectBootstrap();
      pageToken.value = token;
      entryMode.value = mode;

      ds2Client.configure({
        token,
        onInstanceMismatch: (newRunId) => {
          mismatchRunId.value = newRunId;
        },
      });

      if (forceMock) {
        enableOfflineMock();
      }

      if (mode === 'console' && !forceMock) {
        // ConsoleServer hosts /api/* directly; /sim/v2 may not be mounted.
        return;
      }

      try {
        const info = await ds2Api.instance<DS2Instance>();
        instance.value = info;
        ds2Client.configure({ runId: info.runId });
        try {
          const capRes = await ds2Api.capabilities<{ protocols?: Array<Record<string, unknown>> }>();
          capabilities.value = capRes?.protocols || [];
        } catch {
          capabilities.value = [];
        }
      } catch (e) {
        if (forceMock) {
          error.value = e instanceof Error ? e.message : String(e);
        } else {
          error.value = e instanceof Error ? e.message : '无法连接本地 Device Simulator 实例';
        }
      }
    })().finally(() => {
      loading.value = false;
      bootstrapped.value = true;
      bootstrapPromise = null;
    });
    return bootstrapPromise;
  }

  function enableOfflineMock(): void {
    const mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
    offlineMock.value = true;
    error.value = null;
  }

  async function reconnect(): Promise<void> {
    mismatchRunId.value = null;
    await bootstrap();
  }

  return {
    pageToken,
    entryMode,
    instance,
    capabilities,
    offlineMock,
    loading,
    bootstrapped,
    error,
    mismatchRunId,
    viewId,
    bootstrap,
    enableOfflineMock,
    reconnect,
  };
});
