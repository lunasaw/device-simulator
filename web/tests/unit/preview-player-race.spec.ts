import Antd from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { nextTick } from 'vue';
import { ds2Client } from '@/api/ds2';
import type { DS2TransportRequest, DS2TransportResponse } from '@/api/client';
import PreviewPlayer from '@/components/PreviewPlayer.vue';
import { useInstanceStore } from '@/stores/instance';

interface Deferred<T> {
  promise: Promise<T>;
  resolve: (value: T) => void;
  reject: (reason?: unknown) => void;
}

function createDeferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function abortError(): DOMException {
  return new DOMException('The operation was aborted.', 'AbortError');
}

function mp4Blob(tag: string): Blob {
  return new Blob([`ftyp-${tag}`], { type: 'video/mp4' });
}

function wavBlob(tag: string): Blob {
  return new Blob([`RIFF-${tag}`], { type: 'audio/wav' });
}

async function settle(): Promise<void> {
  await flushPromises();
  await nextTick();
  await flushPromises();
}

describe('PreviewPlayer async race & cleanup regressions', () => {
  const createdUrls: string[] = [];
  const revokedUrls: string[] = [];
  let urlSeq = 0;

  beforeEach(() => {
    setActivePinia(createPinia());
    const instanceStore = useInstanceStore();
    instanceStore.offlineMock = false;
    instanceStore.viewId = 'view-race-1';
    createdUrls.length = 0;
    revokedUrls.length = 0;
    urlSeq = 0;

    vi.spyOn(URL, 'createObjectURL').mockImplementation(() => {
      const u = `blob:ds2-test/${++urlSeq}`;
      createdUrls.push(u);
      return u;
    });
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation((u: string) => {
      revokedUrls.push(u);
    });
  });

  afterEach(() => {
    ds2Client.setTransport(null);
    vi.restoreAllMocks();
  });

  it.each([{ channelId: 'C2' }, { deviceId: 'D2' }, { labId: 'L2' }])(
    'drops the previous local preview and lease on a target change %o',
    async (change) => {
      const pending = createDeferred<DS2TransportResponse>();
      const releases: string[] = [];
      let signal: AbortSignal | undefined;
      ds2Client.setTransport(async req => {
        switch (req.operation.operationId) {
          case 'openPreview':
            return { status: 200, headers: {}, json: { state: 'SUCCEEDED', previewId: 'P1' } };
          case 'previewContent':
            signal = req.signal;
            return pending.promise;
          case 'previewLease':
            releases.push(req.url);
            return { status: 200, headers: {}, json: { state: 'SUCCEEDED' } };
          default: throw new Error(req.url);
        }
      });
      const player = mount(PreviewPlayer, {
        props: { sceneId: 'S1', labId: 'L1', deviceId: 'D1', channelId: 'C1' },
        global: { plugins: [Antd] },
      });
      await player.get('button').trigger('click');
      await settle();
      expect(signal?.aborted).toBe(false);
      await player.setProps(change);
      pending.resolve({ status: 200, headers: {}, blob: mp4Blob('old') });
      await settle();
      expect(signal?.aborted).toBe(true);
      expect(releases).toEqual(['/sim/v2/scenes/S1/previews/P1/lease']);
      expect(createdUrls).toEqual([]);
      expect(player.find('video').exists()).toBe(false);
      player.unmount();
    },
  );

  it('releases a late open under the original scene and view without fetching its content', async () => {
    const pending = createDeferred<DS2TransportResponse>();
    const calls: unknown[] = [];
    ds2Client.setTransport(async req => {
      if (req.operation.operationId === 'openPreview') return pending.promise;
      calls.push([req.url, JSON.parse(req.bodyText || '{}')]);
      return { status: 200, headers: {}, json: { state: 'SUCCEEDED' } };
    });
    const player = mount(PreviewPlayer, {
      props: { sceneId: 'S1', labId: 'L1', deviceId: 'D1', channelId: 'C1' },
      global: { plugins: [Antd] },
    });
    await player.get('button').trigger('click');
    await settle();
    useInstanceStore().viewId = 'new-view';
    await player.setProps({ sceneId: 'S2', labId: 'L2' });
    pending.resolve({ status: 200, headers: {}, json: { state: 'SUCCEEDED', previewId: 'P1' } });
    await settle();
    expect(calls).toEqual([['/sim/v2/scenes/S1/previews/P1/lease', { action: 'RELEASE', viewId: 'view-race-1' }]]);
    expect(player.find('video').exists()).toBe(false);
    player.unmount();
  });

  it('aborts delayed previewContent on stop (abortActive), releases lease once, and ignores late blob', async () => {
    const contentDeferred = createDeferred<DS2TransportResponse>();
    let capturedContentSignal: AbortSignal | undefined;
    const releases: Array<{ url: string; body: Record<string, unknown> }> = [];
    const statusLog: number[] = [];

    ds2Client.setTransport(async (req: DS2TransportRequest) => {
      const op = req.operation.operationId;
      if (op === 'openPreview') {
        const res = { status: 200, headers: {}, json: { state: 'SUCCEEDED', previewId: 'PV1' } };
        statusLog.push(res.status);
        return res;
      }
      if (op === 'previewContent') {
        capturedContentSignal = req.signal;
        return contentDeferred.promise;
      }
      if (op === 'previewLease') {
        const body = req.bodyText ? (JSON.parse(req.bodyText) as Record<string, unknown>) : {};
        if (body.action === 'RELEASE') releases.push({ url: req.url, body });
        const res = { status: 200, headers: {}, json: { state: 'SUCCEEDED', previewId: 'PV1' } };
        statusLog.push(res.status);
        return res;
      }
      throw new Error(`Unexpected op: ${op}`);
    });

    const wrapper = mount(PreviewPlayer, {
      props: {
        sceneId: 'S2',
        deviceId: 'D1',
        channelId: 'C1',
        mode: 'RECEIVER',
        sessionId: 'M1',
        sessionType: 'DOWNLOAD',
        receiverState: 'STREAMING',
        autoPlay: true,
      },
      global: { plugins: [Antd] },
    });

    await settle();
    expect(capturedContentSignal).toBeDefined();
    expect(capturedContentSignal?.aborted).toBe(false);

    // Stop while previewContent is still delayed in-flight
    await (wrapper.vm as unknown as { abortActive: () => Promise<void> }).abortActive();
    // Calling abortActive again must be idempotent and must not emit a duplicate RELEASE
    await (wrapper.vm as unknown as { abortActive: () => Promise<void> }).abortActive();
    await settle();

    expect(capturedContentSignal?.aborted).toBe(true);
    expect(releases).toHaveLength(1);
    expect(releases[0].url).toContain('/scenes/S2/previews/PV1/lease');
    expect(releases[0].body).toEqual({ viewId: 'view-race-1', action: 'RELEASE' });

    // Late response arrives after stop: must NOT resurrect media element or error state
    contentDeferred.resolve({ status: 200, headers: {}, blob: mp4Blob('stale-M1') });
    await settle();

    expect(createdUrls).toHaveLength(0);
    expect(wrapper.attributes('data-media-rendered')).toBe('false');
    expect(wrapper.find('video').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('无法加载真实视听流');
    expect(statusLog.every((s) => s !== 422 && s !== 410)).toBe(true);

    const emittedStates = (wrapper.emitted('present-state') || []).map((e) => (e[0] as { state: string }).state);
    expect(emittedStates).toContain('WAITING');
    expect(emittedStates[emittedStates.length - 1]).toBe('IDLE');
    expect(emittedStates).not.toContain('FAILED');
    expect(emittedStates).not.toContain('PRESENTED');
  });

  it('swallows AbortError silently when delayed previewContent rejects upon abort', async () => {
    const contentDeferred = createDeferred<DS2TransportResponse>();
    let capturedSignal: AbortSignal | undefined;

    ds2Client.setTransport(async (req: DS2TransportRequest) => {
      if (req.operation.operationId === 'openPreview') {
        return { status: 200, headers: {}, json: { state: 'SUCCEEDED', previewId: 'PV-ABORT' } };
      }
      if (req.operation.operationId === 'previewContent') {
        capturedSignal = req.signal;
        req.signal?.addEventListener('abort', () => contentDeferred.reject(abortError()), { once: true });
        return contentDeferred.promise;
      }
      return { status: 200, headers: {}, json: { state: 'SUCCEEDED' } };
    });

    const wrapper = mount(PreviewPlayer, {
      props: {
        sceneId: 'S2',
        deviceId: 'D1',
        channelId: 'C1',
        mode: 'RECEIVER',
        sessionId: 'M1',
        sessionType: 'DOWNLOAD',
        receiverState: 'STREAMING',
        autoPlay: true,
      },
      global: { plugins: [Antd] },
    });

    await settle();
    await (wrapper.vm as unknown as { abortActive: () => Promise<void> }).abortActive();
    await settle();

    expect(capturedSignal?.aborted).toBe(true);
    expect(wrapper.find('video').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('无法加载真实视听流');
    expect(wrapper.text()).not.toContain('呈现异常');
    const emittedStates = (wrapper.emitted('present-state') || []).map((e) => (e[0] as { state: string }).state);
    expect(emittedStates).not.toContain('FAILED');
  });

  it('aborts delayed openPreview on receiverState drop to IDLE and ignores late previewId', async () => {
    const openDeferred = createDeferred<DS2TransportResponse>();
    let openSignal: AbortSignal | undefined;
    let contentCalled = 0;

    ds2Client.setTransport(async (req: DS2TransportRequest) => {
      if (req.operation.operationId === 'openPreview') {
        openSignal = req.signal;
        return openDeferred.promise;
      }
      if (req.operation.operationId === 'previewContent') {
        contentCalled += 1;
        return { status: 200, headers: {}, blob: mp4Blob('should-not-fetch') };
      }
      return { status: 200, headers: {}, json: { state: 'SUCCEEDED' } };
    });

    const wrapper = mount(PreviewPlayer, {
      props: {
        sceneId: 'S2',
        deviceId: 'D1',
        channelId: 'C1',
        mode: 'RECEIVER',
        sessionId: 'M1',
        sessionType: 'DOWNLOAD',
        receiverState: 'STREAMING',
        autoPlay: true,
      },
      global: { plugins: [Antd] },
    });

    await settle();
    expect(openSignal?.aborted).toBe(false);

    // Session transitions to IDLE while openPreview is still in-flight
    await wrapper.setProps({ receiverState: 'IDLE' });
    await settle();

    expect(openSignal?.aborted).toBe(true);

    // Late openPreview resolves after stop: must NOT call previewContent or mount video
    openDeferred.resolve({ status: 200, headers: {}, json: { state: 'SUCCEEDED', previewId: 'PV-LATE' } });
    await settle();

    expect(contentCalled).toBe(0);
    expect(wrapper.find('video').exists()).toBe(false);
    expect(createdUrls).toHaveLength(0);
  });

  it('cancels stale session previewContent on sessionId & mode switch so late blob cannot overwrite active stream', async () => {
    const m1Content = createDeferred<DS2TransportResponse>();
    const signals: Record<string, AbortSignal | undefined> = {};
    const releasedUrls: string[] = [];
    const openedSources: Array<Record<string, unknown>> = [];

    ds2Client.setTransport(async (req: DS2TransportRequest) => {
      const op = req.operation.operationId;
      if (op === 'openPreview') {
        const body = JSON.parse(req.bodyText || '{}') as { source: Record<string, unknown> };
        openedSources.push(body.source);
        const pid = `PV-${String(body.source.source)}-${String(body.source.sessionId)}`;
        return { status: 200, headers: {}, json: { state: 'SUCCEEDED', previewId: pid } };
      }
      if (op === 'previewContent') {
        if (req.url.includes('PV-RECEIVER-M1')) {
          signals.M1 = req.signal;
          return m1Content.promise;
        }
        if (req.url.includes('PV-RECEIVER-M2')) {
          signals.M2 = req.signal;
          return { status: 200, headers: {}, blob: mp4Blob('M2-live') };
        }
        if (req.url.includes('PV-AUDIO-M3')) {
          signals.M3 = req.signal;
          return { status: 200, headers: {}, blob: wavBlob('M3-talk') };
        }
      }
      if (op === 'previewLease') {
        releasedUrls.push(req.url);
        return { status: 200, headers: {}, json: { state: 'SUCCEEDED' } };
      }
      throw new Error(`Unexpected op: ${op}`);
    });

    const wrapper = mount(PreviewPlayer, {
      props: {
        sceneId: 'S2',
        deviceId: 'D1',
        channelId: 'C1',
        mode: 'RECEIVER',
        sessionId: 'M1',
        sessionType: 'DOWNLOAD',
        receiverState: 'STREAMING',
        autoPlay: true,
      },
      global: { plugins: [Antd] },
    });

    await settle();
    expect(signals.M1?.aborted).toBe(false);

    // Switch sessionId from M1 -> M2 while M1 previewContent is still delayed
    await wrapper.setProps({ sessionId: 'M2', sessionType: 'LIVE' });
    await settle();

    expect(signals.M1?.aborted).toBe(true);
    expect(signals.M2?.aborted).toBe(false);
    expect(wrapper.find('video').exists()).toBe(true);
    const m2Src = wrapper.find('video').attributes('src');
    expect(m2Src).toBe('blob:ds2-test/1');

    // Late M1 response must NOT overwrite M2 video src
    m1Content.resolve({ status: 200, headers: {}, blob: mp4Blob('M1-stale') });
    await settle();
    expect(wrapper.find('video').attributes('src')).toBe(m2Src);
    expect(createdUrls).toEqual(['blob:ds2-test/1']);

    // Switch mode from RECEIVER -> AUDIO for M3: releases M2 and opens AUDIO source
    await wrapper.setProps({ mode: 'AUDIO', sessionId: 'M3', sessionType: 'TALK' });
    await settle();

    expect(releasedUrls.some((u) => u.includes('PV-RECEIVER-M2'))).toBe(true);
    expect(openedSources[openedSources.length - 1]).toEqual({ source: 'AUDIO', sessionId: 'M3' });
    expect(wrapper.find('audio').exists()).toBe(true);
    expect(revokedUrls).toContain('blob:ds2-test/1');
  });

  it('aborts delayed previewContent and releases lease on component unmount', async () => {
    const contentDeferred = createDeferred<DS2TransportResponse>();
    let signal: AbortSignal | undefined;
    const releasedUrls: string[] = [];

    ds2Client.setTransport(async (req: DS2TransportRequest) => {
      if (req.operation.operationId === 'openPreview') {
        return { status: 200, headers: {}, json: { state: 'SUCCEEDED', previewId: 'PV-UNMOUNT' } };
      }
      if (req.operation.operationId === 'previewContent') {
        signal = req.signal;
        return contentDeferred.promise;
      }
      if (req.operation.operationId === 'previewLease') {
        releasedUrls.push(req.url);
        return { status: 200, headers: {}, json: { state: 'SUCCEEDED' } };
      }
      throw new Error(`Unexpected op: ${req.operation.operationId}`);
    });

    const wrapper = mount(PreviewPlayer, {
      props: {
        sceneId: 'S3',
        deviceId: 'D2',
        channelId: 'C1',
        mode: 'RECEIVER',
        sessionId: 'M4',
        sessionType: 'DOWNLOAD',
        receiverState: 'STREAMING',
        autoPlay: true,
      },
      global: { plugins: [Antd] },
    });

    await settle();
    expect(signal?.aborted).toBe(false);

    wrapper.unmount();
    await settle();

    expect(signal?.aborted).toBe(true);
    expect(releasedUrls).toHaveLength(1);
    expect(releasedUrls[0]).toContain('/scenes/S3/previews/PV-UNMOUNT/lease');

    contentDeferred.resolve({ status: 200, headers: {}, blob: mp4Blob('after-unmount') });
    await settle();
    expect(createdUrls).toHaveLength(0);
  });

  it('never hits 422/410 and keeps release owner sceneId when backend invalidates lease on stopSession', async () => {
    const activeLeases = new Map<string, { sceneId: string; released: boolean }>();
    const bufferExists = new Set<string>(['M1']);
    const httpStatuses: Array<{ op: string; status: number; url: string }> = [];
    const contentDeferred = createDeferred<DS2TransportResponse>();
    let releaseCount = 0;

    ds2Client.setTransport(async (req: DS2TransportRequest) => {
      const op = req.operation.operationId;
      if (op === 'openPreview') {
        activeLeases.set('PV-S3', { sceneId: 'S3', released: false });
        httpStatuses.push({ op, status: 200, url: req.url });
        return { status: 200, headers: {}, json: { state: 'SUCCEEDED', previewId: 'PV-S3' } };
      }
      if (op === 'previewContent') {
        const lease = activeLeases.get('PV-S3');
        if (!lease || lease.released) {
          httpStatuses.push({ op, status: 410, url: req.url });
          return { status: 410, headers: {}, json: { error: { code: 'EXPIRED', message: 'released' } } };
        }
        if (!bufferExists.has('M1')) {
          httpStatuses.push({ op, status: 422, url: req.url });
          return { status: 422, headers: {}, json: { error: { code: 'PRECONDITION', message: 'no buffer' } } };
        }
        req.signal?.addEventListener('abort', () => contentDeferred.reject(abortError()), { once: true });
        return contentDeferred.promise;
      }
      if (op === 'previewLease') {
        releaseCount += 1;
        const lease = activeLeases.get('PV-S3');
        // Cross-scene RELEASE must fail 404 — guards sceneId ownership across switches
        if (!lease || !req.url.includes(`/scenes/${lease.sceneId}/`)) {
          httpStatuses.push({ op, status: 404, url: req.url });
          return { status: 404, headers: {}, json: { error: { code: 'NOT_FOUND', message: 'wrong scene' } } };
        }
        // Idempotent RELEASE returns 200 even if stopSession already marked it released
        lease.released = true;
        httpStatuses.push({ op, status: 200, url: req.url });
        return { status: 200, headers: {}, json: { state: 'SUCCEEDED', previewId: 'PV-S3' } };
      }
      throw new Error(`Unexpected op: ${op}`);
    });

    const wrapper = mount(PreviewPlayer, {
      props: {
        sceneId: 'S3',
        deviceId: 'D2',
        channelId: 'C1',
        mode: 'RECEIVER',
        sessionId: 'M1',
        sessionType: 'DOWNLOAD',
        receiverState: 'STREAMING',
        autoPlay: true,
      },
      global: { plugins: [Antd] },
    });

    await settle();

    // Exact ProtocolLabView stop ordering: abortActive() BEFORE backend stopSession removes buffer & releases lease
    await (wrapper.vm as unknown as { abortActive: () => Promise<void> }).abortActive();
    bufferExists.delete('M1');
    const lease = activeLeases.get('PV-S3');
    if (lease) lease.released = true;

    // Switching scene after stop must NOT issue a cross-scene RELEASE 404
    await wrapper.setProps({ sceneId: 'S4', receiverState: 'IDLE', sessionId: undefined });
    await settle();

    expect(releaseCount).toBe(1);
    expect(httpStatuses.every((h) => h.status === 200)).toBe(true);
    expect(httpStatuses.filter((h) => h.status === 422 || h.status === 410 || h.status === 404)).toEqual([]);
  });
});
